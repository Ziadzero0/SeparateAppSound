package com.separatesound.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.separatesound.R
import com.separatesound.daemon.DeviceVolumeController
import com.separatesound.daemon.DaemonProtocol
import com.separatesound.daemon.QuickAppRanker
import com.separatesound.data.AppPrefs
import com.separatesound.data.AppRepository
import com.separatesound.data.DeviceVolumeInfo
import com.separatesound.data.ExternalDeviceSummary
import com.separatesound.data.ExternalOutputMode
import com.separatesound.data.ExternalSinkKind
import com.separatesound.data.MicDeviceInfo
import com.separatesound.data.MicScope
import com.separatesound.data.NotificationDisplayMode
import com.separatesound.data.PrivilegeMode
import com.separatesound.data.PrivilegeStatus
import com.separatesound.data.RoutingDirection
import com.separatesound.data.ServiceStatus
import com.separatesound.data.VolumeControlTarget
import com.separatesound.data.formatCompactSummaryLabel
import com.separatesound.root.DaemonClient
import com.separatesound.root.EngineTransport
import com.separatesound.root.PrivilegeChecker
import com.separatesound.shizuku.ShizukuEngineClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class SeparateSoundService : Service() {
    private data class DaemonRoutingConfig(
        val uids: List<Int>,
        val direction: RoutingDirection,
        val extDeviceType: Int,
        val extAddress: String,
        val routeAlertsToPhone: Boolean
    )

    private data class DaemonMicConfig(
        val micKey: String?,
        val deviceType: Int,
        val address: String,
        val scope: MicScope
    )

    private lateinit var prefs: AppPrefs
    private lateinit var repository: AppRepository
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var notifController: ServiceNotificationController
    private lateinit var packageWatcher: PackageChangeWatcher

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val rootTransport = DaemonClient()
    private val shizukuTransport by lazy { ShizukuEngineClient(this) }
    private var activeTransport: EngineTransport? = null
    private var activeBackendKind: PrivilegeMode? = null
    private var btMonitor: BluetoothAudioMonitor? = null

    private val shizukuBinderListener = Shizuku.OnBinderReceivedListener {
        refreshPrivilegesAsync()
        if (prefs.isEnabled || !prefs.selectedMicKey.isNullOrBlank()) {
            reconcileAsync()
        }
    }

    @Volatile
    private var lastSentConfig: DaemonRoutingConfig? = null
    @Volatile
    private var pendingConfig: DaemonRoutingConfig? = null
    @Volatile
    private var lastSentMicConfig: DaemonMicConfig? = null
    @Volatile
    private var pendingMicConfig: DaemonMicConfig? = null
    @Volatile
    private var daemonReady = false
    @Volatile
    private var forceUidRefresh = false
    @Volatile
    private var currentExternalDevice: ExternalDeviceSummary? = null
    @Volatile
    private var lastNotificationVolumeKey: String = ""
    @Volatile
    private var pendingSpeakerVolumePercent: Int? = null
    @Volatile
    private var pendingExternalVolumePercent: Int? = null
    @Volatile
    private var savedPhoneFirstAppVolume: Int? = null
    private val localVolumeSeq = AtomicLong(0L)
    @Volatile
    private var lastAckedVolumeSeq: Long = 0L
    @Volatile
    private var volumeReceiverRegistered = false

    private val systemVolumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val stream = intent?.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, AudioManager.STREAM_MUSIC)
                ?: AudioManager.STREAM_MUSIC
            if (stream != AudioManager.STREAM_MUSIC) return
            if (!_status.value.routingActive) return
            worker.execute { requestVolumesLocked() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceInstanceRunning = true
        prefs = AppPrefs(this)
        repository = AppRepository(this)
        audioManager = getSystemService(AudioManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        notifController = ServiceNotificationController(this, prefs, notificationManager)

        notifController.ensureChannels()
        ServiceCompat.startForeground(
            this,
            ServiceNotificationController.NOTIFICATION_ID,
            buildNotification(notifController.lastNotificationText),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )

        runCatching { Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener) }

        val volFilter = IntentFilter(ACTION_VOLUME_CHANGED).apply {
            addAction(ACTION_STREAM_MUTE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(this, systemVolumeReceiver, volFilter, ContextCompat.RECEIVER_EXPORTED)
            volumeReceiverRegistered = true
        }

        btMonitor = BluetoothAudioMonitor(audioManager, mainHandler) {
            reconcileAsync()
        }.also { it.start() }

        packageWatcher = PackageChangeWatcher(this, mainHandler) {
            _packagesRevision.update { it + 1 }
            if (prefs.isEnabled) {
                forceUidRefresh = true
                reconcileAsync()
            }
        }.also { it.register() }
        refreshPrivilegesAsync()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISABLE_AND_STOP -> {
                if (prefs.isEnabled) {
                    prefs.isEnabled = false
                } else {
                    prefs.selectedMicKey = null
                }
                _status.update {
                    it.copy(
                        enabled = prefs.isEnabled,
                        selectedMicKey = prefs.selectedMicKey,
                        lastError = null
                    )
                }
                SeparateSoundTileService.requestSync(this)
                if (!prefs.isEnabled && prefs.selectedMicKey.isNullOrBlank()) {
                    shutdownAndStopSelf()
                } else {
                    reconcileAsync()
                }
            }

            ACTION_REFRESH_ROOT -> refreshPrivilegesAsync()

            ACTION_REFRESH_NOTIFICATION -> {
                updateNotification(buildActiveOrLastNotificationText())
            }

            ACTION_ADJUST_VOLUME -> {
                val delta = intent.getIntExtra(EXTRA_VOLUME_DELTA, 0)
                if (delta != 0) {
                    adjustTargetVolumeFromNotification(delta)
                }
            }

            ACTION_REFRESH_VOLUMES -> {
                worker.execute { requestVolumesLocked() }
            }

            ACTION_REFRESH_QUICK_STATE -> {
                worker.execute { requestQuickStateLocked() }
            }

            ACTION_SET_VOLUME -> {
                val isSpeaker = intent.getBooleanExtra(EXTRA_IS_SPEAKER, true)
                val percent = intent.getIntExtra(EXTRA_VOLUME_PERCENT, 100)
                val seq = localVolumeSeq.incrementAndGet()
                worker.execute { setDeviceVolumeLocked(isSpeaker, percent, seq) }
            }

            ACTION_SYNC, null -> {
                if (!prefs.isEnabled && prefs.selectedMicKey.isNullOrBlank()) {
                    _status.update { it.copy(enabled = false, selectedMicKey = null) }
                    SeparateSoundTileService.requestSync(this)
                    shutdownAndStopSelf()
                } else {
                    reconcileAsync()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isServiceInstanceRunning = false
        runCatching { Shizuku.removeBinderReceivedListener(shizukuBinderListener) }
        if (volumeReceiverRegistered) {
            volumeReceiverRegistered = false
            runCatching { unregisterReceiver(systemVolumeReceiver) }
        }
        if (::packageWatcher.isInitialized) {
            packageWatcher.unregister()
        }
        btMonitor?.stop()
        btMonitor = null
        worker.execute {
            activeTransport?.stop()
            activeTransport = null
            activeBackendKind = null
        }
        worker.shutdown()
        _status.update {
            it.copy(
                daemonRunning = false,
                routingActive = false,
                pausedForCall = false,
                multiFocusActive = false,
                daemonUid = null
            )
        }
        super.onDestroy()
    }

    private fun refreshPrivilegesAsync() {
        worker.execute {
            val mode = prefs.privilegeMode
            val privStatus = PrivilegeChecker.evaluate(this, mode)
            updatePrivilegeState(mode, privStatus)
        }
    }

    private fun reconcileAsync() {
        worker.execute { reconcileLocked() }
    }

    private fun reconcileLocked() {
        val enabled = prefs.isEnabled
        val privMode = prefs.privilegeMode
        val privStatus = PrivilegeChecker.evaluate(this, privMode)
        val desiredKind = PrivilegeChecker.activeBackendFor(privStatus)
        val outputMode = prefs.externalOutputMode
        val routingDirection = prefs.routingDirection
        val routeAlertsToPhone = prefs.routeAlertsToPhone
        val selectedMicKey = prefs.selectedMicKey
        val micScope = prefs.micScope
        val separateVol = prefs.separateVolumeEnabled
        if (!enabled || routingDirection != RoutingDirection.PHONE_DEFAULT) {
            savedPhoneFirstAppVolume = null
        }
        val selectedPkgs = prefs.selectedPackages
        selectedPkgs.forEach { prefs.recordRecentPackage(it) }
        val selectedApps = repository.resolveApps(selectedPkgs)
        val primaryApp = selectedApps.firstOrNull()
        val snapshot = BluetoothAudioMonitor.scanOutputs(audioManager, outputMode)
        val availableMics = scanAvailableMicsPreservingSuppressed(audioManager, selectedMicKey)
        val resolvedMic = selectedMicKey?.let { key -> availableMics.firstOrNull { it.key == key } }

        currentExternalDevice = snapshot.activeTargets.firstOrNull()
        val hasExternal = snapshot.activeTargets.isNotEmpty()
        val liveExternalPct = if (
            shouldReadActiveStreamAsExternal(
                hasExternal = hasExternal,
                enabled = enabled,
                routingActive = _status.value.routingActive,
                direction = routingDirection
            )
        ) {
            readActiveStreamPercent(audioManager)
        } else {
            null
        }

        val notifCaps = NotificationCapabilitiesHelper.detect(this)
        val volumeTarget = prefs.resolveVolumeTarget(primaryApp?.packageName ?: selectedPkgs.firstOrNull())

        _status.update { cur ->
            val spkSup = if (enabled && daemonReady && activeTransport?.isRunning == true) {
                cur.volumes.speakerSupported
            } else {
                false
            }
            val extSup = liveExternalPct != null || (cur.volumes.externalSupported && hasExternal)
            cur.copy(
                enabled = enabled,
                themeMode = prefs.themeMode,
                dynamicColor = prefs.dynamicColor,
                notificationMode = prefs.notificationMode,
                notificationVolumeTarget = volumeTarget,
                notificationCapabilities = notifCaps,
                privilegeMode = privMode,
                privilegeStatus = privStatus,
                rootAvailable = desiredKind != null,
                outputMode = outputMode,
                routingDirection = routingDirection,
                routeAlertsToPhone = routeAlertsToPhone,
                selectedMicKey = selectedMicKey,
                micScope = micScope,
                availableMics = availableMics,
                micActive = cur.micActive && resolvedMic != null && activeTransport?.isRunning == true,
                activeMicLabel = if (resolvedMic != null) cur.activeMicLabel else null,
                externalDevices = snapshot.activeTargets,
                pausedForWiredPrivacy = snapshot.pausedForWiredPrivacy,
                separateVolumeEnabled = separateVol,
                useOwnAppNotificationIcon = prefs.useOwnAppNotificationIcon,
                selectedApps = selectedApps,
                volumes = cur.volumes.copy(
                    externalPercent = liveExternalPct ?: cur.volumes.externalPercent,
                    speakerSupported = spkSup,
                    externalSupported = extSup,
                    supported = spkSup || extSup
                ),
                quickCandidates = buildMergedCandidates(prefs)
            )
        }
        SeparateSoundTileService.requestSync(this)

        val selectedUids = selectedApps.map { it.uid }.distinct()
        val extDevice = currentExternalDevice
        val needsOutputRouting = enabled && selectedUids.isNotEmpty() && !snapshot.pausedForWiredPrivacy && extDevice != null
        val needsMicControl = resolvedMic != null

        if (!needsOutputRouting && !needsMicControl) {
            stopDaemonLocked()
            if (!enabled) {
                mainHandler.post { stopSelf() }
                return
            }
            val waitingMsg = when {
                selectedApps.isEmpty() -> getString(R.string.notif_select_app)
                snapshot.pausedForWiredPrivacy -> getString(R.string.notif_paused_wired)
                outputMode == ExternalOutputMode.BLUETOOTH_ONLY -> getString(R.string.notif_waiting_bluetooth)
                else -> getString(R.string.notif_waiting_external)
            }
            updateNotification(waitingMsg)
            return
        }

        if (desiredKind == null) {
            stopDaemonLocked()
            val reason = when (privStatus) {
                PrivilegeStatus.SHIZUKU_PERMISSION_REQUIRED -> getString(R.string.notif_shizuku_perm)
                PrivilegeStatus.SHIZUKU_NOT_RUNNING -> getString(R.string.notif_shizuku_not_running)
                else -> getString(R.string.notif_privilege_unavailable)
            }
            updateNotification(reason)
            return
        }

        if (activeTransport?.isRunning == true && activeBackendKind != desiredKind) {
            stopDaemonLocked()
        }

        val desiredConfig = if (needsOutputRouting) {
            DaemonRoutingConfig(
                uids = selectedUids,
                direction = routingDirection,
                extDeviceType = extDevice!!.deviceType,
                extAddress = extDevice.address,
                routeAlertsToPhone = routeAlertsToPhone
            )
        } else {
            null
        }
        val desiredMicConfig = if (resolvedMic != null) {
            DaemonMicConfig(
                micKey = resolvedMic.key,
                deviceType = resolvedMic.deviceType,
                address = resolvedMic.address,
                scope = micScope
            )
        } else {
            DaemonMicConfig(micKey = null, deviceType = 0, address = "", scope = micScope)
        }
        pendingConfig = desiredConfig
        pendingMicConfig = desiredMicConfig

        val transport = activeTransport ?: run {
            val picked = if (desiredKind == PrivilegeMode.SHIZUKU) shizukuTransport else rootTransport
            activeTransport = picked
            activeBackendKind = desiredKind
            picked
        }

        if (!transport.isRunning) {
            daemonReady = false
            lastSentConfig = null
            lastSentMicConfig = null
            forceUidRefresh = false
            _status.update { it.copy(lastError = null) }
            val started = transport.start(
                apkPath = applicationInfo.sourceDir,
                onEvent = ::handleDaemonEvent,
                onExit = ::handleDaemonExit
            )
            if (!started) {
                activeTransport = null
                activeBackendKind = null
                updateNotification(getString(R.string.notif_root_failed))
                return
            }
            val startMsg = if (needsOutputRouting && selectedApps.isNotEmpty()) {
                getString(
                    R.string.notif_applying,
                    if (prefs.useOwnAppNotificationIcon) getString(R.string.app_name)
                    else selectedApps.formatCompactSummaryLabel()
                )
            } else {
                getString(R.string.notif_mic_only_format, resolvedMic?.name.orEmpty())
            }
            updateNotification(startMsg)
        } else if (daemonReady) {
            if (desiredConfig != null && (forceUidRefresh || lastSentConfig != desiredConfig)) {
                forceUidRefresh = false
                val sent = transport.sendCommand(
                    DaemonProtocol.updateUidsCommand(
                        uids = desiredConfig.uids.toIntArray(),
                        direction = desiredConfig.direction.name,
                        extDeviceType = desiredConfig.extDeviceType,
                        extAddress = desiredConfig.extAddress,
                        routeAlertsToPhone = desiredConfig.routeAlertsToPhone
                    )
                )
                if (sent) {
                    lastSentConfig = desiredConfig
                }
            } else if (desiredConfig == null && lastSentConfig != null) {
                if (transport.sendCommand(DaemonProtocol.stopRoutingCommand())) {
                    lastSentConfig = null
                }
            } else if (desiredConfig != null) {
                requestQuickStateLocked()
            }

            if (lastSentMicConfig != desiredMicConfig) {
                val micSent = transport.sendCommand(
                    DaemonProtocol.setMicCommand(
                        micKey = desiredMicConfig.micKey,
                        deviceType = desiredMicConfig.deviceType,
                        address = desiredMicConfig.address,
                        scope = desiredMicConfig.scope.name
                    )
                )
                if (micSent) {
                    lastSentMicConfig = desiredMicConfig
                }
            }
            if (desiredConfig == null && resolvedMic != null) {
                updateNotification(getString(R.string.notif_mic_only_format, resolvedMic.name))
            }
        }
    }

    private fun requestQuickStateLocked() {
        requestVolumesLocked()
        requestQuickAppsLocked()
    }

    private fun requestVolumesLocked() {
        val transport = activeTransport ?: return
        if (!daemonReady || !transport.isRunning) return
        val ext = currentExternalDevice
        transport.sendCommand(
            DaemonProtocol.getVolumesCommand(ext?.deviceType ?: 0, ext?.address.orEmpty())
        )
    }

    private fun requestQuickAppsLocked() {
        val transport = activeTransport ?: return
        if (!daemonReady || !transport.isRunning) return
        transport.sendCommand(DaemonProtocol.getQuickAppsCommand())
    }

    private fun setDeviceVolumeLocked(isSpeaker: Boolean, percent: Int, seq: Long = 0L) {
        val clamped = percent.coerceIn(0, 100)
        if (!isSpeaker && prefs.routingDirection == RoutingDirection.PHONE_DEFAULT) {
            savedPhoneFirstAppVolume = clamped
        }
        val transport = activeTransport
        if (transport == null || !daemonReady || !transport.isRunning) {
            if (shouldAllowDirectStreamFallback(isSpeaker, prefs.isEnabled, _status.value.routingActive, prefs.routingDirection)) {
                writeActiveStreamPercent(audioManager, clamped)
                refreshIdleState(this)
            } else {
                if (isSpeaker) {
                    pendingSpeakerVolumePercent = clamped
                } else {
                    pendingExternalVolumePercent = clamped
                }
                if (prefs.isEnabled || !prefs.selectedMicKey.isNullOrBlank()) {
                    reconcileLocked()
                }
            }
            return
        }
        val ext = currentExternalDevice ?: run {
            BluetoothAudioMonitor.scanOutputs(audioManager, prefs.externalOutputMode)
                .activeTargets
                .firstOrNull()
                ?.also { currentExternalDevice = it }
        }
        val targetType = if (isSpeaker) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else (ext?.deviceType ?: 0)
        if (targetType <= 0) {
            if (!isSpeaker) {
                pendingExternalVolumePercent = clamped
            }
            return
        }
        if (isSpeaker) {
            pendingSpeakerVolumePercent = null
        } else {
            pendingExternalVolumePercent = null
        }
        val targetAddr = if (isSpeaker) "" else ext?.address.orEmpty()
        transport.sendCommand(
            DaemonProtocol.setVolumeCommand(
                deviceType = targetType,
                address = targetAddr,
                percent = clamped,
                extDeviceType = ext?.deviceType ?: 0,
                extAddress = ext?.address.orEmpty(),
                seq = seq
            )
        )
    }

    private fun flushPendingVolumesLocked() {
        val extPct = pendingExternalVolumePercent ?: if (prefs.routingDirection == RoutingDirection.PHONE_DEFAULT) {
            savedPhoneFirstAppVolume
        } else {
            null
        }
        val spkPct = pendingSpeakerVolumePercent
        val seq = localVolumeSeq.get()
        if (extPct != null) {
            setDeviceVolumeLocked(isSpeaker = false, percent = extPct, seq = seq)
        }
        if (spkPct != null) {
            setDeviceVolumeLocked(isSpeaker = true, percent = spkPct, seq = seq)
        }
    }

    private fun stopDaemonLocked() {
        daemonReady = false
        lastSentConfig = null
        pendingConfig = null
        lastSentMicConfig = null
        pendingMicConfig = null
        forceUidRefresh = false
        val transport = activeTransport
        activeTransport = null
        activeBackendKind = null
        if (transport?.isRunning == true) {
            transport.stop()
        }
        _status.update {
            it.copy(
                daemonRunning = false,
                routingActive = false,
                micActive = false,
                activeMicLabel = null,
                pausedForCall = false,
                multiFocusActive = false,
                daemonUid = null,
                volumes = it.volumes.copy(
                    speakerSupported = false,
                    supported = it.volumes.externalSupported
                )
            )
        }
        SeparateSoundTileService.requestSync(this)
    }

    private fun handleDaemonEvent(json: JSONObject) {
        when (json.optString("type")) {
            DaemonProtocol.EVENT_READY -> {
                daemonReady = true
                val uid = json.optInt("uid", -1).takeIf { it >= 0 }
                _status.update { it.copy(daemonRunning = true, daemonUid = uid, lastError = null) }
                worker.execute {
                    val cfg = pendingConfig
                    if (cfg != null) {
                        val sent = activeTransport?.sendCommand(
                            DaemonProtocol.startCommand(
                                uids = cfg.uids.toIntArray(),
                                direction = cfg.direction.name,
                                extDeviceType = cfg.extDeviceType,
                                extAddress = cfg.extAddress,
                                routeAlertsToPhone = cfg.routeAlertsToPhone
                            )
                        ) == true
                        if (sent) {
                            lastSentConfig = cfg
                        }
                    }
                    val micCfg = pendingMicConfig
                    if (micCfg != null && !micCfg.micKey.isNullOrBlank()) {
                        val micSent = activeTransport?.sendCommand(
                            DaemonProtocol.setMicCommand(
                                micKey = micCfg.micKey,
                                deviceType = micCfg.deviceType,
                                address = micCfg.address,
                                scope = micCfg.scope.name
                            )
                        ) == true
                        if (micSent) {
                            lastSentMicConfig = micCfg
                        }
                    }
                }
            }

            DaemonProtocol.EVENT_APPLIED -> {
                val active = json.optBoolean("active", false)
                val pausedForCall = json.optBoolean("pausedForCall", false)
                val multiFocus = json.optBoolean("multiFocus", false)
                val speaker = json.optString("speaker").ifBlank { null }
                val appliedDir = RoutingDirection.entries.firstOrNull {
                    it.name == json.optString("direction")
                } ?: prefs.routingDirection
                _status.update {
                    it.copy(
                        daemonRunning = true,
                        routingActive = active,
                        routingDirection = appliedDir,
                        pausedForCall = pausedForCall,
                        multiFocusActive = multiFocus,
                        speakerLabel = speaker,
                        lastError = null
                    )
                }
                if (active) {
                    val hasVolumeToRestore = pendingExternalVolumePercent != null ||
                        pendingSpeakerVolumePercent != null ||
                        (appliedDir == RoutingDirection.PHONE_DEFAULT && savedPhoneFirstAppVolume != null)
                    if (hasVolumeToRestore) {
                        localVolumeSeq.incrementAndGet()
                    }
                    updateNotification(buildActiveNotificationText(_status.value))
                    worker.execute {
                        flushPendingVolumesLocked()
                        requestQuickStateLocked()
                    }
                } else if (pausedForCall) {
                    updateNotification(getString(R.string.notif_paused_call))
                } else {
                    updateNotification(buildActiveOrLastNotificationText())
                }
                SeparateSoundTileService.requestSync(this)
            }

            DaemonProtocol.EVENT_MIC_APPLIED -> {
                val active = json.optBoolean("active", false)
                val micKey = DaemonProtocol.parseMicKey(json)
                val label = json.optString("label").ifBlank { null }
                val resolvedName = _status.value.availableMics.firstOrNull { it.key == micKey }?.name ?: label
                _status.update {
                    it.copy(
                        micActive = active,
                        activeMicLabel = if (active) resolvedName else null,
                        lastError = null
                    )
                }
                if (!_status.value.routingActive) {
                    updateNotification(buildActiveOrLastNotificationText())
                }
            }

            DaemonProtocol.EVENT_VOLUMES -> {
                val seq = json.optLong("seq", 0L)
                if (!shouldApplyVolumeEvent(seq, localVolumeSeq.get(), lastAckedVolumeSeq)) {
                    return
                }
                if (seq > lastAckedVolumeSeq) {
                    lastAckedVolumeSeq = seq
                }
                val supported = json.optBoolean("supported", false)
                val spkSupported = json.optBoolean("speakerSupported", supported)
                val extSupported = json.optBoolean("externalSupported", supported)
                val rawSpkPct = json.optInt("speakerPercent", 100)
                val rawExtPct = json.optInt("externalPercent", 100)
                val curBefore = _status.value
                if (extSupported &&
                    curBefore.routingActive &&
                    curBefore.routingDirection == RoutingDirection.PHONE_DEFAULT &&
                    (savedPhoneFirstAppVolume == null || seq > 0L)
                ) {
                    savedPhoneFirstAppVolume = rawExtPct
                }
                _status.update { cur ->
                    val effectiveExtPct = if (extSupported) rawExtPct else cur.volumes.externalPercent
                    val effectiveSpkPct = if (spkSupported) rawSpkPct else cur.volumes.speakerPercent
                    val keepExtSupported = cur.volumes.externalSupported &&
                        (cur.pausedForCall || (cur.routingDirection == RoutingDirection.PHONE_DEFAULT && cur.enabled))
                    val resolvedExtSupported = extSupported || keepExtSupported
                    cur.copy(
                        volumes = DeviceVolumeInfo(
                            speakerPercent = effectiveSpkPct,
                            externalPercent = effectiveExtPct,
                            supported = spkSupported || resolvedExtSupported,
                            speakerSupported = spkSupported,
                            externalSupported = resolvedExtSupported
                        )
                    )
                }
                val st = _status.value
                if (st.enabled && st.routingActive) {
                    val info = st.volumes
                    val volKey = "${info.speakerPercent}:${info.externalPercent}:${info.speakerSupported}:${info.externalSupported}"
                    if (volKey != lastNotificationVolumeKey) {
                        lastNotificationVolumeKey = volKey
                        updateNotification(buildActiveOrLastNotificationText())
                    }
                }
            }

            DaemonProtocol.EVENT_QUICK_APPS -> {
                val fg = json.optString("foreground").ifBlank { null }
                val arr = json.optJSONArray("sessions")
                val sessions = ArrayList<DaemonProtocol.QuickSessionDto>(arr?.length() ?: 0)
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val pkg = obj.optString("pkg").trim()
                        if (pkg.isNotEmpty()) {
                            sessions.add(
                                DaemonProtocol.QuickSessionDto(
                                    packageName = pkg,
                                    playing = obj.optBoolean("playing", false)
                                )
                            )
                        }
                    }
                }
                cachedForegroundPackage = fg
                cachedAudioSessions = sessions
                _status.update { it.copy(quickCandidates = buildMergedCandidates(prefs)) }
            }

            DaemonProtocol.EVENT_STOPPED -> {
                daemonReady = false
                lastSentConfig = null
                lastSentMicConfig = null
                _status.update {
                    it.copy(
                        daemonRunning = false,
                        routingActive = false,
                        micActive = false,
                        activeMicLabel = null,
                        pausedForCall = false,
                        multiFocusActive = false,
                        daemonUid = null
                    )
                }
                SeparateSoundTileService.requestSync(this)
            }

            DaemonProtocol.EVENT_ERROR -> {
                val msg = json.optString("message", "Unknown daemon error")
                _status.update { it.copy(lastError = msg) }
                updateNotification(getString(R.string.notif_error_format, msg))
            }
        }
    }

    private fun handleDaemonExit(errorReason: String?) {
        daemonReady = false
        lastSentConfig = null
        lastSentMicConfig = null
        _status.update {
            it.copy(
                daemonRunning = false,
                routingActive = false,
                micActive = false,
                activeMicLabel = null,
                pausedForCall = false,
                multiFocusActive = false,
                daemonUid = null,
                lastError = errorReason ?: it.lastError
            )
        }
        if (errorReason != null && (prefs.isEnabled || !prefs.selectedMicKey.isNullOrBlank())) {
            updateNotification(getString(R.string.notif_daemon_stopped, errorReason))
        }
        SeparateSoundTileService.requestSync(this)
    }

    private fun shutdownAndStopSelf() {
        worker.execute {
            stopDaemonLocked()
            mainHandler.post {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun updateNotification(text: String) = notifController.update(text, _status.value)

    private fun buildActiveNotificationText(current: ServiceStatus): String =
        notifController.buildActiveText(current)

    private fun buildActiveOrLastNotificationText(): String =
        notifController.buildActiveOrLastText(_status.value)

    private fun adjustTargetVolumeFromNotification(delta: Int) {
        val cur = _status.value
        val targetPkg = cur.selectedApps.firstOrNull()?.packageName ?: prefs.selectedPackages.firstOrNull()
        val resolvedTarget = prefs.resolveVolumeTarget(targetPkg)
        val useSpeaker = resolvedTarget == VolumeControlTarget.PHONE_SPEAKER &&
            (cur.volumes.speakerSupported || cur.daemonRunning)
        val currentPct = if (useSpeaker) cur.volumes.speakerPercent else cur.volumes.externalPercent
        val nextPct = (currentPct + delta).coerceIn(0, 100)
        if (!useSpeaker && prefs.routingDirection == RoutingDirection.PHONE_DEFAULT) {
            savedPhoneFirstAppVolume = nextPct
        }
        val seq = localVolumeSeq.incrementAndGet()

        _status.update { state ->
            val updatedVol = if (useSpeaker) {
                state.volumes.copy(speakerPercent = nextPct, speakerSupported = true, supported = true)
            } else {
                state.volumes.copy(externalPercent = nextPct, externalSupported = true, supported = true)
            }
            state.copy(
                notificationVolumeTarget = resolvedTarget,
                volumes = updatedVol
            )
        }
        lastNotificationVolumeKey = ""

        worker.execute {
            setDeviceVolumeLocked(useSpeaker, nextPct, seq)
        }

        updateNotification(buildActiveOrLastNotificationText())
    }

    private fun buildNotification(contentText: String): Notification =
        notifController.build(contentText, _status.value)

    companion object {
        const val ACTION_SYNC = "com.separatesound.action.SYNC"
        const val ACTION_DISABLE_AND_STOP = "com.separatesound.action.DISABLE_AND_STOP"
        const val ACTION_REFRESH_ROOT = "com.separatesound.action.REFRESH_ROOT"
        const val ACTION_REFRESH_NOTIFICATION = "com.separatesound.action.REFRESH_NOTIFICATION"
        const val ACTION_ADJUST_VOLUME = "com.separatesound.action.ADJUST_VOLUME"
        const val ACTION_REFRESH_VOLUMES = "com.separatesound.action.REFRESH_VOLUMES"
        const val ACTION_REFRESH_QUICK_STATE = "com.separatesound.action.REFRESH_QUICK_STATE"
        const val ACTION_SET_VOLUME = "com.separatesound.action.SET_VOLUME"
        const val EXTRA_IS_SPEAKER = "is_speaker"
        const val EXTRA_VOLUME_PERCENT = "volume_percent"
        const val EXTRA_VOLUME_DELTA = "volume_delta"
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val ACTION_STREAM_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"

        @Volatile
        private var isServiceInstanceRunning = false

        @Volatile
        private var cachedForegroundPackage: String? = null

        @Volatile
        private var cachedAudioSessions: List<DaemonProtocol.QuickSessionDto> = emptyList()

        @Volatile
        private var cachedBluetoothMics: List<MicDeviceInfo> = emptyList()

        private fun scanAvailableMicsPreservingSuppressed(
            audioManager: AudioManager,
            selectedMicKey: String?
        ): List<MicDeviceInfo> {
            val scanned = BluetoothAudioMonitor.scanInputMics(audioManager)
            val allSinks = BluetoothAudioMonitor.scanAllExternalSinks(audioManager)
            val isNonBtLock = !selectedMicKey.isNullOrBlank() &&
                !selectedMicKey.startsWith("${AudioDeviceInfo.TYPE_BLUETOOTH_SCO}|") &&
                !selectedMicKey.startsWith("${AudioDeviceInfo.TYPE_BLE_HEADSET}|")
            val switchingToCachedBt = !selectedMicKey.isNullOrBlank() &&
                cachedBluetoothMics.any { it.key == selectedMicKey }
            val preserveCache = isNonBtLock || switchingToCachedBt || _status.value.micActive
            val (merged, updatedCache) = mergeAvailableMics(
                scannedMics = scanned,
                allSinks = allSinks,
                cachedBtMics = cachedBluetoothMics,
                isMicLockActive = preserveCache
            )
            cachedBluetoothMics = updatedCache
            return merged
        }

        internal fun mergeAvailableMics(
            scannedMics: List<MicDeviceInfo>,
            allSinks: List<ExternalDeviceSummary>,
            cachedBtMics: List<MicDeviceInfo>,
            isMicLockActive: Boolean
        ): Pair<List<MicDeviceInfo>, List<MicDeviceInfo>> {
            val hasBtSink = allSinks.any { it.kind == ExternalSinkKind.BLUETOOTH }
            val liveBtMics = scannedMics.filter { it.deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            val updatedCache = when {
                !hasBtSink -> emptyList()
                liveBtMics.isNotEmpty() -> liveBtMics
                isMicLockActive -> cachedBtMics
                else -> emptyList()
            }
            val merged = ArrayList<MicDeviceInfo>(scannedMics.size + updatedCache.size).apply {
                addAll(scannedMics)
                val seen = scannedMics.map { it.key }.toHashSet()
                for (btMic in updatedCache) {
                    if (seen.add(btMic.key)) add(btMic)
                }
                sortWith(compareByDescending<MicDeviceInfo> { it.isBuiltIn }.thenBy { it.name.lowercase() })
            }
            return merged to updatedCache
        }

        private val _status = MutableStateFlow(ServiceStatus())
        val status: StateFlow<ServiceStatus> = _status.asStateFlow()

        private val _packagesRevision = MutableStateFlow(0)
        val packagesRevision: StateFlow<Int> = _packagesRevision.asStateFlow()

        private fun buildMergedCandidates(prefs: AppPrefs) = QuickAppRanker.buildCandidates(
            sessions = cachedAudioSessions,
            foregroundPackage = cachedForegroundPackage,
            selectedPackages = prefs.selectedPackages,
            recentPackages = prefs.recentPackages
        )

        private fun readActiveStreamPercent(audioManager: AudioManager?): Int? {
            val am = audioManager ?: return null
            if (am.mode != AudioManager.MODE_NORMAL) return null
            return runCatching {
                val min = am.getStreamMinVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                DeviceVolumeController.indexToPercent(cur, min, max)
            }.getOrNull()
        }

        private fun writeActiveStreamPercent(audioManager: AudioManager?, percent: Int) {
            val am = audioManager ?: return
            runCatching {
                val min = am.getStreamMinVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = DeviceVolumeController.percentToIndex(percent, min, max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
        }

        fun refreshIdleState(context: Context) {
            val prefs = AppPrefs(context)
            val repo = AppRepository(context)
            val audioManager = context.getSystemService(AudioManager::class.java)
            val mode = prefs.externalOutputMode
            val routingDirection = prefs.routingDirection
            val routeAlertsToPhone = prefs.routeAlertsToPhone
            val selectedMicKey = prefs.selectedMicKey
            val snapshot = BluetoothAudioMonitor.scanOutputs(audioManager, mode)
            val availableMics = scanAvailableMicsPreservingSuppressed(audioManager, selectedMicKey)
            val micConnected = !selectedMicKey.isNullOrBlank() && availableMics.any { it.key == selectedMicKey }
            val micScope = prefs.micScope
            val selectedPkgs = prefs.selectedPackages
            val selectedApps = repo.resolveApps(selectedPkgs)
            val primaryPkg = selectedApps.firstOrNull()?.packageName ?: selectedPkgs.firstOrNull()
            val hasExternal = snapshot.activeTargets.isNotEmpty()
            val curState = _status.value
            val liveExternalPct = if (
                shouldReadActiveStreamAsExternal(
                    hasExternal = hasExternal,
                    enabled = prefs.isEnabled,
                    routingActive = curState.routingActive,
                    direction = routingDirection
                )
            ) {
                readActiveStreamPercent(audioManager)
            } else {
                null
            }
            val notifCaps = NotificationCapabilitiesHelper.detect(context)
            val volumeTarget = prefs.resolveVolumeTarget(primaryPkg)

            _status.update { cur ->
                val extSupported = liveExternalPct != null || (cur.volumes.externalSupported && hasExternal)
                val spkSupported = cur.routingActive && cur.volumes.speakerSupported
                val resolvedMicLabel = if (micConnected) {
                    cur.activeMicLabel ?: availableMics.firstOrNull { it.key == selectedMicKey }?.name
                } else {
                    null
                }
                cur.copy(
                    enabled = prefs.isEnabled,
                    themeMode = prefs.themeMode,
                    dynamicColor = prefs.dynamicColor,
                    notificationMode = prefs.notificationMode,
                    notificationVolumeTarget = volumeTarget,
                    notificationCapabilities = notifCaps,
                    privilegeMode = prefs.privilegeMode,
                    outputMode = mode,
                    routingDirection = routingDirection,
                    routeAlertsToPhone = routeAlertsToPhone,
                    selectedMicKey = selectedMicKey,
                    micScope = micScope,
                    availableMics = availableMics,
                    micActive = cur.micActive && micConnected,
                    activeMicLabel = if (cur.micActive && micConnected) resolvedMicLabel else null,
                    externalDevices = snapshot.activeTargets,
                    pausedForWiredPrivacy = snapshot.pausedForWiredPrivacy,
                    separateVolumeEnabled = prefs.separateVolumeEnabled,
                    useOwnAppNotificationIcon = prefs.useOwnAppNotificationIcon,
                    selectedApps = selectedApps,
                    volumes = cur.volumes.copy(
                        externalPercent = liveExternalPct ?: cur.volumes.externalPercent,
                        speakerSupported = spkSupported,
                        externalSupported = extSupported,
                        supported = spkSupported || extSupported
                    ),
                    quickCandidates = buildMergedCandidates(prefs)
                )
            }
            SeparateSoundTileService.requestSync(context)
        }

        fun updateThemeMode(mode: com.separatesound.data.ThemeMode) {
            _status.update { it.copy(themeMode = mode) }
        }

        fun updateDynamicColor(enabled: Boolean) {
            _status.update { it.copy(dynamicColor = enabled) }
        }

        fun updateNotificationMode(context: Context, mode: NotificationDisplayMode) {
            val notifCaps = NotificationCapabilitiesHelper.detect(context)
            _status.update {
                it.copy(
                    notificationMode = mode,
                    notificationCapabilities = notifCaps
                )
            }
            refreshNotificationIfRunning(context)
        }

        fun updateNotificationVolumeTarget(context: Context, target: VolumeControlTarget) {
            _status.update { it.copy(notificationVolumeTarget = target) }
            refreshNotificationIfRunning(context)
        }

        fun updateUseOwnAppNotificationIcon(context: Context, enabled: Boolean) {
            _status.update { it.copy(useOwnAppNotificationIcon = enabled) }
            refreshNotificationIfRunning(context)
            SeparateSoundTileService.requestSync(context)
        }

        fun refreshNotificationIfRunning(context: Context) {
            if (!isServiceInstanceRunning) return
            val intent = Intent(context, SeparateSoundService::class.java).apply {
                action = ACTION_REFRESH_NOTIFICATION
            }
            runCatching { context.startService(intent) }
        }

        fun updatePrivilegeState(mode: PrivilegeMode, privilegeStatus: PrivilegeStatus) {
            _status.update {
                it.copy(
                    privilegeMode = mode,
                    privilegeStatus = privilegeStatus,
                    rootAvailable = PrivilegeChecker.activeBackendFor(privilegeStatus) != null
                )
            }
        }

        fun refreshVolumes(context: Context) {
            refreshIdleState(context)
            if (!isServiceInstanceRunning) return
            val intent = Intent(context, SeparateSoundService::class.java).apply {
                action = ACTION_REFRESH_VOLUMES
            }
            runCatching { context.startService(intent) }
        }

        fun refreshQuickState(context: Context) {
            refreshIdleState(context)
            if (!isServiceInstanceRunning) return
            val intent = Intent(context, SeparateSoundService::class.java).apply {
                action = ACTION_REFRESH_QUICK_STATE
            }
            runCatching { context.startService(intent) }
        }

        internal fun shouldReadActiveStreamAsExternal(
            hasExternal: Boolean,
            enabled: Boolean,
            routingActive: Boolean,
            direction: RoutingDirection
        ): Boolean = hasExternal && !(direction == RoutingDirection.PHONE_DEFAULT && (enabled || routingActive))

        internal fun shouldAllowDirectStreamFallback(
            isSpeaker: Boolean,
            enabled: Boolean,
            routingActive: Boolean,
            direction: RoutingDirection
        ): Boolean = !isSpeaker && direction != RoutingDirection.PHONE_DEFAULT && !enabled && !routingActive

        internal fun shouldApplyVolumeEvent(
            eventSeq: Long,
            latestLocalSeq: Long,
            lastAckedSeq: Long
        ): Boolean {
            if (eventSeq > 0L) return eventSeq >= latestLocalSeq
            return latestLocalSeq <= lastAckedSeq
        }

        fun setDeviceVolume(context: Context, isSpeaker: Boolean, percent: Int) {
            val clamped = percent.coerceIn(0, 100)
            if (!isServiceInstanceRunning) {
                val prefs = AppPrefs(context)
                val routingActive = _status.value.routingActive
                if (shouldAllowDirectStreamFallback(isSpeaker, prefs.isEnabled, routingActive, prefs.routingDirection)) {
                    val audioManager = context.getSystemService(AudioManager::class.java)
                    writeActiveStreamPercent(audioManager, clamped)
                    refreshIdleState(context)
                    return
                }
                if (prefs.isEnabled || !prefs.selectedMicKey.isNullOrBlank()) {
                    val intent = Intent(context, SeparateSoundService::class.java).apply {
                        action = ACTION_SET_VOLUME
                        putExtra(EXTRA_IS_SPEAKER, isSpeaker)
                        putExtra(EXTRA_VOLUME_PERCENT, clamped)
                    }
                    runCatching { ContextCompat.startForegroundService(context, intent) }
                }
                return
            }
            val intent = Intent(context, SeparateSoundService::class.java).apply {
                action = ACTION_SET_VOLUME
                putExtra(EXTRA_IS_SPEAKER, isSpeaker)
                putExtra(EXTRA_VOLUME_PERCENT, clamped)
            }
            runCatching { context.startService(intent) }
        }

        fun selectAppAndSync(context: Context, packageName: String, autoEnable: Boolean = false) {
            val prefs = AppPrefs(context)
            prefs.selectedPackage = packageName
            prefs.recordRecentPackage(packageName)
            if (autoEnable && !prefs.isEnabled) {
                prefs.isEnabled = true
            }
            sync(context)
        }

        fun toggleAppAndSync(context: Context, packageName: String, autoEnable: Boolean = false) {
            val prefs = AppPrefs(context)
            val updated = prefs.toggleSelectedPackage(packageName)
            if (packageName.trim() in updated) {
                prefs.recordRecentPackage(packageName)
                if (autoEnable && !prefs.isEnabled) {
                    prefs.isEnabled = true
                }
            }
            sync(context)
        }

        fun removeAppAndSync(context: Context, packageName: String) {
            val prefs = AppPrefs(context)
            prefs.removeSelectedPackage(packageName)
            sync(context)
        }

        fun sync(context: Context) {
            val prefs = AppPrefs(context)
            refreshIdleState(context)
            if (prefs.isEnabled || !prefs.selectedMicKey.isNullOrBlank()) {
                val intent = Intent(context, SeparateSoundService::class.java).apply {
                    action = ACTION_SYNC
                }
                ContextCompat.startForegroundService(context, intent)
            } else if (isServiceInstanceRunning) {
                val intent = Intent(context, SeparateSoundService::class.java).apply {
                    action = ACTION_DISABLE_AND_STOP
                }
                runCatching { context.startService(intent) }
            }
        }
    }
}
