package com.separatesound.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.separatesound.BuildConfig
import com.separatesound.data.AppEntry
import com.separatesound.data.AppPrefs
import com.separatesound.data.AppRepository
import com.separatesound.data.ExternalOutputMode
import com.separatesound.data.MicScope
import com.separatesound.data.NotificationDisplayMode
import com.separatesound.data.PrivilegeMode
import com.separatesound.data.PrivilegeStatus
import com.separatesound.data.RoutingDirection
import com.separatesound.data.ThemeMode
import com.separatesound.data.VolumeControlTarget
import com.separatesound.root.PrivilegeChecker
import com.separatesound.service.BluetoothAudioMonitor
import com.separatesound.service.NotificationCapabilitiesHelper
import com.separatesound.service.SeparateSoundService
import com.separatesound.update.AppUpdateManager
import com.separatesound.update.UpdateChannel
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var prefs: AppPrefs
    private lateinit var repository: AppRepository
    private lateinit var audioManager: AudioManager
    private lateinit var updateManager: AppUpdateManager

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var idleMonitor: BluetoothAudioMonitor? = null
    private var installedApps by mutableStateOf<List<AppEntry>>(emptyList())
    private var updateChannel by mutableStateOf(UpdateChannel.STABLE)
    private var autoCheckUpdates by mutableStateOf(true)
    private var dismissedUpdateTag by mutableStateOf<String?>(null)

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val shizukuBinderListener = Shizuku.OnBinderReceivedListener {
        checkPrivilegesAsync()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        checkPrivilegesAsync()
    }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PrivilegeChecker.SHIZUKU_PERMISSION_REQUEST_CODE) {
                checkPrivilegesAsync()
                if (grantResult == PackageManager.PERMISSION_GRANTED &&
                    (prefs.isEnabled || !prefs.selectedMicKey.isNullOrBlank())
                ) {
                    SeparateSoundService.sync(this)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        prefs = AppPrefs(this)
        repository = AppRepository(this)
        audioManager = getSystemService(AudioManager::class.java)
        updateManager = AppUpdateManager(prefs)
        updateChannel = prefs.updateChannel
        autoCheckUpdates = prefs.autoCheckUpdates
        dismissedUpdateTag = prefs.dismissedUpdateTag
        updateManager.checkForUpdates(BuildConfig.VERSION_NAME, manual = false)

        Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        SeparateSoundService.refreshIdleState(this)
        if (prefs.isEnabled || !prefs.selectedMicKey.isNullOrBlank()) {
            SeparateSoundService.sync(this)
        }

        loadAppsAsync()
        checkPrivilegesAsync()
        requestNotificationPermissionIfNeeded()

        setContent {
            val status by SeparateSoundService.status.collectAsState()
            val packagesRev by SeparateSoundService.packagesRevision.collectAsState()
            val updateState by updateManager.state.collectAsState()
            val isDark = resolveIsDarkTheme(status.themeMode)

            LaunchedEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (isDark) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    }
                )
            }

            LaunchedEffect(packagesRev) {
                if (packagesRev > 0) {
                    loadAppsAsync()
                }
            }

            SeparateSoundTheme(
                themeMode = status.themeMode,
                dynamicColor = status.dynamicColor
            ) {
                MainScreen(
                    status = status,
                    apps = installedApps,
                    iconLoader = { pkg -> repository.loadAppIcon(pkg) },
                    onToggleEnabled = ::onToggleEnabled,
                    onToggleApp = ::onToggleApp,
                    onRemoveApp = ::onRemoveApp,
                    onSelectRoutingDirection = ::onSelectRoutingDirection,
                    onToggleRouteAlertsToPhone = ::onToggleRouteAlertsToPhone,
                    onSelectMicKey = ::onSelectMicKey,
                    onSelectMicScope = ::onSelectMicScope,
                    onSelectOutputMode = ::onSelectOutputMode,
                    onSelectNotificationMode = ::onSelectNotificationMode,
                    onSelectNotificationVolumeTarget = ::onSelectNotificationVolumeTarget,
                    onToggleUseOwnAppNotificationIcon = ::onToggleUseOwnAppNotificationIcon,
                    onOpenNotificationPermission = ::onOpenNotificationPermission,
                    onSelectThemeMode = ::onSelectThemeMode,
                    onToggleDynamicColor = ::onToggleDynamicColor,
                    onSelectPrivilegeMode = ::onSelectPrivilegeMode,
                    onToggleSeparateVolume = ::onToggleSeparateVolume,
                    onChangeSpeakerVolume = { pct -> SeparateSoundService.setDeviceVolume(this, true, pct) },
                    onChangeExternalVolume = { pct -> SeparateSoundService.setDeviceVolume(this, false, pct) },
                    onPrivilegePillClick = ::onPrivilegePillClick,
                    updateState = updateState,
                    updateChannel = updateChannel,
                    autoCheckUpdates = autoCheckUpdates,
                    dismissedUpdateTag = dismissedUpdateTag,
                    onSelectUpdateChannel = ::onSelectUpdateChannel,
                    onToggleAutoCheckUpdates = ::onToggleAutoCheckUpdates,
                    onCheckForUpdates = { updateManager.checkForUpdates(BuildConfig.VERSION_NAME, manual = true) },
                    onSkipUpdate = { tag ->
                        dismissedUpdateTag = tag
                        updateManager.skipVersion(tag)
                    },
                    onOpenReleasePage = { url -> updateManager.openReleasePage(this, url) }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        idleMonitor = BluetoothAudioMonitor(audioManager, mainHandler) {
            SeparateSoundService.refreshIdleState(this)
        }.also { it.start() }
        SeparateSoundService.refreshIdleState(this)
        SeparateSoundService.refreshNotificationIfRunning(this)
        checkPrivilegesAsync()
        if (prefs.separateVolumeEnabled) {
            SeparateSoundService.refreshVolumes(this)
        }
    }

    override fun onStop() {
        idleMonitor?.stop()
        idleMonitor = null
        super.onStop()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(shizukuBinderListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        bgExecutor.shutdown()
        updateManager.shutdown()
        super.onDestroy()
    }

    private fun onToggleEnabled(enabled: Boolean) {
        if (enabled) {
            requestNotificationPermissionIfNeeded()
        }
        prefs.isEnabled = enabled
        SeparateSoundService.sync(this)
    }

    private fun onToggleApp(app: AppEntry) {
        SeparateSoundService.toggleAppAndSync(
            context = this,
            packageName = app.packageName,
            autoEnable = false
        )
    }

    private fun onRemoveApp(app: AppEntry) {
        SeparateSoundService.removeAppAndSync(
            context = this,
            packageName = app.packageName
        )
    }

    private fun onSelectRoutingDirection(direction: RoutingDirection) {
        prefs.routingDirection = direction
        SeparateSoundService.sync(this)
    }

    private fun onToggleRouteAlertsToPhone(enabled: Boolean) {
        prefs.routeAlertsToPhone = enabled
        SeparateSoundService.sync(this)
    }

    private fun onSelectMicKey(micKey: String?) {
        if (!micKey.isNullOrBlank()) {
            requestNotificationPermissionIfNeeded()
        }
        prefs.selectedMicKey = micKey
        SeparateSoundService.sync(this)
    }

    private fun onSelectMicScope(scope: MicScope) {
        prefs.micScope = scope
        SeparateSoundService.sync(this)
    }

    private fun onSelectOutputMode(mode: ExternalOutputMode) {
        prefs.externalOutputMode = mode
        SeparateSoundService.sync(this)
    }

    private fun onSelectNotificationMode(mode: NotificationDisplayMode) {
        prefs.notificationMode = mode
        SeparateSoundService.updateNotificationMode(this, mode)
    }

    private fun onSelectNotificationVolumeTarget(target: VolumeControlTarget) {
        prefs.notificationVolumeTarget = target
        SeparateSoundService.updateNotificationVolumeTarget(this, target)
    }

    private fun onToggleUseOwnAppNotificationIcon(enabled: Boolean) {
        prefs.useOwnAppNotificationIcon = enabled
        SeparateSoundService.updateUseOwnAppNotificationIcon(this, enabled)
    }

    private fun onOpenNotificationPermission() {
        val st = SeparateSoundService.status.value
        val effective = st.notificationCapabilities.resolveEffectiveMode(st.notificationMode)
        when (effective) {
            NotificationDisplayMode.LIVE_UPDATE ->
                NotificationCapabilitiesHelper.openPromotionSettings(this)
            NotificationDisplayMode.HYPER_ISLAND ->
                NotificationCapabilitiesHelper.openAppNotificationSettings(this)
            else -> NotificationCapabilitiesHelper.openAppNotificationSettings(this)
        }
    }

    private fun onSelectThemeMode(mode: ThemeMode) {
        prefs.themeMode = mode
        SeparateSoundService.updateThemeMode(mode)
    }

    private fun onToggleDynamicColor(enabled: Boolean) {
        prefs.dynamicColor = enabled
        SeparateSoundService.updateDynamicColor(enabled)
    }

    private fun onSelectPrivilegeMode(mode: PrivilegeMode) {
        prefs.privilegeMode = mode
        checkPrivilegesAsync()
        SeparateSoundService.sync(this)
    }

    private fun onToggleSeparateVolume(enabled: Boolean) {
        prefs.separateVolumeEnabled = enabled
        SeparateSoundService.refreshIdleState(this)
        if (enabled) {
            SeparateSoundService.refreshVolumes(this)
        }
    }

    private fun onSelectUpdateChannel(channel: UpdateChannel) {
        updateChannel = channel
        prefs.updateChannel = channel
        updateManager.checkForUpdates(BuildConfig.VERSION_NAME, manual = true)
    }

    private fun onToggleAutoCheckUpdates(enabled: Boolean) {
        autoCheckUpdates = enabled
        prefs.autoCheckUpdates = enabled
    }

    private fun onPrivilegePillClick() {
        when (SeparateSoundService.status.value.privilegeStatus) {
            PrivilegeStatus.SHIZUKU_PERMISSION_REQUIRED -> {
                if (!PrivilegeChecker.requestShizukuPermission()) {
                    checkPrivilegesAsync()
                }
            }
            PrivilegeStatus.SHIZUKU_NOT_RUNNING -> {
                PrivilegeChecker.launchShizukuApp(this)
            }
            else -> {
                checkPrivilegesAsync()
                if (prefs.isEnabled || !prefs.selectedMicKey.isNullOrBlank()) {
                    SeparateSoundService.sync(this)
                }
            }
        }
    }

    private fun loadAppsAsync() {
        bgExecutor.execute {
            val loaded = repository.loadLaunchableApps()
            mainHandler.post { installedApps = loaded }
        }
    }

    private fun checkPrivilegesAsync() {
        val mode = prefs.privilegeMode
        bgExecutor.execute {
            val status = PrivilegeChecker.evaluate(this, mode)
            SeparateSoundService.updatePrivilegeState(mode, status)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
