package com.separatesound.daemon

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.audiopolicy.AudioMix
import android.media.audiopolicy.AudioMixingRule
import android.media.audiopolicy.AudioPolicy
import android.os.Handler
import android.os.Looper
import com.separatesound.data.RoutingDirection
import java.util.concurrent.Executor

/**
 * Manages AudioPolicy UID routing in either direction:
 * - [RoutingDirection.EXTERNAL_DEFAULT]: external sink stays default; non-selected UIDs route to speaker.
 * - [RoutingDirection.PHONE_DEFAULT]: phone speaker becomes default for media (and alerts when enabled)
 *   so hand usage and hardware volume buttons control the phone; only selected UID(s) route to external.
 */
class AudioPolicyController(private val context: Context) {
    private val audioManager: AudioManager =
        context.getSystemService(AudioManager::class.java)
            ?: error("AudioManager unavailable in system context")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { runnable -> mainHandler.post(runnable) }
    private val strategyController = StrategyPreferenceController(audioManager)
    private val uidCollector = InstalledUidCollector(context)

    private var activePolicy: AudioPolicy? = null
    private var currentSeedUids: IntArray = IntArray(0)
    private var currentDirection: RoutingDirection = RoutingDirection.EXTERNAL_DEFAULT
    private var currentExtDeviceType: Int = 0
    private var currentExtAddress: String = ""
    private var currentRouteAlertsToPhone: Boolean = true

    private var activeTargetUids: IntArray = IntArray(0)
    private var activeDirection: RoutingDirection? = null
    private var activeTargetDeviceKey: String = ""
    private var activeRouteAlerts: Boolean = true

    private var wantActive = false
    private var modeListenerRegistered = false

    var onRoutingStateChanged: ((speakerName: String) -> Unit)? = null
    var isBtScoSuppressedProvider: () -> Boolean = { false }

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        updateForAudioMode(mode)
    }

    val isActive: Boolean
        get() = activePolicy != null

    val separatedUids: IntArray
        get() = if (activeDirection == RoutingDirection.PHONE_DEFAULT) activeTargetUids else currentSeedUids

    val isPausedForCall: Boolean
        get() = wantActive && shouldPauseForAudioMode(audioManager.mode, isBtScoSuppressedProvider())

    val excludedUids: IntArray
        get() = currentSeedUids.copyOf()

    val direction: RoutingDirection
        get() = currentDirection

    fun reevaluateAudioMode() {
        updateForAudioMode(audioManager.mode)
    }

    private fun updateForAudioMode(mode: Int) {
        if (!wantActive) return
        val shouldPause = shouldPauseForAudioMode(mode, isBtScoSuppressedProvider())
        if (shouldPause) {
            if (activePolicy != null || strategyController.isApplied) {
                unregisterActivePolicy()
                val name = findBuiltinSpeaker()?.let(::deviceDisplayName) ?: "Built-in Speaker"
                onRoutingStateChanged?.invoke(name)
            }
        } else if (activePolicy == null) {
            runCatching { applyCurrentConfig() }
                .onSuccess { speakerName -> onRoutingStateChanged?.invoke(speakerName) }
        }
    }

    fun startOrUpdate(
        uids: IntArray,
        direction: RoutingDirection = RoutingDirection.EXTERNAL_DEFAULT,
        externalDeviceType: Int = 0,
        externalAddress: String = "",
        routeAlertsToPhone: Boolean = true
    ): String {
        currentSeedUids = uids.copyOf()
        currentDirection = direction
        currentExtDeviceType = externalDeviceType
        currentExtAddress = externalAddress
        currentRouteAlertsToPhone = routeAlertsToPhone
        wantActive = true
        registerModeListenerIfNeeded()

        val speaker = findBuiltinSpeaker()
            ?: error("Built-in speaker output device not found")
        val speakerName = deviceDisplayName(speaker)

        if (shouldPauseForAudioMode(audioManager.mode, isBtScoSuppressedProvider())) {
            unregisterActivePolicy()
            return speakerName
        }

        return applyCurrentConfig(speaker)
    }

    fun stop() {
        wantActive = false
        unregisterModeListener()
        currentSeedUids = IntArray(0)
        unregisterActivePolicy()
    }

    private fun applyCurrentConfig(resolvedSpeaker: AudioDeviceInfo? = null): String {
        val speaker = resolvedSpeaker ?: findBuiltinSpeaker()
            ?: error("Built-in speaker output device not found")
        val speakerName = deviceDisplayName(speaker)
        val installedApps = uidCollector.collectInstalledAppUids()

        return when (currentDirection) {
            RoutingDirection.EXTERNAL_DEFAULT -> {
                strategyController.restore()
                val targetUids = UidRoutingPlanner.selectTargetUids(installedApps, currentSeedUids)
                if (targetUids.isEmpty()) {
                    unregisterActivePolicy()
                    return speakerName
                }
                applyMixPolicy(
                    targetUids = targetUids,
                    targetDevice = speaker,
                    direction = RoutingDirection.EXTERNAL_DEFAULT,
                    routeAlerts = true,
                    speakerName = speakerName,
                    matchMediaUsageOnly = false
                )
            }

            RoutingDirection.PHONE_DEFAULT -> {
                val extDevice = findExternalSink(currentExtDeviceType, currentExtAddress)
                    ?: run {
                        unregisterActivePolicy()
                        return speakerName
                    }
                val targetUids = UidRoutingPlanner.selectMatchingPackageUids(installedApps, currentSeedUids)
                if (targetUids.isEmpty()) {
                    unregisterActivePolicy()
                    return speakerName
                }
                applyMixPolicy(
                    targetUids = targetUids,
                    targetDevice = extDevice,
                    direction = RoutingDirection.PHONE_DEFAULT,
                    routeAlerts = currentRouteAlertsToPhone,
                    speakerName = speakerName,
                    matchMediaUsageOnly = true,
                    speakerForDefaults = speaker
                )
            }
        }
    }

    private fun applyMixPolicy(
        targetUids: IntArray,
        targetDevice: AudioDeviceInfo,
        direction: RoutingDirection,
        routeAlerts: Boolean,
        speakerName: String,
        matchMediaUsageOnly: Boolean,
        speakerForDefaults: AudioDeviceInfo? = null
    ): String {
        val deviceAddr = runCatching { targetDevice.address }.getOrNull().orEmpty()
        val deviceKey = "${targetDevice.type}|$deviceAddr"
        if (
            activePolicy != null &&
            activeDirection == direction &&
            activeTargetDeviceKey == deviceKey &&
            activeRouteAlerts == routeAlerts &&
            targetUids.contentEquals(activeTargetUids)
        ) {
            if (direction == RoutingDirection.PHONE_DEFAULT && speakerForDefaults != null) {
                strategyController.applySpeakerDefaults(speakerForDefaults, includeAlerts = routeAlerts)
            }
            return speakerName
        }

        val sampleRate = resolvePreferredMixSampleRate(runCatching { targetDevice.sampleRates }.getOrNull())
        val mixFormat = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val mediaAttr = if (matchMediaUsageOnly) {
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        } else {
            null
        }
        val gameAttr = if (matchMediaUsageOnly) {
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build()
        } else {
            null
        }

        val chunks = UidRoutingPlanner.chunkUids(targetUids)
        val policyBuilder = AudioPolicy.Builder(context)
            .setLooper(Looper.getMainLooper())

        for (chunk in chunks) {
            val ruleBuilder = AudioMixingRule.Builder()
            if (mediaAttr != null && gameAttr != null) {
                ruleBuilder.addRule(mediaAttr, AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE)
                ruleBuilder.addRule(gameAttr, AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE)
            }
            for (uid in chunk) {
                ruleBuilder.addMixRule(AudioMixingRule.RULE_MATCH_UID, Integer.valueOf(uid))
            }
            val mix = AudioMix.Builder(ruleBuilder.build())
                .setFormat(mixFormat)
                .setRouteFlags(AudioMix.ROUTE_FLAG_RENDER)
                .setDevice(targetDevice)
                .build()
            policyBuilder.addMix(mix)
        }

        unregisterPolicyOnly()
        if (direction == RoutingDirection.PHONE_DEFAULT && speakerForDefaults != null) {
            strategyController.applySpeakerDefaults(speakerForDefaults, includeAlerts = routeAlerts)
        } else {
            strategyController.restore()
        }

        val newPolicy = policyBuilder.build()
        val result = try {
            AudioManagerHidden.registerAudioPolicy(audioManager, newPolicy)
        } catch (t: Throwable) {
            strategyController.restore()
            throw t
        }
        if (result != 0) {
            strategyController.restore()
            error("registerAudioPolicy failed (code=$result, dir=$direction, mixes=${chunks.size}, uids=${targetUids.size})")
        }

        activePolicy = newPolicy
        activeTargetUids = targetUids
        activeDirection = direction
        activeTargetDeviceKey = deviceKey
        activeRouteAlerts = routeAlerts
        return speakerName
    }

    private fun unregisterPolicyOnly() {
        val policy = activePolicy ?: return
        activePolicy = null
        activeTargetUids = IntArray(0)
        activeDirection = null
        activeTargetDeviceKey = ""
        runCatching {
            AudioManagerHidden.unregisterAudioPolicy(audioManager, policy)
        }
    }

    private fun unregisterActivePolicy() {
        unregisterPolicyOnly()
        strategyController.restore()
    }

    private fun registerModeListenerIfNeeded() {
        if (modeListenerRegistered) return
        runCatching {
            audioManager.addOnModeChangedListener(mainExecutor, modeListener)
            modeListenerRegistered = true
        }
    }

    private fun unregisterModeListener() {
        if (!modeListenerRegistered) return
        modeListenerRegistered = false
        runCatching {
            audioManager.removeOnModeChangedListener(modeListener)
        }
    }

    private fun findBuiltinSpeaker(): AudioDeviceInfo? {
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.isSink && it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun findExternalSink(preferredType: Int, preferredAddress: String): AudioDeviceInfo? {
        val sinks = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isSink }
        if (preferredType > 0) {
            if (preferredAddress.isNotEmpty()) {
                sinks.firstOrNull {
                    it.type == preferredType && runCatching { it.address }.getOrNull().orEmpty() == preferredAddress
                }?.let { return it }
            }
            sinks.firstOrNull { it.type == preferredType }?.let { return it }
        }
        return sinks.firstOrNull { it.type in EXTERNAL_SINK_TYPES }
    }

    private fun deviceDisplayName(device: AudioDeviceInfo): String {
        return device.productName?.toString().orEmpty().ifBlank { "Built-in Speaker" }
    }

    companion object {
        private val EXTERNAL_SINK_TYPES = intArrayOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL
        )

        internal fun shouldPauseForAudioMode(mode: Int, btScoSuppressed: Boolean): Boolean {
            if (mode == AudioManager.MODE_NORMAL) return false
            if (mode == AudioManager.MODE_IN_COMMUNICATION && btScoSuppressed) return false
            return true
        }

        fun resolvePreferredMixSampleRate(sampleRates: IntArray?): Int {
            if (sampleRates == null || sampleRates.isEmpty()) return 48_000
            if (48_000 in sampleRates) return 48_000
            if (44_100 in sampleRates) return 44_100
            return sampleRates.filter { it > 0 }.maxOrNull() ?: 48_000
        }
    }
}
