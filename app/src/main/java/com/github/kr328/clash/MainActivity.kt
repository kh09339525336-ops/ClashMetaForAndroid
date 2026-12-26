package com.github.kr328.clash

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {
    private val profileMutex = Mutex()
    private var autoProvisionStarted = false
    private var configUpdateInProgress = false

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        design.fetch()

        if (!autoProvisionStarted) {
            autoProvisionStarted = true
            launch { autoProvisionDefaultProfile() }
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart,
                        Event.ServiceRecreated,
                        Event.ClashStop, Event.ClashStart,
                        Event.ProfileLoaded, Event.ProfileChanged -> design.fetch()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (design.connectionState != MainDesign.ConnectionState.Connecting) {
                                if (clashRunning)
                                    stopClashService()
                                else
                                    design.startClash()
                            }
                        }
                        MainDesign.Request.UpdateConfig ->
                            launch { refreshDefaultProfile() }
                        MainDesign.Request.OpenSupport -> openSupport()
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenProfiles ->
                            startActivity(ProfilesActivity::class.intent)
                        MainDesign.Request.OpenProviders ->
                            startActivity(ProvidersActivity::class.intent)
                        MainDesign.Request.OpenLogs -> {
                            if (LogcatService.running) {
                                startActivity(LogcatActivity::class.intent)
                            } else {
                                startActivity(LogsActivity::class.intent)
                            }
                        }
                        MainDesign.Request.OpenSettings ->
                            startActivity(SettingsActivity::class.intent)
                        MainDesign.Request.OpenHelp ->
                            startActivity(HelpActivity::class.intent)
                        MainDesign.Request.OpenAbout ->
                            design.showAbout(queryAppVersionName())
                    }
                }
            }
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)
    }

    private fun isDefaultProfile(profile: Profile): Boolean {
        return profile.name == DEFAULT_PROFILE_NAME || profile.source == DEFAULT_SUBSCRIPTION_URL
    }

    private suspend fun autoProvisionDefaultProfile() {
        try {
            profileMutex.withLock {
                val profiles = withProfile { queryAll() }
                val existing = profiles.firstOrNull { isDefaultProfile(it) }
                val active = withProfile { queryActive() }

                when {
                    existing == null && profiles.isEmpty() -> {
                        design?.showToast(DesignR.string.rofgha_importing, ToastDuration.Long)
                        val ok = importDefaultProfileLocked()
                        design?.showToast(
                            if (ok) DesignR.string.rofgha_import_done else DesignR.string.rofgha_import_failed,
                            ToastDuration.Long
                        )
                    }
                    existing != null && !existing.imported -> {
                        val ok = importDefaultProfileLocked(existing.uuid)
                        design?.showToast(
                            if (ok) DesignR.string.rofgha_import_done else DesignR.string.rofgha_import_failed,
                            ToastDuration.Long
                        )
                    }
                    existing != null && existing.imported && active == null -> {
                        withProfile { setActive(existing) }
                    }
                }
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
            currentDesign?.setUpdating(true)
            currentDesign?.showToast(DesignR.string.rofgha_updating, ToastDuration.Short)

            val success = profileMutex.withLock {
                val profiles = withProfile { queryAll() }
                val existing = profiles.firstOrNull { isDefaultProfile(it) }

                when {
                    existing == null -> importDefaultProfileLocked()
                    !existing.imported -> importDefaultProfileLocked(existing.uuid)
                    else -> reimportProfileLocked(existing)
                }
            }

            currentDesign?.showToast(
                if (success) DesignR.string.rofgha_update_done else DesignR.string.rofgha_update_failed,
                ToastDuration.Long
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Rofgha config refresh failed: ${t.message}", t)
            try {
                currentDesign?.showToast(DesignR.string.rofgha_update_failed, ToastDuration.Long)
            } catch (_: Throwable) {
            }
        } finally {
            configUpdateInProgress = false
            try {
                currentDesign?.setUpdating(false)
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun importDefaultProfileLocked(existingUuid: UUID? = null): Boolean {
        return try {
            val uuid = existingUuid ?: withProfile {
                create(Profile.Type.Url, DEFAULT_PROFILE_NAME, DEFAULT_SUBSCRIPTION_URL)
            }

            withProfile {
                commit(uuid)
            }

            withProfile {
                val profile = queryByUUID(uuid)
                if (profile != null && profile.imported && !profile.active) {
                    setActive(profile)
                }
            }

            true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Rofgha import failed: ${t.message}", t)
            false
        }
    }

    private suspend fun reimportProfileLocked(profile: Profile): Boolean {
        return try {
            val uuid = profile.uuid

            withProfile {
                patch(uuid, profile.name, profile.source, profile.interval, profile.ageSecretKey)
                commit(uuid)
            }

            withProfile {
                val updated = queryByUUID(uuid)
                if (updated != null && updated.imported && !updated.active) {
                    setActive(updated)
                }
            }

            true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Rofgha reimport failed: ${t.message}", t)
            false
        }
    }

    private suspend fun MainDesign.startClash() {
        try {
            val active = withProfile { queryActive() }

            if (active == null || !active.imported) {
                showToast(DesignR.string.rofgha_importing, ToastDuration.Long)
                this@MainActivity.launch { refreshDefaultProfile() }
                return
            }

            setConnectionState(MainDesign.ConnectionState.Connecting)

            val vpnRequest = startClashService()

            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode != RESULT_OK) {
                    setConnectionState(MainDesign.ConnectionState.Disconnected)
                    return
                }

                startClashService()
            }

            this@MainActivity.launch {
                delay(CONNECT_TIMEOUT_MS)
                if (!clashRunning && connectionState == MainDesign.ConnectionState.Connecting) {
                    setConnectionState(MainDesign.ConnectionState.Disconnected)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w("Start clash failed: ${t.message}", t)
            try {
                setConnectionState(MainDesign.ConnectionState.Disconnected)
                showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
            } catch (_: Throwable) {
            }
        }
    }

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
        const val TELEGRAM_SUPPORT_URL = "https://t.me/RofghaVPN"

        private const val CONNECT_TIMEOUT_MS = 20_000L
    }
}
