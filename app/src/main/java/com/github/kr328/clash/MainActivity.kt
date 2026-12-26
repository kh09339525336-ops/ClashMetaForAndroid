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
import com.github.kr328.clash.core.model.ProxySort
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

    private var verificationJob: Job? = null
    private var connectWatchJob: Job? = null
    private var timerJob: Job? = null
    private var trafficJob: Job? = null
    private var pingJob: Job? = null
    private var protocolJob: Job? = null

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        design.setDisconnected()
        vpnState = MainDesign.ConnectionState.Disconnected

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
                            syncProtocolFromClash()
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
                this@MainActivity.launch {
                    try {
                        applyProtocolSelection(selectedProtocol)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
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
            val active = withProfile { queryActive() }

            if (active == null || !active.imported) {
                design?.showToast(DesignR.string.rofgha_importing, ToastDuration.Long)
                this@MainActivity.launch { refreshDefaultProfile() }
                return
            }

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
        design?.setVerifying()

        val job = this@MainActivity.launch {
            try {
                val deadline = SystemClock.elapsedRealtime() + VERIFY_TIMEOUT_MS
                var attempts = 0
                var iranExitSeen = false

                while (isActive && SystemClock.elapsedRealtime() < deadline &&
                    vpnState == MainDesign.ConnectionState.Verifying
                ) {
                    // Wait until the background core has actually loaded the profile and started
                    // the VPN service; otherwise any probe would just measure the direct connection.
                    if (!queryVpnRunning()) {
                        attempts++
                        delay(400L)
                        continue
                    }

                    val probe = withContext(Dispatchers.IO) { RofghaProbe.probeExitInfo() }

                    if (probe != null) {
                        if (!probe.countryCode.equals("IR", ignoreCase = true)) {
                            val pingMs = withContext(Dispatchers.IO) {
                                RofghaProbe.measurePingMs()
                            } ?: probe.elapsedMs
                            onVerified(probe, pingMs)
                            return@launch
                        } else {
                            iranExitSeen = true
                        }
                    }

                    attempts++
                    delay(if (attempts < 3) 800L else 1400L)
                }

                if (isActive && vpnState == MainDesign.ConnectionState.Verifying) {
                    if (selectedProtocol == MainDesign.Protocol.WarpInWarp ||
                        selectedProtocol == MainDesign.Protocol.VpnGate
                    ) {
                        try {
                            val failedLanding = withClash {
                                queryProxyGroup(GROUP_LANDING, ProxySort.Default).now
                            }
                            if (failedLanding.isNotBlank()) lastFailedLanding = failedLanding
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                        }
                    }
                    try {
                        stopClashService()
                    } catch (_: Throwable) {
                    }
                    vpnState = MainDesign.ConnectionState.Disconnected
                    design?.setDisconnected()
                    design?.showToast(
                        if (iranExitSeen) DesignR.string.rofgha_exit_iran_blocked
                        else DesignR.string.rofgha_verification_failed,
                        ToastDuration.Long
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w("Verification failed: ${t.message}", t)
                if (vpnState == MainDesign.ConnectionState.Verifying) {
                    try {
                        stopClashService()
                    } catch (_: Throwable) {
                    }
                    vpnState = MainDesign.ConnectionState.Disconnected
                    design?.setDisconnected()
                    design?.showToast(DesignR.string.rofgha_verification_failed, ToastDuration.Long)
                }
            }
        }
        verificationJob = job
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
        vpnState = MainDesign.ConnectionState.Connected
        lastFailedLanding = null
        sessionStartElapsed = SystemClock.elapsedRealtime()
        design?.setConnected(
            probe.countryCode,
            RofghaCountries.persianName(probe.countryCode),
            probe.ip,
            pingMs
        )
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

    private fun decodeTrafficRate(value: Long): Long {
        val type = (value ushr 30) and 0x3L
        val data = value and 0x3FFFFFFFL
        return when (type) {
            0L -> data
            1L -> data shl 10
            2L -> data shl 20
            else -> data shl 30
        }
    }

    private suspend fun queryVpnRunning(): Boolean = withContext(Dispatchers.IO) {
        try {
            StatusClient(this@MainActivity).currentProfile() != null
        } catch (_: Throwable) {
            false
        }
    }

    // ---------------- Protocol chips ----------------

    private suspend fun syncProtocolFromClash() {
        val detected = try {
            withClash {
                val names = queryProxyGroupNames(false)
                if (GROUP_PROXY !in names) {
                    null
                } else {
                    val proxyNow = queryProxyGroup(GROUP_PROXY, ProxySort.Default).now
                    val landingNow = if (GROUP_LANDING in names) {
                        queryProxyGroup(GROUP_LANDING, ProxySort.Default).now
                    } else {
                        GROUP_PROXY
                    }

                    val chained = landingNow.isNotBlank() &&
                        landingNow != GROUP_PROXY &&
                        landingNow != GROUP_LANDING

                    when {
                        chained && proxyNow.startsWith("AmneziaWG", ignoreCase = true) ->
                            MainDesign.Protocol.WarpInWarp
                        chained -> MainDesign.Protocol.VpnGate
                        proxyNow == GROUP_AUTO -> MainDesign.Protocol.Auto
                        proxyNow.startsWith("AmneziaWG", ignoreCase = true) ->
                            MainDesign.Protocol.AmneziaWG
                        proxyNow.startsWith("MASQUE", ignoreCase = true) ->
                            MainDesign.Protocol.Masque
                        else -> MainDesign.Protocol.Auto
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

        if (detected != null) {
            selectedProtocol = detected
            design?.setProtocolSelected(detected)
        }
    }

    private suspend fun handleSelectProtocol(protocol: MainDesign.Protocol) {
        if (configUpdateInProgress) return
        if (protocolJob?.isActive == true) return

        val job = this@MainActivity.launch {
            try {
                val applied = applyProtocolSelection(protocol)

                if (!applied) {
                    when (vpnState) {
                        MainDesign.ConnectionState.Disconnected,
                        MainDesign.ConnectionState.Connecting -> {
                            // Core not loaded yet (VPN off): remember the choice and apply it on ProfileLoaded.
                            selectedProtocol = protocol
                            design?.setProtocolSelected(protocol)
                        }
                        else -> design?.showToast(
                            DesignR.string.rofgha_protocol_unavailable,
                            ToastDuration.Long
                        )
                    }
                    return@launch
                }

                selectedProtocol = protocol
                design?.setProtocolSelected(protocol)

                if (vpnState == MainDesign.ConnectionState.Connected ||
                    vpnState == MainDesign.ConnectionState.Verifying
                ) {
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

    /**
     * Maps the five UI protocol chips onto the groups of the Rofgha WARP subscription:
     *  - ⚡ خودکار     : 🚀 节点选择 = ⚡ 自动选择 (url-test picks the fastest WARP node)
     *  - AmneziaWG    : 🚀 节点选择 = best (lowest-delay) AmneziaWG-* node, no landing
     *  - MASQUE       : 🚀 节点选择 = best (lowest-delay) MASQUE_* node, no landing
     *  - WARP-in-WARP : two-hop chain via mihomo dialer-proxy — AmneziaWG WARP carrier +
     *                   VPN Gate landing node in 🏠 落地选择 (the landing nodes already carry
     *                   dialer-proxy: 🚀 节点选择 in the subscription YAML). If the landing pool
     *                   is empty this falls back to the AmneziaWG carrier only.
     *  - VPN Gate     : two-hop chain — ⚡ 自动选择 WARP carrier + VPN Gate landing node.
     * Nothing is written to the subscription itself; only existing selectors are patched.
     */
    private suspend fun applyProtocolSelection(protocol: MainDesign.Protocol): Boolean = withClash {
        val names = queryProxyGroupNames(false)
        if (GROUP_PROXY !in names) return@withClash false

        val hasAuto = GROUP_AUTO in names
        val hasLanding = GROUP_LANDING in names

        suspend fun pickNode(prefixes: List<String>): String? {
            val groupNames = mutableListOf<String>()
            if (hasAuto) groupNames.add(GROUP_AUTO)
            groupNames.add(GROUP_PROXY)

            for (groupName in groupNames) {
                val group = queryProxyGroup(groupName, ProxySort.Delay)
                val candidates = group.proxies.filter { proxy ->
                    !proxy.isGroup && prefixes.any { prefix -> proxy.name.startsWith(prefix, ignoreCase = true) }
                }
                if (candidates.isEmpty()) continue
                val best = candidates.firstOrNull { it.delay > 0 } ?: candidates.first()
                return best.name
            }
            return null
        }

        suspend fun pickLanding(): String? {
            if (!hasLanding) return null
            val group = queryProxyGroup(GROUP_LANDING, ProxySort.Delay)
            val candidates = group.proxies.filter { proxy ->
                !proxy.isGroup && proxy.name != GROUP_PROXY
            }
            if (candidates.isEmpty()) return null
            val rotated = candidates.filter { it.name != lastFailedLanding }
            val pool = if (rotated.isNotEmpty()) rotated else candidates
            val best = pool.firstOrNull { it.delay > 0 } ?: pool.first()
            return best.name
        }

        fun resetLanding() {
            if (hasLanding) patchSelector(GROUP_LANDING, GROUP_PROXY)
        }

        when (protocol) {
            MainDesign.Protocol.Auto -> {
                if (!hasAuto) return@withClash false
                patchSelector(GROUP_PROXY, GROUP_AUTO)
                resetLanding()
                true
            }
            MainDesign.Protocol.AmneziaWG -> {
                val node = pickNode(listOf("AmneziaWG")) ?: return@withClash false
                patchSelector(GROUP_PROXY, node)
                resetLanding()
                true
            }
            MainDesign.Protocol.Masque -> {
                val node = pickNode(listOf("MASQUE")) ?: return@withClash false
                patchSelector(GROUP_PROXY, node)
                resetLanding()
                true
            }
            MainDesign.Protocol.VpnGate -> {
                val landing = pickLanding() ?: return@withClash false
                if (hasAuto) patchSelector(GROUP_PROXY, GROUP_AUTO)
                patchSelector(GROUP_LANDING, landing)
                true
            }
            MainDesign.Protocol.WarpInWarp -> {
                val carrier = pickNode(listOf("AmneziaWG"))
                    ?: pickNode(listOf("MASQUE"))
                    ?: return@withClash false
                val landing = pickLanding()
                patchSelector(GROUP_PROXY, carrier)
                if (landing != null) {
                    patchSelector(GROUP_LANDING, landing)
                    true
                } else {
                    resetLanding()
                    true
                }
            }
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
                            if (updated != null && updated.imported && !updated.active) {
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
    private var lastFailedLanding: String? = null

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

        private const val GROUP_PROXY = "🚀 节点选择"
        private const val GROUP_AUTO = "⚡ 自动选择"
        private const val GROUP_LANDING = "🏠 落地选择"

        private const val CONNECT_TIMEOUT_MS = 22_000L
        private const val VERIFY_TIMEOUT_MS = 32_000L
        private const val PING_INTERVAL_MS = 9_000L
    }
}
