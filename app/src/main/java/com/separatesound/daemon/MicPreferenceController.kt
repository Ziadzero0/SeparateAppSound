package com.separatesound.daemon

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.separatesound.data.MicScope
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.concurrent.Executor

/**
 * Enforces the user's selected microphone across capture presets (`DEVICE_ROLE_PREFERRED` +
 * `DEVICE_ROLE_DISABLED` for unselected external mics) and suppresses Bluetooth SCO input/routing
 * while a non-Bluetooth microphone is active so games and VoIP apps cannot override it while A2DP
 * output remains active.
 */
internal class MicPreferenceController(private val context: Context) {
    data class ApplyResult(
        val active: Boolean,
        val micKey: String?,
        val label: String,
        val scope: MicScope
    )

    private class PresetBackup(
        val preset: Int,
        val previousDevices: List<Any>
    )

    private data class SuppressedBtDevice(
        val key: String,
        val isInput: Boolean,
        val ada: Any
    )

    private class ReflectionApi(
        val adaCtor: Constructor<*>,
        val setPreferredMethod: Method,
        val setPreferredListMethod: Method?,
        val clearMethod: Method,
        val getPreferredMethod: Method?,
        val setWiredDeviceConnectionStateMethod: Method?,
        val audioSystemSetDevicesRoleMethod: Method?,
        val audioSystemClearDevicesRoleMethod: Method?
    )

    private val audioManager: AudioManager =
        context.getSystemService(AudioManager::class.java)
            ?: error("AudioManager unavailable in system context")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { runnable -> mainHandler.post(runnable) }
    private val api: ReflectionApi? by lazy { loadApi() }

    private val managedBackups = LinkedHashMap<Int, PresetBackup>()
    private val disabledRolePresets = LinkedHashSet<Int>()
    private val suppressedBtDevices = LinkedHashMap<String, SuppressedBtDevice>()

    private var activeMicKey: String? = null
    private var activeDeviceType: Int = 0
    private var activeAddress: String = ""
    private var activeScope: MicScope = MicScope.ALL
    private var btSuppressionPausedForCall = false
    private var internalBtMutation = false
    private var listenersRegistered = false

    var onSuppressionStateChanged: (() -> Unit)? = null

    val isApplied: Boolean
        get() = managedBackups.isNotEmpty() || suppressedBtDevices.isNotEmpty()

    val isSuppressingBluetoothSco: Boolean
        get() = suppressedBtDevices.isNotEmpty() && !btSuppressionPausedForCall

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        if (activeDeviceType <= 0 || isBluetoothMicType(activeDeviceType)) return@OnModeChangedListener
        val r = api ?: return@OnModeChangedListener
        val wantSuppress = shouldSuppressBluetoothSco(activeDeviceType, activeScope, mode)
        if (wantSuppress && (btSuppressionPausedForCall || (hasLiveBluetoothSco() && suppressedBtDevices.isEmpty()))) {
            btSuppressionPausedForCall = false
            applyEnforcement(r, computeDesiredPresets(activeScope))
            onSuppressionStateChanged?.invoke()
        } else if (!wantSuppress && !btSuppressionPausedForCall) {
            btSuppressionPausedForCall = true
            restoreSuppressedBtDevices(r)
            clearDisabledRoles(r)
            onSuppressionStateChanged?.invoke()
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (internalBtMutation || activeDeviceType <= 0 || isBluetoothMicType(activeDeviceType)) return
            val hasAddedSco = addedDevices?.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } == true
            val hasAddedExtMic = addedDevices?.any { it.isSource && it.type in EXTERNAL_INPUT_TYPES } == true
            if (!hasAddedSco && !hasAddedExtMic) return
            val r = api ?: return
            if (shouldSuppressBluetoothSco(activeDeviceType, activeScope, audioManager.mode)) {
                btSuppressionPausedForCall = false
                applyEnforcement(r, computeDesiredPresets(activeScope))
                onSuppressionStateChanged?.invoke()
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            if (internalBtMutation || suppressedBtDevices.isEmpty()) return
            if (!hasConnectedBluetoothAudioSink()) {
                suppressedBtDevices.clear()
                onSuppressionStateChanged?.invoke()
            }
        }
    }

    fun apply(
        micKey: String?,
        deviceType: Int,
        address: String,
        scope: MicScope
    ): ApplyResult {
        if (micKey.isNullOrBlank() || deviceType <= 0) {
            restore()
            return ApplyResult(active = false, micKey = null, label = "", scope = scope)
        }

        val r = api ?: error("CapturePreset preference APIs unavailable on this Android build")

        // When switching back to a Bluetooth mic, unhide BT SCO first so it becomes selectable again.
        if (isBluetoothMicType(deviceType) && suppressedBtDevices.isNotEmpty()) {
            restoreSuppressedBtDevices(r)
        }

        val inputDevice = findInputMicWithRetry(deviceType, address, allowRetry = isBluetoothMicType(deviceType))
            ?: run {
                restore()
                return ApplyResult(active = false, micKey = micKey, label = "", scope = scope)
            }

        val desiredPresets = computeDesiredPresets(scope)

        // Release any preset no longer in the desired scope (e.g. switching ALL -> MEDIA_ONLY).
        val toRelease = managedBackups.keys.filter { it !in desiredPresets }
        for (preset in toRelease) {
            managedBackups.remove(preset)?.let { restoreOne(r, it) }
            if (disabledRolePresets.remove(preset)) {
                clearDisabledRoleForPreset(r, preset)
            }
        }

        val ada = r.adaCtor.newInstance(inputDevice)
        var coreApplied = false
        for (preset in desiredPresets) {
            if (!managedBackups.containsKey(preset)) {
                val previous = readPreviousDevices(r, preset)
                managedBackups[preset] = PresetBackup(preset = preset, previousDevices = previous)
            }
            val ok = runCatching {
                r.setPreferredMethod.invoke(audioManager, preset, ada) as? Boolean ?: false
            }.getOrDefault(false)
            if (ok && (preset == MediaRecorder.AudioSource.MIC || preset == MediaRecorder.AudioSource.VOICE_COMMUNICATION)) {
                coreApplied = true
            }
        }

        if (!coreApplied) {
            restore()
            error("setPreferredDeviceForCapturePreset was rejected for deviceType=$deviceType")
        }

        activeMicKey = micKey
        activeDeviceType = deviceType
        activeAddress = address
        activeScope = scope
        registerListenersIfNeeded()

        if (isBluetoothMicType(deviceType)) {
            btSuppressionPausedForCall = false
            clearDisabledRoles(r)
            restoreSuppressedBtDevices(r)
        } else if (shouldSuppressBluetoothSco(deviceType, scope, audioManager.mode)) {
            btSuppressionPausedForCall = false
            applyEnforcement(r, desiredPresets)
        } else {
            btSuppressionPausedForCall = audioManager.mode != AudioManager.MODE_NORMAL
            clearDisabledRoles(r)
            restoreSuppressedBtDevices(r)
        }
        onSuppressionStateChanged?.invoke()

        val displayLabel = inputDevice.productName?.toString().orEmpty().ifBlank { micKey }
        return ApplyResult(
            active = true,
            micKey = micKey,
            label = displayLabel,
            scope = scope
        )
    }

    fun restore() {
        unregisterListeners()
        activeMicKey = null
        activeDeviceType = 0
        activeAddress = ""
        btSuppressionPausedForCall = false

        val r = api
        if (r != null) {
            clearDisabledRoles(r)
            restoreSuppressedBtDevices(r)
        } else {
            disabledRolePresets.clear()
            suppressedBtDevices.clear()
        }

        if (managedBackups.isNotEmpty()) {
            val backups = managedBackups.values.toList()
            managedBackups.clear()
            if (r != null) {
                for (backup in backups) {
                    restoreOne(r, backup)
                }
            }
        }
        onSuppressionStateChanged?.invoke()
    }

    private fun applyEnforcement(r: ReflectionApi, desiredPresets: List<Int>) {
        // Collect external mic AudioDeviceAttributes BEFORE hiding BT SCO so DEVICE_ROLE_DISABLED covers them too.
        val disabledAdas = collectUnselectedExternalMicAdas(r, activeDeviceType, activeAddress)
        applyDisabledRoles(r, desiredPresets, disabledAdas)
        suppressBluetoothSco(r)
    }

    private fun collectUnselectedExternalMicAdas(
        r: ReflectionApi,
        selectedType: Int,
        selectedAddress: String
    ): List<Any> {
        val sources = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource }
        val result = ArrayList<Any>(sources.size)
        for (dev in sources) {
            if (dev.type !in EXTERNAL_INPUT_TYPES) continue
            val addr = runCatching { dev.address }.getOrNull().orEmpty()
            if (dev.type == selectedType && addr == selectedAddress) continue
            runCatching { r.adaCtor.newInstance(dev) }.getOrNull()?.let { result.add(it) }
        }
        for (sup in suppressedBtDevices.values) {
            if (sup.isInput) result.add(sup.ada)
        }
        return result
    }

    private fun applyDisabledRoles(r: ReflectionApi, presets: List<Int>, disabledAdas: List<Any>) {
        if (disabledAdas.isEmpty()) {
            clearDisabledRoles(r)
            return
        }
        val setRole = r.audioSystemSetDevicesRoleMethod ?: return
        for (preset in presets) {
            runCatching {
                setRole.invoke(null, preset, DEVICE_ROLE_DISABLED, disabledAdas)
                disabledRolePresets.add(preset)
            }
        }
    }

    private fun clearDisabledRoles(r: ReflectionApi) {
        if (disabledRolePresets.isEmpty()) return
        val presets = disabledRolePresets.toList()
        disabledRolePresets.clear()
        for (preset in presets) {
            clearDisabledRoleForPreset(r, preset)
        }
    }

    private fun clearDisabledRoleForPreset(r: ReflectionApi, preset: Int) {
        val clearRole = r.audioSystemClearDevicesRoleMethod ?: return
        runCatching { clearRole.invoke(null, preset, DEVICE_ROLE_DISABLED) }
    }

    private fun suppressBluetoothSco(r: ReflectionApi) {
        val setWired = r.setWiredDeviceConnectionStateMethod ?: return
        val targets = ArrayList<SuppressedBtDevice>()
        for (dev in audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (!dev.isSource || dev.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) continue
            val key = "in|${dev.type}|${runCatching { dev.address }.getOrNull().orEmpty()}"
            if (!suppressedBtDevices.containsKey(key)) {
                runCatching { r.adaCtor.newInstance(dev) }.getOrNull()?.let { ada ->
                    targets.add(SuppressedBtDevice(key = key, isInput = true, ada = ada))
                }
            }
        }
        for (dev in audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!dev.isSink || dev.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) continue
            val key = "out|${dev.type}|${runCatching { dev.address }.getOrNull().orEmpty()}"
            if (!suppressedBtDevices.containsKey(key)) {
                runCatching { r.adaCtor.newInstance(dev) }.getOrNull()?.let { ada ->
                    targets.add(SuppressedBtDevice(key = key, isInput = false, ada = ada))
                }
            }
        }
        if (targets.isEmpty()) return
        internalBtMutation = true
        try {
            for (target in targets) {
                val ok = runCatching {
                    setWired.invoke(audioManager, target.ada, CONNECTION_STATE_DISCONNECTED)
                    true
                }.getOrDefault(false)
                if (ok) {
                    suppressedBtDevices[target.key] = target
                }
            }
        } finally {
            internalBtMutation = false
        }
    }

    private fun restoreSuppressedBtDevices(r: ReflectionApi) {
        if (suppressedBtDevices.isEmpty()) return
        val pending = suppressedBtDevices.values.toList()
        suppressedBtDevices.clear()
        val setWired = r.setWiredDeviceConnectionStateMethod ?: return
        if (!hasConnectedBluetoothAudioSink()) return

        internalBtMutation = true
        try {
            // Restore output SCO before input SCO cleanly.
            for (item in pending.filter { !it.isInput } + pending.filter { it.isInput }) {
                runCatching { setWired.invoke(audioManager, item.ada, CONNECTION_STATE_CONNECTED) }
            }
        } finally {
            internalBtMutation = false
        }
    }

    private fun hasConnectedBluetoothAudioSink(): Boolean {
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.isSink && (
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    it.type == AudioDeviceInfo.TYPE_HEARING_AID
                )
        }
    }

    private fun hasLiveBluetoothSco(): Boolean {
        return audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
            it.isSource && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
    }

    private fun findInputMicWithRetry(targetType: Int, targetAddress: String, allowRetry: Boolean): AudioDeviceInfo? {
        findInputMic(targetType, targetAddress)?.let { return it }
        if (!allowRetry) return null
        repeat(3) {
            runCatching { Thread.sleep(60) }
            findInputMic(targetType, targetAddress)?.let { return it }
        }
        return null
    }

    private fun registerListenersIfNeeded() {
        if (listenersRegistered) return
        runCatching { audioManager.addOnModeChangedListener(mainExecutor, modeListener) }
        runCatching { audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler) }
        listenersRegistered = true
    }

    private fun unregisterListeners() {
        if (!listenersRegistered) return
        listenersRegistered = false
        runCatching { audioManager.removeOnModeChangedListener(modeListener) }
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
    }

    private fun computeDesiredPresets(scope: MicScope): List<Int> =
        ArrayList<Int>(MEDIA_PRESETS.size + CALL_PRESETS.size).apply {
            for (p in MEDIA_PRESETS) add(p)
            if (scope == MicScope.ALL) {
                for (p in CALL_PRESETS) add(p)
            }
        }

    private fun restoreOne(r: ReflectionApi, backup: PresetBackup) {
        runCatching {
            val prev = backup.previousDevices
            when {
                prev.isEmpty() -> {
                    r.clearMethod.invoke(audioManager, backup.preset)
                }
                r.setPreferredListMethod != null -> {
                    r.setPreferredListMethod.invoke(audioManager, backup.preset, prev)
                }
                else -> {
                    r.setPreferredMethod.invoke(audioManager, backup.preset, prev.first())
                }
            }
        }
    }

    private fun readPreviousDevices(r: ReflectionApi, preset: Int): List<Any> {
        val getMethod = r.getPreferredMethod ?: return emptyList()
        val list = runCatching {
            getMethod.invoke(audioManager, preset) as? List<*>
        }.getOrNull() ?: return emptyList()
        return list.filterNotNull()
    }

    private fun findInputMic(targetType: Int, targetAddress: String): AudioDeviceInfo? {
        val sources = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource }
        if (targetAddress.isNotEmpty()) {
            sources.firstOrNull {
                it.type == targetType && runCatching { it.address }.getOrNull().orEmpty() == targetAddress
            }?.let { return it }
            // Built-in sub-mics (bottom vs back) share type=15 and are disambiguated strictly by address.
            if (targetType == AudioDeviceInfo.TYPE_BUILTIN_MIC) return null
        }
        return sources.firstOrNull { it.type == targetType }
    }

    private fun loadApi(): ReflectionApi? = runCatching {
        val adaCls = Class.forName("android.media.AudioDeviceAttributes")
        val adaCtor = adaCls.getConstructor(AudioDeviceInfo::class.java)
        val setPreferred = AudioManager::class.java.getMethod(
            "setPreferredDeviceForCapturePreset",
            Int::class.javaPrimitiveType,
            adaCls
        )
        val setPreferredList = runCatching {
            AudioManager::class.java.getMethod(
                "setPreferredDevicesForCapturePreset",
                Int::class.javaPrimitiveType,
                List::class.java
            )
        }.getOrNull()
        val clear = AudioManager::class.java.getMethod(
            "clearPreferredDevicesForCapturePreset",
            Int::class.javaPrimitiveType
        )
        val getPreferred = runCatching {
            AudioManager::class.java.getMethod(
                "getPreferredDevicesForCapturePreset",
                Int::class.javaPrimitiveType
            )
        }.getOrNull()
        val setWired = runCatching {
            AudioManager::class.java.getMethod(
                "setWiredDeviceConnectionState",
                adaCls,
                Int::class.javaPrimitiveType
            )
        }.getOrNull()
        val audioSystemCls = runCatching { Class.forName("android.media.AudioSystem") }.getOrNull()
        val asSetRole = audioSystemCls?.let {
            runCatching {
                it.getMethod(
                    "setDevicesRoleForCapturePreset",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    List::class.java
                )
            }.getOrNull()
        }
        val asClearRole = audioSystemCls?.let {
            runCatching {
                it.getMethod(
                    "clearDevicesRoleForCapturePreset",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
        }
        ReflectionApi(
            adaCtor = adaCtor,
            setPreferredMethod = setPreferred,
            setPreferredListMethod = setPreferredList,
            clearMethod = clear,
            getPreferredMethod = getPreferred,
            setWiredDeviceConnectionStateMethod = setWired,
            audioSystemSetDevicesRoleMethod = asSetRole,
            audioSystemClearDevicesRoleMethod = asClearRole
        )
    }.getOrNull()

    internal companion object {
        private const val DEVICE_ROLE_DISABLED = 2
        private const val CONNECTION_STATE_DISCONNECTED = 0
        private const val CONNECTION_STATE_CONNECTED = 1

        val MEDIA_PRESETS = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_PERFORMANCE
        )

        val CALL_PRESETS = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )

        private val EXTERNAL_INPUT_TYPES = intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_LINE_ANALOG
        )

        internal fun isBluetoothMicType(deviceType: Int): Boolean =
            deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                deviceType == AudioDeviceInfo.TYPE_HEARING_AID

        internal fun shouldSuppressBluetoothSco(
            targetDeviceType: Int,
            scope: MicScope,
            audioMode: Int
        ): Boolean {
            if (targetDeviceType <= 0 || isBluetoothMicType(targetDeviceType)) return false
            return when (scope) {
                MicScope.ALL -> true
                MicScope.MEDIA_ONLY -> audioMode == AudioManager.MODE_NORMAL
            }
        }
    }
}
