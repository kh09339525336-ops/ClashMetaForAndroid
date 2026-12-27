package com.github.kr328.clash

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.bridge.Bridge
import com.github.kr328.clash.core.model.FetchStatus
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.remote.StatusClient
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.service.remote.IFetchObserver
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {
    private val profileMutex = Mutex()
    private var autoProvisionStarted = false
    private var configUpdateInProgress = false

    private var vpnState: MainDesign.ConnectionState = MainDesign.ConnectionState.Disconnected
    private var selectedProtocol: MainDesign.Protocol = MainDesign.Protocol.Auto
    private var sessionStartElapsed = 0L
    private var preferCurrentSelectionOnce = false

    private var verificationJob: Job? = null
    private var connectWatchJob: Job? = null
    private var timerJob: Job? = null
    private var trafficJob: Job? = null
    private var pingJob: Job? = null
    private var protocolJob: Job? = null

    /** Result of probing one protocol/selection candidate. */
    private sealed class StageProbe {
        /** A non-Iran exit answered: the best possible outcome. */
        data class NonIran(val info: RofghaProbe.ExitInfo) : StageProbe()

        /**
         * The tunnel carries real traffic but the exit reports Iran (WARP) — or only
         * generate_204 answered. Valid: the user gets connected and the badge stays honest.
         */
        data class IranOrAlive(val info: RofghaProbe.ExitInfo?) : StageProbe()

        /** Nothing answered inside the window. */
        object None : StageProbe()
    }

    /** Ordered fallback list tried by the ⚡ خودکار chip. */
    private enum class AutoStage { AmneziaWG, Masque, VpnGate, WarpInWarp }

    /** One selector patch set (main group target + landing group target) to test. */
    private data class SelectionPlan(
        val label: String,
        val mainTarget: String?,
        val landingTarget: String?
    )

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        design.setDisconnected()
        vpnState = MainDesign.ConnectionState.Disconnected

        selectedProtocol = loadSavedProtocol()
        design.setProtocolSelected(selectedProtocol)

        if (!autoProvisionStarted) {
            autoProvisionStarted = true
            this@MainActivity.launch { autoProvisionDefaultProfile() }
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    handleEvent(it)
                }
                design.requests.onReceive { request ->
                    when (request) {
                        is MainDesign.Request.ToggleStatus -> handleToggle()
                        is MainDesign.Request.SelectProtocol -> this@MainActivity.launch {
                            handleSelectProtocol(request.protocol)
                        }
                        is MainDesign.Request.UpdateConfig -> this@MainActivity.launch {
                            refreshDefaultProfile()
                        }
                        is MainDesign.Request.OpenSupport -> openSupport()
                    }
                }
            }
        }
    }

    // ---------------- Event handling ----------------

    private suspend fun handleEvent(event: Event) {
        when (event) {
            Event.ActivityStart -> {
                val running = queryVpnRunning()
                when {
                    running && vpnState == MainDesign.ConnectionState.Disconnected -> {
                        this@MainActivity.launch {
                            if (!hasSavedProtocol()) syncProtocolFromClash()
                            preferCurrentSelectionOnce = true
                            beginVerification()
                        }
                    }
                    running && vpnState == MainDesign.ConnectionState.Connected -> {
                        // Returning to the app while still connected: refresh live loops
                        design?.updateTimer((SystemClock.elapsedRealtime() - sessionStartElapsed) / 1000L)
                        startLoops()
                    }
                    !running && (vpnState == MainDesign.ConnectionState.Connected ||
                        vpnState == MainDesign.ConnectionState.Verifying) -> {
                        onStoppedUi()
                    }
                }
            }
            Event.ActivityStop -> {
                cancelLoops()
            }
            Event.ClashStart -> {
                if (vpnState == MainDesign.ConnectionState.Connecting ||
                    vpnState == MainDesign.ConnectionState.Disconnected
                ) {
                    this@MainActivity.launch { beginVerification() }
                }
            }
            Event.ClashStop, Event.ServiceRecreated -> {
                onStoppedUi()
            }
            Event.ProfileLoaded -> {
                // The core just (re)loaded the profile. Nothing is applied blindly any more: the
                // verification flow patches the selectors itself right before probing them.
                this@MainActivity.launch {
                    when (vpnState) {
                        MainDesign.ConnectionState.Connected -> restartVerification()
                        MainDesign.ConnectionState.Connecting,
                        MainDesign.ConnectionState.Disconnected -> {
                            if (queryVpnRunning()) beginVerification()
                        }
                        else -> Unit
                    }
                }
            }
            else -> Unit
        }
    }

    private suspend fun onStoppedUi() {
        cancelAllJobs()
        preferCurrentSelectionOnce = false
        vpnState = MainDesign.ConnectionState.Disconnected
        design?.setDisconnected()
    }

    private fun cancelConnectWatch() {
        connectWatchJob?.cancel()
        connectWatchJob = null
    }

    private fun cancelTimerTrafficPing() {
        timerJob?.cancel()
        timerJob = null
        trafficJob?.cancel()
        trafficJob = null
        pingJob?.cancel()
        pingJob = null
    }

    private fun cancelLoops() {
        cancelTimerTrafficPing()
    }

    private fun cancelAllJobs() {
        cancelConnectWatch()
        verificationJob?.cancel()
        verificationJob = null
        cancelLoops()
    }

    // ---------------- Toggle / connect / verify ----------------

    private suspend fun handleToggle() {
        when (vpnState) {
            MainDesign.ConnectionState.Disconnected -> startClashAndVerify()
            MainDesign.ConnectionState.Connecting,
            MainDesign.ConnectionState.Verifying,
            MainDesign.ConnectionState.Connected -> {
                cancelAllJobs()
                preferCurrentSelectionOnce = false
                try {
                    stopClashService()
                } catch (_: Throwable) {
                }
                vpnState = MainDesign.ConnectionState.Disconnected
                design?.setDisconnected()
            }
        }
    }

    private suspend fun startClashAndVerify() {
        try {
            if (!prepareProfileForConnect()) return

            preferCurrentSelectionOnce = false
            vpnState = MainDesign.ConnectionState.Connecting
            design?.setConnecting(selectedProtocol)

            val vpnRequest = startClashService()

            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode != RESULT_OK) {
                    vpnState = MainDesign.ConnectionState.Disconnected
                    design?.setDisconnected()
                    return
                }

                startClashService()
            }

            cancelConnectWatch()
            connectWatchJob = this@MainActivity.launch {
                val deadline = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT_MS
                while (isActive &&
                    vpnState == MainDesign.ConnectionState.Connecting &&
                    SystemClock.elapsedRealtime() < deadline
                ) {
                    if (clashRunning || queryVpnRunning()) {
                        this@MainActivity.launch { beginVerification() }
                        return@launch
                    }
                    delay(350L)
                }

                if (isActive && vpnState == MainDesign.ConnectionState.Connecting) {
                    try {
                        stopClashService()
                    } catch (_: Throwable) {
                    }
                    vpnState = MainDesign.ConnectionState.Disconnected
                    design?.setDisconnected()
                    design?.showToast(DesignR.string.rofgha_connect_timeout, ToastDuration.Long)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Start clash failed: ${t.message}", t)
            vpnState = MainDesign.ConnectionState.Disconnected
            try {
                design?.setDisconnected()
                design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun beginVerification() {
        if (verificationJob?.isActive == true) return
        if (vpnState == MainDesign.ConnectionState.Connected) return

        cancelConnectWatch()
        cancelLoops()

        vpnState = MainDesign.ConnectionState.Verifying

        // Assigned before the first suspension point so two events (ClashStart + ProfileLoaded)
        // can never start two verification jobs at the same time.
        val job = this@MainActivity.launch {
            try {
                design?.setVerifying(null)

                // Wait until the background core has actually loaded the profile and started
                // the VPN service; otherwise any probe would just measure the direct connection.
                val startDeadline = SystemClock.elapsedRealtime() + VERIFY_START_TIMEOUT_MS
                while (isActive && vpnState == MainDesign.ConnectionState.Verifying &&
                    SystemClock.elapsedRealtime() < startDeadline && !queryVpnRunning()
                ) {
                    delay(250L)
                }
                if (!isActive || vpnState != MainDesign.ConnectionState.Verifying) return@launch

                // Which profile should the core have loaded right now? (Rofgha WARP vs free mix)
                val quickTopology = loadTopologyOnce()
                val wantFreeMix = when {
                    selectedProtocol == MainDesign.Protocol.FreeMix -> true
                    selectedProtocol == MainDesign.Protocol.Auto &&
                        quickTopology?.looksLikeFreeMixProfile() == true -> true
                    else -> false
                }
                val topology = awaitProfileTopology(wantFreeMix, TOPOLOGY_TIMEOUT_MS + PROFILE_SWITCH_TIMEOUT_MS)
                if (topology == null || !topology.isUsable) {
                    Log.w("Rofgha verify: core groups unavailable (groups=${topology?.groupNames})")
                    finishVerificationFailed()
                    return@launch
                }

                // Coming back to an already running VPN: first try whatever is selected right now
                // (4s) before patching anything, so a healthy session is never disturbed.
                if (preferCurrentSelectionOnce) {
                    preferCurrentSelectionOnce = false
                    when (val quick = probeStage(QUICK_CURRENT_WINDOW_MS)) {
                        is StageProbe.NonIran -> {
                            setAutoPrefFreeMix(false)
                            connectFromStage(quick)
                            return@launch
                        }
                        is StageProbe.IranOrAlive -> {
                            connectFromStage(quick)
                            return@launch
                        }
                        StageProbe.None -> Unit
                    }
                }

                when {
                    selectedProtocol == MainDesign.Protocol.FreeMix -> {
                        val freeOk = if (topology.looksLikeFreeMixProfile()) {
                            runFreeMixCycle(topology)
                        } else {
                            false
                        }
                        if (!freeOk && isActive && vpnState == MainDesign.ConnectionState.Verifying) {
                            Log.w("Rofgha verify: Free Mix failed -> WARP Auto")
                            selectedProtocol = MainDesign.Protocol.Auto
                            saveSelectedProtocol(selectedProtocol)
                            design?.setProtocolSelected(MainDesign.Protocol.Auto)
                            design?.showToast(DesignR.string.rofgha_free_mix_fallback_warp, ToastDuration.Long)
                            if (activateWarpProfile()) {
                                val warpTopo = awaitProfileTopology(false, PROFILE_SWITCH_TIMEOUT_MS + TOPOLOGY_TIMEOUT_MS)
                                if (warpTopo != null && warpTopo.isUsable) {
                                    runAutoCycle(warpTopo, allowFreeMixFallback = false)
                                }
                            }
                        }
                    }
                    selectedProtocol == MainDesign.Protocol.Auto && topology.looksLikeFreeMixProfile() -> {
                        // ⚡ خودکار previously landed on the free mix profile: try it first.
                        if (!runFreeMixCycle(topology) && isActive && vpnState == MainDesign.ConnectionState.Verifying) {
                            if (activateWarpProfile()) {
                                val warpTopo = awaitProfileTopology(false, PROFILE_SWITCH_TIMEOUT_MS + TOPOLOGY_TIMEOUT_MS)
                                if (warpTopo != null && warpTopo.isUsable) {
                                    runAutoCycle(warpTopo, allowFreeMixFallback = false)
                                }
                            }
                        }
                    }
                    selectedProtocol == MainDesign.Protocol.Auto -> {
                        runAutoCycle(topology)
                    }
                    else -> {
                        val plan = buildExplicitPlan(topology, selectedProtocol)
                        val applied = plan != null && applySelection(topology, plan)
                        if (!applied) {
                            // The active profile has no node for this chip: fall back to ⚡ خودکار
                            // instead of leaving the user with a dead connection.
                            Log.w("Rofgha verify: chip ${selectedProtocol.name} has no node in profile -> Auto")
                            selectedProtocol = MainDesign.Protocol.Auto
                            saveSelectedProtocol(selectedProtocol)
                            design?.setProtocolSelected(MainDesign.Protocol.Auto)
                            design?.showToast(DesignR.string.rofgha_protocol_fallback_auto, ToastDuration.Long)
                            runAutoCycle(topology)
                        } else {
                            design?.setVerifyingLabel(plan!!.label)
                            delay(300L)
                            when (val r = probeStage(EXPLICIT_PROBE_WINDOW_MS)) {
                                is StageProbe.NonIran -> {
                                    connectFromStage(r)
                                    return@launch
                                }
                                is StageProbe.IranOrAlive -> {
                                    connectFromStage(r)
                                    return@launch
                                }
                                StageProbe.None -> Unit
                            }
                        }
                    }
                }

                if (isActive && vpnState == MainDesign.ConnectionState.Verifying) {
                    finishVerificationFailed()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w("Verification failed: ${t.message}", t)
                if (vpnState == MainDesign.ConnectionState.Verifying) {
                    finishVerificationFailed()
                }
            }
        }
        verificationJob = job
    }

    private suspend fun finishVerificationFailed() {
        try {
            stopClashService()
        } catch (_: Throwable) {
        }
        vpnState = MainDesign.ConnectionState.Disconnected
        design?.setDisconnected()
        design?.showToast(
            DesignR.string.rofgha_verification_failed,
            ToastDuration.Long
        )
    }

    private suspend fun restartVerification() {
        val previous = verificationJob
        verificationJob = null
        previous?.cancel()
        cancelLoops()
        if (vpnState != MainDesign.ConnectionState.Disconnected) {
            vpnState = MainDesign.ConnectionState.Verifying
            beginVerification()
        }
    }

    private suspend fun onVerified(probe: RofghaProbe.ExitInfo, pingMs: Int) {
        if (vpnState != MainDesign.ConnectionState.Verifying &&
            vpnState != MainDesign.ConnectionState.Connecting
        ) return
        vpnState = MainDesign.ConnectionState.Connected
        preferCurrentSelectionOnce = false
        sessionStartElapsed = SystemClock.elapsedRealtime()
        val countryName = if (probe.isIran) {
            // WARP often reports loc=IR (nearby PoP / preserved GeoIP) while traffic flows.
            // Keep the badge honest instead of pretending it is a foreign exit.
            "IR (CF WARP)"
        } else {
            RofghaCountries.persianName(probe.countryCode) ?: probe.countryCode
        }
        design?.setConnected(
            probe.countryCode,
            countryName,
            probe.ip,
            pingMs
        )
        startLoops()
    }

    /** Connected with a working tunnel (generate_204 passed) whose exit country is unknown. */
    private suspend fun onVerifiedTunnelOnly(pingMs: Int) {
        if (vpnState != MainDesign.ConnectionState.Verifying &&
            vpnState != MainDesign.ConnectionState.Connecting
        ) return
        vpnState = MainDesign.ConnectionState.Connected
        preferCurrentSelectionOnce = false
        sessionStartElapsed = SystemClock.elapsedRealtime()
        design?.setConnected(null, "CF WARP", "—", pingMs)
        startLoops()
    }

    private fun startLoops() {
        cancelTimerTrafficPing()

        timerJob = this@MainActivity.launch {
            while (isActive && vpnState == MainDesign.ConnectionState.Connected) {
                val seconds = (SystemClock.elapsedRealtime() - sessionStartElapsed) / 1000L
                design?.updateTimer(seconds)
                delay(500L)
            }
        }

        trafficJob = this@MainActivity.launch {
            while (isActive && vpnState == MainDesign.ConnectionState.Connected) {
                val traffic = try {
                    withClash { queryTrafficNow() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }

                if (traffic != null) {
                    val download = decodeTrafficRate(traffic and 0xFFFFFFFFL)
                    val upload = decodeTrafficRate((traffic ushr 32) and 0xFFFFFFFFL)
                    design?.updateTraffic(download, upload)
                }
                delay(500L)
            }
        }

        pingJob = this@MainActivity.launch {
            var failures = 0
            while (isActive && vpnState == MainDesign.ConnectionState.Connected) {
                val ms = withContext(Dispatchers.IO) { RofghaProbe.measurePingMs() }
                if (ms != null) {
                    failures = 0
                    design?.updatePing(ms)
                } else {
                    failures++
                    if (failures >= 3) {
                        this@MainActivity.launch { restartVerification() }
                        return@launch
                    }
                }
                delay(PING_INTERVAL_MS)
            }
        }
    }

    /**
     * Native traffic encoding (core/src/main/cpp/bridge_helper.c): the top 2 bits of each
     * 32-bit half are the unit type and the payload is value × 100 / 1024^type
     * (so payload = centi-KiB/s, centi-MiB/s, centi-GiB/s for types 1..3).
     */
    private fun decodeTrafficRate(value: Long): Long {
        val type = (value ushr 30) and 0x3L
        val data = value and 0x3FFFFFFFL
        return when (type) {
            0L -> data
            1L -> (data * 1024L) / 100L
            2L -> (data * 1024L * 1024L) / 100L
            else -> (data * 1024L * 1024L * 1024L) / 100L
        }
    }

    private suspend fun queryVpnRunning(): Boolean = withContext(Dispatchers.IO) {
        try {
            StatusClient(this@MainActivity).currentProfile() != null
        } catch (_: Throwable) {
            false
        }
    }

    // ---------------- Protocol chips & auto fallback ----------------

    private suspend fun syncProtocolFromClash() {
        val topology = awaitProfileTopology(false, 3000L) ?: return
        if (topology.looksLikeFreeMixProfile()) {
            selectedProtocol = MainDesign.Protocol.FreeMix
            design?.setProtocolSelected(MainDesign.Protocol.FreeMix)
            return
        }
        val main = topology.mainGroup ?: return
        val mainNow = topology.nowOf(main)
        if (mainNow.isBlank()) return

        val landingNow = topology.landingNow()
        val chained = landingNow.isNotBlank() && landingNow != main && landingNow != topology.landingGroup
        val effective = topology.resolveEffectiveNode()

        val detected = when {
            chained -> if (mainNow == topology.autoGroup || !effective.startsWith("AmneziaWG", true)) {
                MainDesign.Protocol.VpnGate
            } else {
                MainDesign.Protocol.WarpInWarp
            }
            mainNow == topology.autoGroup -> MainDesign.Protocol.Auto
            effective.startsWith("AmneziaWG", true) -> MainDesign.Protocol.AmneziaWG
            effective.startsWith("MASQUE", true) -> MainDesign.Protocol.Masque
            else -> MainDesign.Protocol.Auto
        }

        selectedProtocol = detected
        design?.setProtocolSelected(detected)
    }

    private suspend fun handleSelectProtocol(protocol: MainDesign.Protocol) {
        if (configUpdateInProgress) return
        if (protocolJob?.isActive == true) {
            protocolJob?.cancel()
            protocolJob = null
        }

        val job = this@MainActivity.launch {
            try {
                saveSelectedProtocol(protocol)
                if (protocol != MainDesign.Protocol.FreeMix) {
                    setAutoPrefFreeMix(false)
                }

                if (vpnState == MainDesign.ConnectionState.Disconnected ||
                    vpnState == MainDesign.ConnectionState.Connecting
                ) {
                    // VPN offline: the core is not loaded, so just remember the choice. It is
                    // applied by the verification flow right after the profile starts.
                    selectedProtocol = protocol
                    design?.setProtocolSelected(protocol)
                    return@launch
                }

                // ---- Free mix chip: switch the live core to the public VLESS/Trojan/SS profile ----
                if (protocol == MainDesign.Protocol.FreeMix) {
                    val fm = ensureFreeMixProfile()
                    if (fm == null) {
                        Log.w("Rofgha Free Mix unavailable -> Auto")
                        fallbackToAuto(DesignR.string.rofgha_free_mix_failed)
                        return@launch
                    }
                    val active = try {
                        withProfile { queryActive() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    if (active?.uuid != fm.uuid || !active.imported) {
                        try {
                            withProfile { setActive(fm) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Log.w("Rofgha Free Mix activate failed: ${t.message}")
                            fallbackToAuto(DesignR.string.rofgha_free_mix_failed)
                            return@launch
                        }
                    }
                    selectedProtocol = MainDesign.Protocol.FreeMix
                    design?.setProtocolSelected(MainDesign.Protocol.FreeMix)
                    setAutoPrefFreeMix(true)
                    if (vpnState == MainDesign.ConnectionState.Connected ||
                        vpnState == MainDesign.ConnectionState.Verifying
                    ) {
                        restartVerification()
                    }
                    return@launch
                }

                // ---- WARP-based chips: make sure Rofgha WARP is the active profile ----
                if (!isWarpProfileActive()) {
                    if (!activateWarpProfile()) {
                        fallbackToAuto(DesignR.string.rofgha_protocol_fallback_auto)
                        return@launch
                    }
                }
                val topology = awaitProfileTopology(false, TOPOLOGY_TIMEOUT_MS + PROFILE_SWITCH_TIMEOUT_MS)
                if (topology == null || !topology.isUsable) {
                    selectedProtocol = protocol
                    design?.setProtocolSelected(protocol)
                    return@launch
                }

                if (protocol == MainDesign.Protocol.Auto) {
                    val autoPlan = if (topology.hasAutoGroup) {
                        SelectionPlan("خودکار", topology.autoGroup, topology.mainGroup)
                    } else {
                        topology.pickAmnezia()?.let { SelectionPlan("خودکار", it, topology.mainGroup) }
                    }
                    if (autoPlan == null) {
                        fallbackToAuto(DesignR.string.rofgha_protocol_fallback_auto)
                        return@launch
                    }
                    selectedProtocol = MainDesign.Protocol.Auto
                    design?.setProtocolSelected(MainDesign.Protocol.Auto)
                    applySelection(topology, autoPlan)
                    preferCurrentSelectionOnce = true
                    restartVerification()
                    return@launch
                }

                val plan = buildExplicitPlan(topology, protocol)
                if (plan == null) {
                    // This profile has no node for that chip: switch back to ⚡ خودکار with a
                    // helpful message instead of killing the VPN abruptly.
                    Log.w("Rofgha chips: ${protocol.name} has no node in profile -> Auto")
                    fallbackToAuto(DesignR.string.rofgha_protocol_fallback_auto)
                    return@launch
                }

                selectedProtocol = protocol
                design?.setProtocolSelected(protocol)

                if (vpnState == MainDesign.ConnectionState.Connected ||
                    vpnState == MainDesign.ConnectionState.Verifying
                ) {
                    val applied = applySelection(topology, plan)
                    if (!applied) {
                        Log.w("Rofgha chips: could not patch selectors for ${protocol.name} -> Auto")
                        fallbackToAuto(DesignR.string.rofgha_protocol_fallback_auto)
                        return@launch
                    }
                    restartVerification()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w("Select protocol failed: ${t.message}", t)
                design?.showToast(DesignR.string.rofgha_protocol_unavailable, ToastDuration.Long)
            }
        }
        protocolJob = job
    }

    private suspend fun fallbackToAuto(toastRes: Int) {
        selectedProtocol = MainDesign.Protocol.Auto
        saveSelectedProtocol(selectedProtocol)
        design?.setProtocolSelected(MainDesign.Protocol.Auto)
        design?.showToast(toastRes, ToastDuration.Long)
        if (vpnState == MainDesign.ConnectionState.Connected ||
            vpnState == MainDesign.ConnectionState.Verifying
        ) {
            if (!isWarpProfileActive()) {
                activateWarpProfile()
            }
            preferCurrentSelectionOnce = true
            restartVerification()
        }
    }

    // ---------------- Profile helpers (Rofgha WARP + Rofgha Free Mix) ----------------

    private fun isFreeMixProfile(profile: Profile): Boolean {
        return profile.name == FREE_MIX_PROFILE_NAME
    }

    private suspend fun isWarpProfileActive(): Boolean {
        return try {
            val active = withProfile { queryActive() } ?: return false
            isDefaultProfile(active) && active.imported
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    /** Switches the active profile back to Rofgha WARP (importing it first if needed). */
    private suspend fun activateWarpProfile(): Boolean {
        return try {
            val profiles = withProfile { queryAll() }
            var warp = profiles.firstOrNull { isDefaultProfile(it) }
            if (warp == null || !warp.imported) {
                val importReady = tryImportDefaultProfileLocked()
                if (!importReady) return false
                warp = withProfile { queryAll() }.firstOrNull { isDefaultProfile(it) }
                if (warp == null || !warp.imported) return false
            }
            withProfile { setActive(warp) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Rofgha activate WARP failed: ${t.message}", t)
            false
        }
    }

    /**
     * Ensures the public free-config mix profile (`Rofgha Free Mix`) exists, is imported and is
     * fresh. Tries every verified backup subscription URL in order; returns null when all fail
     * (callers fall back to Rofgha WARP).
     */
    private suspend fun ensureFreeMixProfile(forceRefresh: Boolean = false): Profile? {
        return profileMutex.withLock {
            try {
                val profiles = withProfile { queryAll() }
                val existing = profiles.firstOrNull { isFreeMixProfile(it) }
                if (existing != null && existing.imported && !forceRefresh && existing.source in FREE_MIX_URLS) {
                    return@withLock existing
                }

                var uuid: UUID? = existing?.uuid

                for (url in FREE_MIX_URLS) {
                    try {
                        if (uuid == null) {
                            uuid = withProfile {
                                create(Profile.Type.Url, FREE_MIX_PROFILE_NAME, url)
                            }
                        } else {
                            val patchUuid = uuid!!
                            withProfile {
                                patch(
                                    patchUuid,
                                    FREE_MIX_PROFILE_NAME,
                                    url,
                                    0L,
                                    existing?.ageSecretKey
                                )
                            }
                        }

                        val pendingUuid = uuid
                        if (pendingUuid == null) continue
                        val committed = try {
                            withProfile {
                                commit(pendingUuid, IFetchObserver { })
                            }
                            true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Log.w("Rofgha Free Mix commit failed ($url): ${t.message}")
                            false
                        }

                        if (committed) {
                            val updated = withProfile { queryByUUID(pendingUuid) }
                            if (updated != null && updated.imported) {
                                Log.i("Rofgha Free Mix ready from $url (${updated.name})")
                                return@withLock updated
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w("Rofgha Free Mix url failed ($url): ${t.message}")
                    }
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w("Rofgha Free Mix ensure failed: ${t.message}")
                null
            }
        }
    }

    /** Imports Rofgha WARP if it does not exist yet (used when switching profiles live). */
    private suspend fun tryImportDefaultProfileLocked(): Boolean {
        return try {
            withProfile {
                val profiles = queryAll()
                val existing = profiles.firstOrNull { isDefaultProfile(it) }
                val uuid = if (existing == null) {
                    create(Profile.Type.Url, DEFAULT_PROFILE_NAME, DEFAULT_SUBSCRIPTION_URL)
                } else {
                    if (existing.imported) return@withProfile true
                    patch(existing.uuid, DEFAULT_PROFILE_NAME, DEFAULT_SUBSCRIPTION_URL, 0L, existing.ageSecretKey)
                    existing.uuid
                }
                try {
                    commit(uuid, IFetchObserver { })
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w("Rofgha WARP import failed: ${t.message}")
                    false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Rofgha WARP import error: ${t.message}")
            false
        }
    }

    /**
     * Makes the profile required by the selected chip active & imported before the VPN service
     * starts. Returns false when the caller should abort (e.g. WARP is still downloading).
     */
    private suspend fun prepareProfileForConnect(): Boolean {
        if (selectedProtocol == MainDesign.Protocol.FreeMix) {
            val fm = ensureFreeMixProfile()
            if (fm == null) {
                selectedProtocol = MainDesign.Protocol.Auto
                saveSelectedProtocol(selectedProtocol)
                setAutoPrefFreeMix(false)
                design?.setProtocolSelected(MainDesign.Protocol.Auto)
                design?.showToast(DesignR.string.rofgha_free_mix_failed, ToastDuration.Long)
            } else {
                val active = try {
                    withProfile { queryActive() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (active?.uuid != fm.uuid || !active.imported) {
                    try {
                        withProfile { setActive(fm) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w("Rofgha Free Mix activate failed: ${t.message}")
                        selectedProtocol = MainDesign.Protocol.Auto
                        saveSelectedProtocol(selectedProtocol)
                        design?.setProtocolSelected(MainDesign.Protocol.Auto)
                        design?.showToast(DesignR.string.rofgha_free_mix_failed, ToastDuration.Long)
                    }
                }
                if (selectedProtocol == MainDesign.Protocol.FreeMix) return true
            }
        }

        // ⚡ خودکار previously landed on Free Mix: keep using it if it is still there.
        if (selectedProtocol == MainDesign.Protocol.Auto && isAutoPrefFreeMix()) {
            val fm = try {
                withProfile { queryAll() }.firstOrNull { isFreeMixProfile(it) && it.imported }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (fm != null) {
                val active = try {
                    withProfile { queryActive() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (active?.uuid != fm.uuid || !active.imported) {
                    try {
                        withProfile { setActive(fm) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
                return true
            } else {
                setAutoPrefFreeMix(false)
            }
        }

        // WARP-based protocols (Auto / AmneziaWG / MASQUE / VPN Gate / WARP-in-WARP)
        val profiles = try {
            withProfile { queryAll() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        val warp = profiles.firstOrNull { isDefaultProfile(it) && it.imported }
        if (warp == null) {
            design?.showToast(DesignR.string.rofgha_importing, ToastDuration.Long)
            this@MainActivity.launch { refreshDefaultProfile() }
            return false
        }
        val active = try {
            withProfile { queryActive() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (active?.uuid != warp.uuid || !active.imported) {
            try {
                withProfile { setActive(warp) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w("Rofgha WARP activate failed: ${t.message}")
            }
        }
        return true
    }

    private suspend fun loadTopologyOnce(): RofghaTopology? {
        return try {
            withClash { RofghaTopology.load(this) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Waits until the core reports a usable topology of the expected profile kind
     * (wantFreeMix = free mix profile, false = Rofgha WARP). Falls back to the last usable
     * topology on timeout so a missing carrier node never blocks a real connection.
     */
    private suspend fun awaitProfileTopology(wantFreeMix: Boolean, timeoutMs: Long): RofghaTopology? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: RofghaTopology? = null
        while (true) {
            val topology = loadTopologyOnce()
            if (topology != null && topology.isUsable) {
                last = topology
                if (topology.looksLikeFreeMixProfile() == wantFreeMix) return topology
            }
            if (SystemClock.elapsedRealtime() >= deadline || !isActive) return last
            delay(350L)
        }
    }

    private suspend fun refreshTopology(fallback: RofghaTopology): RofghaTopology {
        val topology = loadTopologyOnce()
        return if (topology != null && topology.isUsable) topology else fallback
    }

    /**
     * ⚡ خودکار: tries the real methods of the active subscription one after another
     * (AmneziaWG → MASQUE → VPN Gate ×2 → WARP-in-WARP). A non-Iran exit is preferred, but an
     * Iranian (WARP) exit or a passing generate_204 is accepted too — the user must not be left
     * disconnected when data actually flows. Only if every WARP stage fails completely does it
     * fall back to the public free-config mix profile (VLESS / Trojan / SS / Hysteria2).
     */
    private suspend fun runAutoCycle(initialTopology: RofghaTopology, allowFreeMixFallback: Boolean = true) {
        val failedNodes = mutableSetOf<String>()
        val failedLandings = mutableSetOf<String>()
        var attempted = 0
        var iranPlan: SelectionPlan? = null
        var iranInfo: RofghaProbe.ExitInfo? = null

        for (stage in AUTO_STAGES) {
            if (!isActive || vpnState != MainDesign.ConnectionState.Verifying) return

            val topology = refreshTopology(initialTopology)
            val plan = buildAutoPlan(topology, stage, failedNodes, failedLandings) ?: continue

            design?.setVerifyingLabel(plan.label)
            val applied = applySelection(topology, plan)
            if (!applied) {
                Log.w("Rofgha auto: cannot apply ${plan.label} (main=${plan.mainTarget}, landing=${plan.landingTarget})")
                markFailed(topology, plan, failedNodes, failedLandings)
                continue
            }

            attempted++
            Log.i("Rofgha auto: testing ${plan.label} via main=${plan.mainTarget} landing=${plan.landingTarget}")
            delay(350L)

            val window = if (attempted == 1) FIRST_PROBE_WINDOW_MS else NEXT_PROBE_WINDOW_MS
            when (val r = probeStage(window)) {
                is StageProbe.NonIran -> {
                    setAutoPrefFreeMix(false)
                    connectFromStage(r)
                    return
                }
                is StageProbe.IranOrAlive -> {
                    if (iranPlan == null) {
                        iranPlan = plan
                        iranInfo = r.info
                    }
                    markFailed(topology, plan, failedNodes, failedLandings)
                }
                StageProbe.None -> markFailed(topology, plan, failedNodes, failedLandings)
            }
        }

        if (attempted == 0) {
            Log.w("Rofgha auto: no usable protocol node found in the active profile")
        }

        if (iranPlan != null && isActive && vpnState == MainDesign.ConnectionState.Verifying) {
            // No non-Iran exit was found, but traffic really flows through one of the WARP
            // methods: go back to it and connect (badge shows 🇮🇷 IR (CF WARP) honestly).
            Log.i("Rofgha auto: accepting Iran/alive candidate ${iranPlan.label}")
            val topology = refreshTopology(initialTopology)
            applySelection(topology, iranPlan)
            delay(400L)
            setAutoPrefFreeMix(false)
            connectFromStage(StageProbe.IranOrAlive(iranInfo))
            return
        }

        if (allowFreeMixFallback && isActive && vpnState == MainDesign.ConnectionState.Verifying) {
            tryFreeMixFallback()
        }
    }

    /** Switches to the public free-config mix profile and runs its node cycle. */
    private suspend fun tryFreeMixFallback(): Boolean {
        if (!isActive || vpnState != MainDesign.ConnectionState.Verifying) return false
        Log.i("Rofgha auto: WARP methods failed -> trying Rofgha Free Mix")
        design?.setVerifyingLabel("VLESS / V2Ray")
        val fm = ensureFreeMixProfile() ?: return false
        val active = try {
            withProfile { queryActive() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (active?.uuid != fm.uuid || !active.imported) {
            try {
                withProfile { setActive(fm) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w("Rofgha Free Mix activate failed: ${t.message}")
                return false
            }
        }
        val topology = awaitProfileTopology(true, PROFILE_SWITCH_TIMEOUT_MS + TOPOLOGY_TIMEOUT_MS)
        if (topology == null || !topology.isUsable || !topology.looksLikeFreeMixProfile()) {
            Log.w("Rofgha Free Mix topology unavailable")
            restoreWarpProfileAfterFreeMix()
            return false
        }
        val ok = runFreeMixCycle(topology)
        if (!ok) {
            restoreWarpProfileAfterFreeMix()
        }
        return ok
    }

    private suspend fun restoreWarpProfileAfterFreeMix() {
        try {
            activateWarpProfile()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    private fun buildFreeMixPlans(topology: RofghaTopology): List<SelectionPlan> {
        val main = topology.mainGroup ?: return emptyList()
        val label = FREE_MIX_LABEL
        val out = mutableListOf<SelectionPlan>()
        topology.autoGroup?.let { out.add(SelectionPlan(label, it, null)) }
        val nodes = topology.nodesOf(main)
            .filter { !it.isGroup && !topology.isSpecialNode(it) }
            .sortedWith(compareBy({ if (it.delay > 0) 0 else 1 }, { it.delay }))
        for (node in nodes) {
            if (out.size >= FREE_MIX_MAX_ATTEMPTS) break
            out.add(SelectionPlan(label, node.name, null))
        }
        return out
    }

    /**
     * Tries the free mix profile: its url-test group first, then up to a few fastest nodes.
     * Same acceptance rules as the WARP cycle: non-Iran first, IR/alive accepted.
     */
    private suspend fun runFreeMixCycle(initialTopology: RofghaTopology): Boolean {
        val plans = buildFreeMixPlans(initialTopology)
        if (plans.isEmpty()) {
            Log.w("Rofgha Free Mix: no selectable nodes in profile")
            return false
        }

        var iranPlan: SelectionPlan? = null
        var iranInfo: RofghaProbe.ExitInfo? = null
        var attempted = 0

        for (plan in plans) {
            if (!isActive || vpnState != MainDesign.ConnectionState.Verifying) return false
            val target = plan.mainTarget ?: continue
            val topology = refreshTopology(initialTopology)
            val exists = target == topology.autoGroup ||
                topology.nodesOf(topology.mainGroup).any { it.name == target }
            if (!exists) continue
            design?.setVerifyingLabel(plan.label)
            val applied = applySelection(topology, SelectionPlan(plan.label, target, null))
            if (!applied) continue
            attempted++
            Log.i("Rofgha Free Mix: testing $target")
            delay(350L)
            val window = if (attempted == 1) FREE_MIX_FIRST_WINDOW_MS else FREE_MIX_NEXT_WINDOW_MS
            when (val r = probeStage(window)) {
                is StageProbe.NonIran -> {
                    setAutoPrefFreeMix(true)
                    connectFromStage(r)
                    return true
                }
                is StageProbe.IranOrAlive -> {
                    if (iranPlan == null) {
                        iranPlan = SelectionPlan(plan.label, target, null)
                        iranInfo = r.info
                    }
                }
                StageProbe.None -> Unit
            }
        }

        if (iranPlan != null && isActive && vpnState == MainDesign.ConnectionState.Verifying) {
            val topology = refreshTopology(initialTopology)
            applySelection(topology, iranPlan)
            delay(400L)
            setAutoPrefFreeMix(true)
            connectFromStage(StageProbe.IranOrAlive(iranInfo))
            return true
        }
        return false
    }

    private suspend fun probeRound(timeoutMs: Long): StageProbe {
        val result = withContext(Dispatchers.IO) { RofghaProbe.probeExitInfo(timeoutMs) }
        return when (result) {
            is RofghaProbe.ProbeResult.Exit -> {
                if (result.info.isIran) StageProbe.IranOrAlive(result.info) else StageProbe.NonIran(result.info)
            }
            RofghaProbe.ProbeResult.NoResponse -> {
                val alive = withContext(Dispatchers.IO) { RofghaProbe.probeTunnelAlive(2000L) }
                if (alive) StageProbe.IranOrAlive(null) else StageProbe.None
            }
        }
    }

    /** Probes one candidate for up to [windowMs]; returns the first valid result. */
    private suspend fun probeStage(windowMs: Long): StageProbe {
        val deadline = SystemClock.elapsedRealtime() + windowMs
        while (isActive && vpnState == MainDesign.ConnectionState.Verifying) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) break
            when (val r = probeRound(remaining.coerceAtMost(RofghaProbe.ROUND_TIMEOUT_MS))) {
                is StageProbe.NonIran -> return r
                is StageProbe.IranOrAlive -> return r
                StageProbe.None -> delay(250L)
            }
        }
        return StageProbe.None
    }

    private suspend fun connectFromStage(r: StageProbe) {
        when (r) {
            is StageProbe.NonIran -> {
                val ping = withContext(Dispatchers.IO) { RofghaProbe.measurePingMs() } ?: r.info.elapsedMs
                onVerified(r.info, ping)
            }
            is StageProbe.IranOrAlive -> {
                val ping = withContext(Dispatchers.IO) { RofghaProbe.measurePingMs() }
                    ?: (r.info?.elapsedMs ?: 1)
                if (r.info != null) {
                    onVerified(r.info, ping)
                } else {
                    onVerifiedTunnelOnly(ping)
                }
            }
            StageProbe.None -> Unit
        }
    }

    private fun buildAutoPlan(
        topology: RofghaTopology,
        stage: AutoStage,
        failedNodes: MutableSet<String>,
        failedLandings: MutableSet<String>
    ): SelectionPlan? {
        val main = topology.mainGroup ?: return null
        return when (stage) {
            AutoStage.AmneziaWG -> {
                val node = topology.pickAmnezia(failedNodes) ?: return null
                SelectionPlan(stageLabel(stage), node, main)
            }
            AutoStage.Masque -> {
                val node = topology.pickMasque(failedNodes) ?: return null
                SelectionPlan(stageLabel(stage), node, main)
            }
            AutoStage.VpnGate -> {
                val landing = topology.pickLanding(failedLandings) ?: return null
                val carrier = if (topology.hasAutoGroup) {
                    topology.autoGroup
                } else {
                    topology.pickAmnezia(failedNodes) ?: main
                }
                SelectionPlan(stageLabel(stage), carrier, landing)
            }
            AutoStage.WarpInWarp -> {
                val carrier = topology.pickAmnezia(failedNodes)
                    ?: topology.pickMasque(failedNodes)
                    ?: return null
                val landing = topology.pickLanding(failedLandings)
                SelectionPlan(stageLabel(stage), carrier, landing ?: main)
            }
        }
    }

    private fun buildExplicitPlan(topology: RofghaTopology, protocol: MainDesign.Protocol): SelectionPlan? {
        val main = topology.mainGroup ?: return null
        return when (protocol) {
            MainDesign.Protocol.Auto -> {
                if (topology.hasAutoGroup) {
                    SelectionPlan("خودکار", topology.autoGroup, main)
                } else {
                    topology.pickAmnezia()?.let { SelectionPlan("خودکار", it, main) }
                }
            }
            MainDesign.Protocol.AmneziaWG -> {
                topology.pickAmnezia()?.let { SelectionPlan("AmneziaWG", it, main) }
            }
            MainDesign.Protocol.Masque -> {
                topology.pickMasque()?.let { SelectionPlan("MASQUE", it, main) }
            }
            MainDesign.Protocol.VpnGate -> {
                val landing = topology.pickLanding() ?: return null
                val carrier = if (topology.hasAutoGroup) {
                    topology.autoGroup
                } else {
                    topology.pickAmnezia() ?: main
                }
                SelectionPlan("VPN Gate", carrier, landing)
            }
            MainDesign.Protocol.WarpInWarp -> {
                val carrier = topology.pickAmnezia() ?: topology.pickMasque() ?: return null
                val landing = topology.pickLanding()
                SelectionPlan("WARP-in-WARP", carrier, landing ?: main)
            }
            // Handled by the dedicated Free Mix cycle (runFreeMixCycle) on its own profile.
            MainDesign.Protocol.FreeMix -> null
        }
    }

    private fun stageLabel(stage: AutoStage): String {
        return when (stage) {
            AutoStage.AmneziaWG -> "AmneziaWG"
            AutoStage.Masque -> "MASQUE"
            AutoStage.VpnGate -> "VPN Gate"
            AutoStage.WarpInWarp -> "WARP-in-WARP"
        }
    }

    private fun markFailed(
        topology: RofghaTopology,
        plan: SelectionPlan,
        failedNodes: MutableSet<String>,
        failedLandings: MutableSet<String>
    ) {
        val mainTarget = plan.mainTarget
        if (!mainTarget.isNullOrBlank() && mainTarget != topology.mainGroup && mainTarget != topology.autoGroup) {
            if (topology.amneziaNodes().any { it.name == mainTarget } ||
                topology.masqueNodes().any { it.name == mainTarget }
            ) {
                failedNodes.add(mainTarget)
            }
        }
        val landingTarget = plan.landingTarget
        if (!landingTarget.isNullOrBlank() && topology.hasLandingGroup &&
            landingTarget != topology.mainGroup && landingTarget != topology.landingGroup
        ) {
            if (topology.landingNodes().any { it.name == landingTarget }) {
                failedLandings.add(landingTarget)
            }
        }
    }

    /**
     * Applies a plan with the live core: main selector → target, landing selector → target.
     * Nothing is written to the subscription itself; only existing selectors are patched.
     */
    private suspend fun applySelection(topology: RofghaTopology, plan: SelectionPlan): Boolean = withClash {
        val main = topology.mainGroup ?: return@withClash false
        var ok = true

        val mainTarget = plan.mainTarget
        if (!mainTarget.isNullOrBlank() && mainTarget != main) {
            val patched = try {
                patchSelector(main, mainTarget)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (!patched) {
                Log.w("Rofgha patch failed: $main -> $mainTarget")
                ok = false
            }
        }

        val landing = topology.landingGroup
        val landingTarget = plan.landingTarget
        if (ok && landing != null && !landingTarget.isNullOrBlank() && landingTarget != landing) {
            val patched = try {
                patchSelector(landing, landingTarget)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (!patched) {
                Log.w("Rofgha patch failed: $landing -> $landingTarget")
                ok = false
            }
        }
        ok
    }

    // ---------------- Saved chip preference ----------------

    private fun loadSavedProtocol(): MainDesign.Protocol {
        return try {
            val saved = getSharedPreferences(PROTOCOL_PREFS, MODE_PRIVATE).getString(PROTOCOL_KEY, null)
            MainDesign.Protocol.values().firstOrNull { it.name == saved } ?: MainDesign.Protocol.Auto
        } catch (_: Throwable) {
            MainDesign.Protocol.Auto
        }
    }

    private fun hasSavedProtocol(): Boolean {
        return try {
            getSharedPreferences(PROTOCOL_PREFS, MODE_PRIVATE).getString(PROTOCOL_KEY, null) != null
        } catch (_: Throwable) {
            false
        }
    }

    private fun saveSelectedProtocol(protocol: MainDesign.Protocol) {
        try {
            getSharedPreferences(PROTOCOL_PREFS, MODE_PRIVATE)
                .edit()
                .putString(PROTOCOL_KEY, protocol.name)
                .apply()
        } catch (_: Throwable) {
        }
    }

    /** Remembers whether ⚡ خودکار last succeeded on the free mix profile. */
    private fun isAutoPrefFreeMix(): Boolean {
        return try {
            getSharedPreferences(PROTOCOL_PREFS, MODE_PRIVATE).getBoolean(PREF_AUTO_FREE_MIX, false)
        } catch (_: Throwable) {
            false
        }
    }

    private fun setAutoPrefFreeMix(freeMix: Boolean) {
        try {
            getSharedPreferences(PROTOCOL_PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_AUTO_FREE_MIX, freeMix)
                .apply()
        } catch (_: Throwable) {
        }
    }

    // ---------------- Default profile & update modal ----------------

    private fun isDefaultProfile(profile: Profile): Boolean {
        return profile.name == DEFAULT_PROFILE_NAME || profile.source == DEFAULT_SUBSCRIPTION_URL
    }

    private suspend fun autoProvisionDefaultProfile() {
        try {
            var needsDownload = false

            profileMutex.withLock {
                val profiles = withProfile { queryAll() }
                val existing = profiles.firstOrNull { isDefaultProfile(it) }
                val active = withProfile { queryActive() }

                when {
                    existing == null && profiles.isEmpty() -> needsDownload = true
                    existing != null && !existing.imported -> needsDownload = true
                    existing != null && existing.imported && active == null -> {
                        withProfile { setActive(existing) }
                    }
                    else -> Unit
                }
            }

            if (needsDownload) {
                refreshDefaultProfile()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Rofgha auto provision failed: ${t.message}", t)
            try {
                design?.showToast(DesignR.string.rofgha_import_failed, ToastDuration.Long)
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun refreshDefaultProfile() {
        if (configUpdateInProgress) return
        configUpdateInProgress = true

        val currentDesign = design

        try {
            currentDesign?.showUpdateModal()
            currentDesign?.setUpdateStep(1, MainDesign.StepState.Current, progress = 10)

            val wasImport: Boolean
            val success: Boolean

            val lockResult = profileMutex.withLock {
                val profiles = withProfile { queryAll() }
                val existing = profiles.firstOrNull { isDefaultProfile(it) }

                val importNeeded = existing == null || !existing.imported

                val uuid: UUID = try {
                    if (existing == null) {
                        withProfile {
                            create(Profile.Type.Url, DEFAULT_PROFILE_NAME, DEFAULT_SUBSCRIPTION_URL)
                        }
                    } else {
                        if (!existing.imported) {
                            existing.uuid
                        } else {
                            withProfile {
                                patch(
                                    existing.uuid,
                                    DEFAULT_PROFILE_NAME,
                                    DEFAULT_SUBSCRIPTION_URL,
                                    0L,
                                    existing.ageSecretKey
                                )
                            }
                            existing.uuid
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w("Rofgha prepare profile failed: ${t.message}", t)
                    return@withLock Triple(importNeeded, false, 1)
                }

                val sawConfig = AtomicBoolean(false)
                val sawVerifying = AtomicBoolean(false)

                val ok = try {
                    withProfile {
                        commit(uuid, IFetchObserver { status ->
                            when (status.action) {
                                FetchStatus.Action.FetchConfiguration -> {
                                    val first = sawConfig.compareAndSet(false, true)
                                    val percent = if (status.max > 0) {
                                        (25 + (status.progress.toFloat() / status.max * 50f).toInt())
                                    } else {
                                        45
                                    }
                                    this@MainActivity.launch(Dispatchers.Main) {
                                        if (first) {
                                            currentDesign?.setUpdateStep(1, MainDesign.StepState.Done)
                                        }
                                        currentDesign?.setUpdateStep(
                                            2,
                                            MainDesign.StepState.Current,
                                            progress = percent.coerceIn(25, 75)
                                        )
                                    }
                                }
                                FetchStatus.Action.Verifying -> {
                                    val first = sawVerifying.compareAndSet(false, true)
                                    this@MainActivity.launch(Dispatchers.Main) {
                                        if (first) {
                                            currentDesign?.setUpdateStep(1, MainDesign.StepState.Done)
                                            currentDesign?.setUpdateStep(2, MainDesign.StepState.Done)
                                        }
                                        currentDesign?.setUpdateStep(
                                            3,
                                            MainDesign.StepState.Current,
                                            progress = 88
                                        )
                                    }
                                }
                                else -> Unit
                            }
                        })
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w("Rofgha commit failed: ${t.message}", t)
                    false
                }

                if (ok) {
                    try {
                        withProfile {
                            val updated = queryByUUID(uuid)
                            val currentActive = queryActive()
                            // Do not steal the active profile from Rofgha Free Mix; only take
                            // over when nothing is active yet or WARP is already the active one.
                            val mayTakeOver = currentActive == null || isDefaultProfile(currentActive)
                            if (updated != null && updated.imported && !updated.active && mayTakeOver) {
                                setActive(updated)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w("Rofgha activate failed: ${t.message}", t)
                    }
                }

                val failedStep = when {
                    sawVerifying.get() -> 3
                    sawConfig.get() -> 2
                    else -> 1
                }

                Triple(importNeeded, ok, failedStep).also {
                    if (ok) {
                        lastSawConfig = sawConfig.get()
                        lastSawVerifying = sawVerifying.get()
                    }
                }
            }

            wasImport = lockResult.first
            success = lockResult.second
            val failedStep = lockResult.third

            if (success) {
                if (!lastSawConfig && !lastSawVerifying) {
                    currentDesign?.setUpdateStep(1, MainDesign.StepState.Done)
                    currentDesign?.setUpdateStep(2, MainDesign.StepState.Done)
                } else if (!lastSawVerifying) {
                    currentDesign?.setUpdateStep(2, MainDesign.StepState.Done)
                }
                // Refresh the optional free-config backup profile too — only when the user
                // already has it imported; a failure here never fails the WARP update.
                try {
                    val hasFreeMix = withProfile { queryAll() }.any { isFreeMixProfile(it) && it.imported }
                    if (hasFreeMix) {
                        val refreshed = ensureFreeMixProfile(forceRefresh = true)
                        if (refreshed == null) Log.w("Rofgha Free Mix refresh failed; keeping old profile")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w("Rofgha Free Mix refresh error: ${t.message}")
                }
                currentDesign?.setUpdateStep(3, MainDesign.StepState.Done, progress = 100)
                currentDesign?.finishUpdate(true)
                currentDesign?.showToast(
                    if (wasImport) DesignR.string.rofgha_import_done else DesignR.string.rofgha_update_done,
                    ToastDuration.Long
                )
            } else {
                currentDesign?.setUpdateStep(failedStep, MainDesign.StepState.Failed)
                currentDesign?.finishUpdate(false)
                currentDesign?.showToast(DesignR.string.rofgha_update_failed, ToastDuration.Long)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Rofgha config refresh failed: ${t.message}", t)
            try {
                currentDesign?.setUpdateStep(3, MainDesign.StepState.Failed)
                currentDesign?.finishUpdate(false)
                currentDesign?.showToast(DesignR.string.rofgha_update_failed, ToastDuration.Long)
            } catch (_: Throwable) {
            }
        } finally {
            configUpdateInProgress = false
        }
    }

    private var lastSawConfig = false
    private var lastSawVerifying = false

    // ---------------- Misc ----------------

    private suspend fun openSupport() {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(TELEGRAM_SUPPORT_URL))
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            showSupportUnavailable()
        } catch (t: Throwable) {
            Log.w("Open support failed: ${t.message}", t)
            showSupportUnavailable()
        }
    }

    private suspend fun showSupportUnavailable() {
        try {
            design?.showToast(
                getString(DesignR.string.rofgha_support_unavailable, TELEGRAM_SUPPORT_URL),
                ToastDuration.Long
            )
        } catch (_: Throwable) {
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            try {
                packageManager.getPackageInfo(packageName, 0).versionName + "\n" +
                    Bridge.nativeCoreVersion().replace("_", "-")
            } catch (t: Throwable) {
                "unknown"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()
                ) { isGranted: Boolean ->
                }
            if (ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setupShortcuts()
    }

    private fun setupShortcuts() {
        // Skip dynamic shortcut setup when the app icon is hidden.
        if (uiStore.hideAppIcon) return

        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        val toggle = ShortcutInfoCompat.Builder(this, "toggle_clash")
            .setShortLabel(getString(DesignR.string.shortcut_toggle_short))
            .setLongLabel(getString(DesignR.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_all))
            .setIntent(
                Intent(Intents.ACTION_TOGGLE_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(0)
            .build()

        val start = ShortcutInfoCompat.Builder(this, "start_clash")
            .setShortLabel(getString(DesignR.string.shortcut_start_short))
            .setLongLabel(getString(DesignR.string.shortcut_start_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_on))
            .setIntent(
                Intent(Intents.ACTION_START_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(1)
            .build()

        val stop = ShortcutInfoCompat.Builder(this, "stop_clash")
            .setShortLabel(getString(DesignR.string.shortcut_stop_short))
            .setLongLabel(getString(DesignR.string.shortcut_stop_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_off))
            .setIntent(
                Intent(Intents.ACTION_STOP_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(2)
            .build()

        ShortcutManagerCompat.setDynamicShortcuts(this, listOf(toggle, start, stop))
    }

    companion object {
        const val DEFAULT_PROFILE_NAME = "Rofgha WARP"
        const val DEFAULT_SUBSCRIPTION_URL =
            "https://notes-sync-edge.notes-sync-1492.workers.dev/sub?token=208acd36e8b8909997aebf8400fe6f75"
        const val TELEGRAM_SUPPORT_URL = "https://t.me/rofaghavpn"

        // Rofgha VPN v2.1.0 — second, backup profile with public free configs
        // (VLESS / Trojan / Shadowsocks / VMess / Hysteria2) as a Clash (mihomo) YAML.
        // Both URLs were verified HTTP 200 and valid mihomo YAML on 2026-12-27:
        //   • ripaojiedian/freenode  (26 nodes: 15 vless, 6 anytls, 2 trojan, 2 vmess, 1 ss — compact)
        //   • ermaozi/get_subscribe  (598 nodes: ss, vless, hysteria2, trojan, vmess, hysteria — full mix)
        // The jsDelivr mirrors are tried after the raw.githubusercontent.com originals.
        const val FREE_MIX_PROFILE_NAME = "Rofgha Free Mix"
        const val FREE_MIX_LABEL = "VLESS / V2Ray"
        val FREE_MIX_URLS = listOf(
            "https://raw.githubusercontent.com/ripaojiedian/freenode/main/clash",
            "https://cdn.jsdelivr.net/gh/ripaojiedian/freenode@main/clash",
            "https://raw.githubusercontent.com/ermaozi/get_subscribe/main/subscribe/clash.yml",
            "https://cdn.jsdelivr.net/gh/ermaozi/get_subscribe@main/subscribe/clash.yml"
        )

        private const val PROTOCOL_PREFS = "rofgha_protocol"
        private const val PROTOCOL_KEY = "selected"
        private const val PREF_AUTO_FREE_MIX = "auto_free_mix"

        private const val CONNECT_TIMEOUT_MS = 22_000L
        private const val VERIFY_START_TIMEOUT_MS = 20_000L
        private const val TOPOLOGY_TIMEOUT_MS = 8_000L
        private const val PROFILE_SWITCH_TIMEOUT_MS = 8_000L
        private const val QUICK_CURRENT_WINDOW_MS = 4_000L
        private const val EXPLICIT_PROBE_WINDOW_MS = 12_000L
        private const val FIRST_PROBE_WINDOW_MS = 13_000L
        private const val NEXT_PROBE_WINDOW_MS = 9_000L
        private const val FREE_MIX_FIRST_WINDOW_MS = 10_000L
        private const val FREE_MIX_NEXT_WINDOW_MS = 7_000L
        private const val FREE_MIX_MAX_ATTEMPTS = 4
        private const val PING_INTERVAL_MS = 9_000L

        private val AUTO_STAGES = listOf(
            AutoStage.AmneziaWG,
            AutoStage.Masque,
            AutoStage.VpnGate,
            AutoStage.VpnGate,
            AutoStage.WarpInWarp
        )
    }
}
