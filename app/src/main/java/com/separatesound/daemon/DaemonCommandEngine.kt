package com.separatesound.daemon

import android.os.Handler
import android.os.Looper
import com.separatesound.data.MicScope
import com.separatesound.data.RoutingDirection
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared privileged command processor used by both Root ([AudioRoutingDaemon]) and
 * Shizuku ([com.separatesound.shizuku.ShizukuEngineService]) audio transports.
 */
class DaemonCommandEngine(
    context: android.content.Context,
    private val mainHandler: Handler,
    private val emit: (String) -> Unit
) {
    private val policyController = AudioPolicyController(context)
    private val focusController = FocusController(context)
    private val micController = MicPreferenceController(context)
    private val volumeController = DeviceVolumeController(context)
    private val appVolumeController = PerAppVolumeController(context, mainHandler)
    private val quickCollector = QuickStateCollector(context)

    init {
        policyController.isBtScoSuppressedProvider = { micController.isSuppressingBluetoothSco }
        micController.onSuppressionStateChanged = { policyController.reevaluateAudioMode() }
        policyController.onRoutingStateChanged = { speakerName ->
            syncAppVolumeTargets()
            emit(
                DaemonProtocol.appliedEvent(
                    uids = policyController.excludedUids,
                    active = policyController.isActive,
                    multiFocus = focusController.isEnabled,
                    speakerName = speakerName,
                    pausedForCall = policyController.isPausedForCall,
                    direction = policyController.direction.name
                )
            )
        }
    }

    /**
     * Processes one JSON command synchronously on the main handler. Returns `true` when CMD_STOP
     * was received and shutdown should begin.
     */
    fun handleCommandSync(line: String): Boolean {
        val json = try {
            JSONObject(line)
        } catch (t: Throwable) {
            emit(DaemonProtocol.errorEvent("Invalid command JSON: ${t.message}"))
            return false
        }

        return when (val cmd = json.optString("cmd")) {
            DaemonProtocol.CMD_START,
            DaemonProtocol.CMD_UPDATE_UIDS -> {
                val uids = DaemonProtocol.parseUids(json)
                val dirRaw = DaemonProtocol.parseDirection(json)
                val direction = RoutingDirection.entries.firstOrNull { it.name == dirRaw }
                    ?: RoutingDirection.EXTERNAL_DEFAULT
                val extType = DaemonProtocol.parseExtDeviceType(json)
                val extAddr = DaemonProtocol.parseExtAddress(json)
                val routeAlertsToPhone = DaemonProtocol.parseRouteAlertsToPhone(json)
                val err = runOnMainSync {
                    val speakerName = policyController.startOrUpdate(
                        uids = uids,
                        direction = direction,
                        externalDeviceType = extType,
                        externalAddress = extAddr,
                        routeAlertsToPhone = routeAlertsToPhone
                    )
                    syncAppVolumeTargets()
                    val multiFocus = focusController.enable()
                    emit(
                        DaemonProtocol.appliedEvent(
                            uids = uids,
                            active = policyController.isActive,
                            multiFocus = multiFocus,
                            speakerName = speakerName,
                            pausedForCall = policyController.isPausedForCall,
                            direction = policyController.direction.name
                        )
                    )
                }
                if (err != null) {
                    emit(DaemonProtocol.errorEvent(err.message ?: err.javaClass.simpleName))
                }
                false
            }

            DaemonProtocol.CMD_GET_VOLUMES -> {
                val extType = json.optInt("extType", 0)
                val extAddr = json.optString("extAddr", "")
                val err = runOnMainSync {
                    val snap = volumeController.getVolumes(extType, extAddr, appVolumeController)
                    emit(
                        DaemonProtocol.volumesEvent(
                            speakerPercent = snap.speakerPercent,
                            externalPercent = snap.externalPercent,
                            supported = snap.supported,
                            speakerSupported = snap.speakerSupported,
                            externalSupported = snap.externalSupported
                        )
                    )
                }
                if (err != null) {
                    emit(DaemonProtocol.errorEvent(err.message ?: err.javaClass.simpleName))
                }
                false
            }

            DaemonProtocol.CMD_SET_VOLUME -> {
                val devType = json.optInt("deviceType", 0)
                val addr = json.optString("address", "")
                val percent = json.optInt("percent", 100)
                val extType = json.optInt("extType", 0)
                val extAddr = json.optString("extAddr", "")
                val seq = json.optLong("seq", 0L)
                val err = runOnMainSync {
                    val snap = volumeController.setVolume(
                        devType,
                        addr,
                        percent,
                        extType,
                        extAddr,
                        appVolumeController
                    )
                    emit(
                        DaemonProtocol.volumesEvent(
                            speakerPercent = snap.speakerPercent,
                            externalPercent = snap.externalPercent,
                            supported = snap.supported,
                            speakerSupported = snap.speakerSupported,
                            externalSupported = snap.externalSupported,
                            seq = seq
                        )
                    )
                }
                if (err != null) {
                    emit(DaemonProtocol.errorEvent(err.message ?: err.javaClass.simpleName))
                }
                false
            }

            DaemonProtocol.CMD_GET_QUICK_APPS -> {
                val err = runOnMainSync {
                    val snap = quickCollector.collect()
                    emit(DaemonProtocol.quickAppsEvent(snap.foregroundPackage, snap.sessions))
                }
                if (err != null) {
                    emit(DaemonProtocol.errorEvent(err.message ?: err.javaClass.simpleName))
                }
                false
            }

            DaemonProtocol.CMD_SET_MIC -> {
                val micKey = DaemonProtocol.parseMicKey(json)
                val deviceType = DaemonProtocol.parseMicDeviceType(json)
                val address = DaemonProtocol.parseMicAddress(json)
                val scopeRaw = DaemonProtocol.parseMicScope(json)
                val scope = MicScope.entries.firstOrNull { it.name == scopeRaw } ?: MicScope.ALL
                val err = runOnMainSync {
                    val result = micController.apply(
                        micKey = micKey,
                        deviceType = deviceType,
                        address = address,
                        scope = scope
                    )
                    emit(
                        DaemonProtocol.micAppliedEvent(
                            active = result.active,
                            micKey = result.micKey,
                            label = result.label,
                            scope = result.scope.name
                        )
                    )
                }
                if (err != null) {
                    emit(DaemonProtocol.errorEvent(err.message ?: err.javaClass.simpleName))
                }
                false
            }

            DaemonProtocol.CMD_STOP_ROUTING -> {
                val err = runOnMainSync {
                    policyController.stop()
                    focusController.restore()
                    appVolumeController.restoreAll()
                    emit(
                        DaemonProtocol.appliedEvent(
                            uids = IntArray(0),
                            active = false,
                            multiFocus = false,
                            speakerName = "",
                            pausedForCall = false,
                            direction = policyController.direction.name
                        )
                    )
                }
                if (err != null) {
                    emit(DaemonProtocol.errorEvent(err.message ?: err.javaClass.simpleName))
                }
                false
            }

            DaemonProtocol.CMD_PING -> {
                val err = runOnMainSync {
                    emit(DaemonProtocol.pongEvent(policyController.isActive, policyController.excludedUids))
                }
                if (err != null) {
                    emit(DaemonProtocol.errorEvent(err.message ?: err.javaClass.simpleName))
                }
                false
            }

            DaemonProtocol.CMD_STOP -> true

            else -> {
                emit(DaemonProtocol.errorEvent("Unknown command: $cmd"))
                false
            }
        }
    }

    fun shutdown() {
        runOnMainSync {
            policyController.onRoutingStateChanged = null
            policyController.stop()
            focusController.restore()
            appVolumeController.restoreAll()
            micController.onSuppressionStateChanged = null
            micController.restore()
        }
    }

    private fun syncAppVolumeTargets() {
        when {
            policyController.isActive && policyController.direction == RoutingDirection.PHONE_DEFAULT ->
                appVolumeController.setTargets(policyController.separatedUids)
            policyController.isPausedForCall && policyController.direction == RoutingDirection.PHONE_DEFAULT ->
                appVolumeController.suspendForCall()
            else ->
                appVolumeController.restoreAll()
        }
    }

    private fun runOnMainSync(block: () -> Unit): Throwable? {
        if (Looper.myLooper() == mainHandler.looper) {
            return runCatching(block).exceptionOrNull()
        }
        val latch = CountDownLatch(1)
        val error = AtomicReference<Throwable?>(null)
        if (!mainHandler.post {
                try {
                    block()
                } catch (t: Throwable) {
                    error.set(t)
                } finally {
                    latch.countDown()
                }
            }
        ) {
            return IllegalStateException("Main looper is shutting down")
        }
        latch.await()
        return error.get()
    }
}
