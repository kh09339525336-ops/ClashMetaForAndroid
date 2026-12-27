package com.github.kr328.clash.design

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.github.kr328.clash.common.compat.isLightNavigationBarCompat
import com.github.kr328.clash.common.compat.isLightStatusBarsCompat
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.design.util.setOnInsertsChangedListener
import com.github.kr328.clash.design.view.RofghaBackdropView
import com.github.kr328.clash.design.view.RofghaPowerButton
import com.github.kr328.clash.design.view.RofghaWaveView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    enum class ConnectionState {
        Disconnected,
        Connecting,
        Verifying,
        Connected,
    }

    enum class Protocol(val labelRes: Int) {
        Auto(R.string.rofgha_protocol_auto),
        AmneziaWG(R.string.rofgha_protocol_amnezia),
        Masque(R.string.rofgha_protocol_masque),
        WarpInWarp(R.string.rofgha_protocol_warp_in_warp),
        VpnGate(R.string.rofgha_protocol_vpngate),
        FreeMix(R.string.rofgha_protocol_free_mix),
    }

    enum class StepState {
        Pending,
        Current,
        Done,
        Failed,
    }

    sealed class Request {
        object ToggleStatus : Request()
        data class SelectProtocol(val protocol: Protocol) : Request()
        object UpdateConfig : Request()
        object OpenSupport : Request()
    }

    private val contentView: View =
        context.layoutInflater.inflate(R.layout.design_main, context.root, false)

    private val contentContainer: View = contentView.findViewById(R.id.content_container)
    private val bottomDock: View = contentView.findViewById(R.id.bottom_dock)
    private val backdrop: RofghaBackdropView = contentView.findViewById(R.id.backdrop)
    private val welcomeText: TextView = contentView.findViewById(R.id.welcome_text)
    private val connectButton: RofghaPowerButton = contentView.findViewById(R.id.connect_button)
    private val statusDot: View = contentView.findViewById(R.id.status_dot)
    private val statusText: TextView = contentView.findViewById(R.id.status_text)
    private val timerText: TextView = contentView.findViewById(R.id.timer_text)
    private val pingText: TextView = contentView.findViewById(R.id.ping_text)
    private val countryFlag: TextView = contentView.findViewById(R.id.country_flag)
    private val countryName: TextView = contentView.findViewById(R.id.country_name)
    private val countrySep: View = contentView.findViewById(R.id.country_sep)
    private val countryIp: TextView = contentView.findViewById(R.id.country_ip)
    private val speedDownloadValue: TextView = contentView.findViewById(R.id.speed_download_value)
    private val speedUploadValue: TextView = contentView.findViewById(R.id.speed_upload_value)
    private val speedLiveDot: View = contentView.findViewById(R.id.speed_live_dot)
    private val speedWave: RofghaWaveView = contentView.findViewById(R.id.speed_wave)
    private val updateButton: View = contentView.findViewById(R.id.button_update)
    private val supportButton: View = contentView.findViewById(R.id.button_support)

    private val chips: Map<Protocol, TextView> = mapOf(
        Protocol.Auto to contentView.findViewById(R.id.chip_auto),
        Protocol.AmneziaWG to contentView.findViewById(R.id.chip_amneziawg),
        Protocol.Masque to contentView.findViewById(R.id.chip_masque),
        Protocol.WarpInWarp to contentView.findViewById(R.id.chip_warp_in_warp),
        Protocol.VpnGate to contentView.findViewById(R.id.chip_vpngate),
        Protocol.FreeMix to contentView.findViewById(R.id.chip_free_mix),
    )

    /** Automatic day / night palette: true when Android is in dark mode. */
    private val isNight: Boolean
        get() = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    @Volatile
    private var state: ConnectionState = ConnectionState.Disconnected

    private var protocol: Protocol = Protocol.Auto

    private var exitCountryFlag: String = "🌐"
    private var exitCountryName: String? = null
    private var exitIp: String? = null
    private var pingMs: Int? = null
    private var sessionSeconds: Long = 0L
    private var updating: Boolean = false
    private var verifyingLabel: String? = null

    // Update modal widgets (created lazily)
    private var updateDialog: Dialog? = null
    private var updateTitle: TextView? = null
    private var updateStep1: TextView? = null
    private var updateStep2: TextView? = null
    private var updateStep3: TextView? = null
    private var updateProgressBar: ProgressBar? = null
    private var updateError: TextView? = null
    private var updateClose: TextView? = null

    private var baseTopPadding = 0
    private var baseDockBottomPadding = 0

    val connectionState: ConnectionState
        get() = state

    val selectedProtocol: Protocol
        get() = protocol

    override val root: View
        get() = contentView

    init {
        applyWelcomeFont()
        applySystemBars()

        baseTopPadding = contentContainer.paddingTop
        baseDockBottomPadding = bottomDock.paddingBottom

        connectButton.setOnClickListener {
            request(Request.ToggleStatus)
        }

        updateButton.setOnClickListener {
            if (!updating) {
                request(Request.UpdateConfig)
            }
        }

        supportButton.setOnClickListener {
            request(Request.OpenSupport)
        }

        chips.forEach { (proto, view) ->
            view.setOnClickListener {
                if (!updating) {
                    request(Request.SelectProtocol(proto))
                }
            }
        }

        try {
            contentView.setOnInsertsChangedListener(adaptLandscape = false) { insets ->
                val containerLp = contentContainer.layoutParams as? ViewGroup.MarginLayoutParams
                if (containerLp != null) {
                    contentContainer.setPadding(
                        contentContainer.paddingLeft,
                        baseTopPadding + insets.top,
                        contentContainer.paddingRight,
                        contentContainer.paddingBottom
                    )
                }
                bottomDock.setPadding(
                    bottomDock.paddingLeft,
                    bottomDock.paddingTop,
                    bottomDock.paddingRight,
                    baseDockBottomPadding + insets.bottom
                )
            }
        } catch (_: Throwable) {
        }

        contentView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}

            override fun onViewDetachedFromWindow(v: View) {
                try {
                    updateDialog?.dismiss()
                } catch (_: Throwable) {
                }
            }
        })

        applyState()
    }

    private fun applyWelcomeFont() {
        try {
            val font = ResourcesCompat.getFont(context, R.font.iran_nastaliq)
            if (font != null) {
                welcomeText.typeface = font
            }
        } catch (_: Throwable) {
            // Keep the system typeface instead of crashing if the font cannot be loaded.
        }
    }

    @Suppress("DEPRECATION")
    private fun applySystemBars() {
        try {
            val activity = context as? Activity ?: return
            val window = activity.window

            if (Build.VERSION.SDK_INT >= 21) {
                window.statusBarColor = Color.TRANSPARENT
                window.navigationBarColor = Color.TRANSPARENT
            }
            if (Build.VERSION.SDK_INT >= 23) {
                window.isLightStatusBarsCompat = false
            }
            if (Build.VERSION.SDK_INT >= 26) {
                window.isLightNavigationBarCompat = false
            }
        } catch (_: Throwable) {
        }
    }

    private fun dp(value: Int): Int {
        return (value * context.resources.displayMetrics.density + 0.5f).toInt()
    }

    private fun applyState() {
        val statusDotRes: Int
        val statusValue: CharSequence
        val welcomeRes: Int
        val orbMode: RofghaPowerButton.Mode

        when (state) {
            ConnectionState.Disconnected -> {
                statusValue = context.getString(R.string.rofgha_status_disconnected)
                statusDotRes = R.drawable.rofgha_dot_off
                welcomeRes = R.string.rofgha_welcome
                orbMode = RofghaPowerButton.Mode.OFF
            }
            ConnectionState.Connecting -> {
                statusValue = context.getString(
                    R.string.rofgha_status_connecting_protocol,
                    context.getString(protocol.labelRes)
                )
                statusDotRes = R.drawable.rofgha_dot_connecting
                welcomeRes = R.string.rofgha_welcome
                orbMode = RofghaPowerButton.Mode.CONNECTING
            }
            ConnectionState.Verifying -> {
                statusValue = verifyingLabel?.let {
                    context.getString(R.string.rofgha_status_testing, it)
                } ?: context.getString(R.string.rofgha_status_verifying)
                statusDotRes = R.drawable.rofgha_dot_connecting
                welcomeRes = R.string.rofgha_welcome
                orbMode = RofghaPowerButton.Mode.VERIFYING
            }
            ConnectionState.Connected -> {
                statusValue = context.getString(R.string.rofgha_status_connected)
                statusDotRes = R.drawable.rofgha_dot_on
                welcomeRes = R.string.rofgha_welcome_connected
                orbMode = RofghaPowerButton.Mode.CONNECTED
            }
        }

        statusText.text = statusValue
        statusDot.setBackgroundResource(statusDotRes)
        connectButton.mode = orbMode
        connectButton.contentDescription = statusValue

        val wasConnected = welcomeText.tag == true
        val isConnected = state == ConnectionState.Connected
        welcomeText.setText(welcomeRes)
        welcomeText.tag = isConnected

        try {
            if (isConnected) {
                welcomeText.setTextColor(getColorCompat(R.color.rofgha_welcome_connected))
                if (isNight) {
                    welcomeText.setShadowLayer(dp(9).toFloat(), 0f, 0f, 0x8C34F5D2.toInt())
                } else {
                    welcomeText.setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), 0x80FFFFFF.toInt())
                }
            } else {
                welcomeText.setTextColor(getColorCompat(R.color.rofgha_welcome))
                if (isNight) {
                    welcomeText.setShadowLayer(dp(8).toFloat(), 0f, dp(3).toFloat(), 0x59F0CF80)
                } else {
                    welcomeText.setShadowLayer(dp(5).toFloat(), 0f, dp(1).toFloat(), 0x80FFFFFF.toInt())
                }
            }
            if (isConnected != wasConnected) {
                welcomeText.animate().cancel()
                welcomeText.animate()
                    .scaleX(if (isConnected) 1.05f else 1f)
                    .scaleY(if (isConnected) 1.05f else 1f)
                    .setDuration(380L)
                    .start()
            }
        } catch (_: Throwable) {
        }

        backdrop.energy = when (state) {
            ConnectionState.Connected -> 1f
            ConnectionState.Verifying -> 0.35f
            ConnectionState.Connecting -> 0.5f
            ConnectionState.Disconnected -> 0f
        }

        speedWave.setConnected(isConnected)
        speedLiveDot.setBackgroundResource(if (isConnected) R.drawable.rofgha_dot_on else R.drawable.rofgha_dot_off)

        chips.forEach { (proto, view) ->
            view.isSelected = proto == protocol
        }

        updateStatusMeta()
        updateCountryBadge()

        if (!isConnected) {
            speedWave.setTraffic(0L, 0L)
            speedDownloadValue.text = context.getString(R.string.rofgha_speed_zero)
            speedUploadValue.text = context.getString(R.string.rofgha_speed_zero)
        }
    }

    private fun updateStatusMeta() {
        if (state == ConnectionState.Connected) {
            timerText.text = formatDuration(sessionSeconds)
            pingText.text = pingMs?.let { context.getString(R.string.rofgha_ping_format, it) }
                ?: context.getString(R.string.rofgha_ping_placeholder)
        } else if (state == ConnectionState.Connecting || state == ConnectionState.Verifying) {
            timerText.text = context.getString(R.string.rofgha_timer_placeholder)
            pingText.text = context.getString(R.string.rofgha_ping_placeholder)
        } else {
            timerText.text = context.getString(R.string.rofgha_timer_placeholder)
            pingText.text = context.getString(R.string.rofgha_ping_placeholder)
        }
    }

    private fun updateCountryBadge() {
        when (state) {
            ConnectionState.Connected -> {
                countryFlag.text = exitCountryFlag
                countryName.text = context.getString(
                    R.string.rofgha_country_label,
                    exitCountryName ?: "—"
                )
                countrySep.visibility = View.VISIBLE
                countryIp.visibility = View.VISIBLE
                countryIp.text = exitIp?.let { context.getString(R.string.rofgha_ip_format, it) }
                    ?: context.getString(R.string.rofgha_ip_dash)
            }
            ConnectionState.Verifying -> {
                countryFlag.text = context.getString(R.string.rofgha_flag_search)
                countryName.text = context.getString(R.string.rofgha_country_detecting)
                countrySep.visibility = View.GONE
                countryIp.visibility = View.GONE
            }
            else -> {
                countryFlag.text = context.getString(R.string.rofgha_flag_globe)
                countryName.text = context.getString(R.string.rofgha_country_dash)
                countrySep.visibility = View.VISIBLE
                countryIp.visibility = View.VISIBLE
                countryIp.text = context.getString(R.string.rofgha_ip_dash)
            }
        }
    }

    private fun getColorCompat(resId: Int): Int {
        return try {
            androidx.core.content.ContextCompat.getColor(context, resId)
        } catch (_: Throwable) {
            0xFFFFFFFF.toInt()
        }
    }

    private fun formatDuration(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        val mb = bytesPerSecond.coerceAtLeast(0L) / (1024f * 1024f)
        return String.format(Locale.US, "%.1f", mb)
    }

    private fun flagEmoji(countryCode: String?): String {
        if (countryCode == null || countryCode.length != 2) return "🌐"
        val upper = countryCode.uppercase(Locale.US)
        if (!upper.all { it in 'A'..'Z' }) return "🌐"
        return try {
            val first = Character.toChars(0x1F1E6 + (upper[0] - 'A'))
            val second = Character.toChars(0x1F1E6 + (upper[1] - 'A'))
            String(first) + String(second)
        } catch (_: Throwable) {
            "🌐"
        }
    }

    suspend fun setDisconnected() {
        withContext(Dispatchers.Main) {
            state = ConnectionState.Disconnected
            verifyingLabel = null
            sessionSeconds = 0L
            pingMs = null
            exitIp = null
            exitCountryName = null
            exitCountryFlag = "🌐"
            applyState()
        }
    }

    suspend fun setConnecting(proto: Protocol) {
        withContext(Dispatchers.Main) {
            protocol = proto
            state = ConnectionState.Connecting
            verifyingLabel = null
            sessionSeconds = 0L
            pingMs = null
            exitIp = null
            exitCountryName = null
            exitCountryFlag = "🌐"
            applyState()
        }
    }

    suspend fun setVerifying(label: String? = null) {
        withContext(Dispatchers.Main) {
            verifyingLabel = label
            state = ConnectionState.Verifying
            pingMs = null
            exitIp = null
            exitCountryName = null
            exitCountryFlag = "🌐"
            applyState()
        }
    }

    /**
     * Updates the status pill while the real-traffic probe tries a protocol
     * (e.g. «در حال تست AmneziaWG…»). Pass null for the generic verifying text.
     */
    suspend fun setVerifyingLabel(label: String?) {
        withContext(Dispatchers.Main) {
            verifyingLabel = label
            if (state == ConnectionState.Verifying) {
                val value = label?.let { context.getString(R.string.rofgha_status_testing, it) }
                    ?: context.getString(R.string.rofgha_status_verifying)
                statusText.text = value
                connectButton.contentDescription = value
            }
        }
    }

    suspend fun setConnected(countryCode: String?, countryName: String?, ip: String, ping: Int) {
        withContext(Dispatchers.Main) {
            state = ConnectionState.Connected
            verifyingLabel = null
            sessionSeconds = 0L
            exitCountryFlag = flagEmoji(countryCode)
            exitCountryName = countryName
            exitIp = ip
            pingMs = ping
            applyState()
        }
    }

    suspend fun setProtocolSelected(proto: Protocol) {
        withContext(Dispatchers.Main) {
            protocol = proto
            applyState()
        }
    }

    suspend fun updatePing(ms: Int?) {
        withContext(Dispatchers.Main) {
            pingMs = ms
            updateStatusMeta()
        }
    }

    suspend fun updateTimer(seconds: Long) {
        withContext(Dispatchers.Main) {
            sessionSeconds = seconds.coerceAtLeast(0L)
            if (state == ConnectionState.Connected) {
                timerText.text = formatDuration(sessionSeconds)
            }
        }
    }

    suspend fun updateTraffic(downloadBytesPerSecond: Long, uploadBytesPerSecond: Long) {
        withContext(Dispatchers.Main) {
            speedWave.setTraffic(downloadBytesPerSecond, uploadBytesPerSecond)
            speedDownloadValue.text = formatSpeed(downloadBytesPerSecond)
            speedUploadValue.text = formatSpeed(uploadBytesPerSecond)
        }
    }

    // ---------------- Update config modal ----------------

    private fun ensureUpdateDialog(): Dialog {
        updateDialog?.let { return it }

        val view = context.layoutInflater.inflate(R.layout.rofgha_update_dialog, null, false)
        updateTitle = view.findViewById(R.id.update_dialog_title)
        updateStep1 = view.findViewById(R.id.update_step1)
        updateStep2 = view.findViewById(R.id.update_step2)
        updateStep3 = view.findViewById(R.id.update_step3)
        updateProgressBar = view.findViewById(R.id.update_progress)
        updateError = view.findViewById(R.id.update_error)
        updateClose = view.findViewById(R.id.update_close)

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(view)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.let { window ->
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setDimAmount(0.78f)
        }
        updateClose?.setOnClickListener {
            try {
                dialog.dismiss()
            } catch (_: Throwable) {
            }
        }
        dialog.setOnShowListener {
            try {
                val dm = context.resources.displayMetrics
                dialog.window?.setLayout(
                    (dm.widthPixels * 0.88f).toInt(),
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            } catch (_: Throwable) {
            }
        }

        updateDialog = dialog
        return dialog
    }

    private fun stepView(index: Int): TextView? {
        return when (index) {
            1 -> updateStep1
            2 -> updateStep2
            3 -> updateStep3
            else -> null
        }
    }

    private fun stepRes(index: Int, suffix: String): Int {
        val base = when (index) {
            1 -> R.string.rofgha_update_step1_pending
            2 -> R.string.rofgha_update_step2_pending
            else -> R.string.rofgha_update_step3_pending
        }
        return base
    }

    private fun setStepAppearance(index: Int, stepState: StepState) {
        val view = stepView(index) ?: return
        val res = when (stepState) {
            StepState.Pending -> when (index) {
                1 -> R.string.rofgha_update_step1_pending
                2 -> R.string.rofgha_update_step2_pending
                else -> R.string.rofgha_update_step3_pending
            }
            StepState.Current -> when (index) {
                1 -> R.string.rofgha_update_step1_current
                2 -> R.string.rofgha_update_step2_current
                else -> R.string.rofgha_update_step3_current
            }
            StepState.Done -> when (index) {
                1 -> R.string.rofgha_update_step1_done
                2 -> R.string.rofgha_update_step2_done
                else -> R.string.rofgha_update_step3_done
            }
            StepState.Failed -> when (index) {
                1 -> R.string.rofgha_update_step1_current
                2 -> R.string.rofgha_update_step2_current
                else -> R.string.rofgha_update_step3_current
            }
        }

        var text = context.getString(res)
        if (stepState == StepState.Failed) {
            text = text.removePrefix("● ").trimEnd('…')
            text = context.getString(R.string.rofgha_update_failed_step, text)
            view.setTextColor(getColorCompat(R.color.rofgha_step_failed))
            view.setTypeface(null, android.graphics.Typeface.BOLD)
        } else {
            val colorRes = when (stepState) {
                StepState.Pending -> R.color.rofgha_step_pending
                StepState.Current -> R.color.rofgha_step_current
                StepState.Done -> R.color.rofgha_step_done
                StepState.Failed -> R.color.rofgha_step_failed
            }
            view.setTextColor(getColorCompat(colorRes))
            view.setTypeface(null, if (stepState == StepState.Current) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        view.text = text
    }

    suspend fun showUpdateModal() {
        withContext(Dispatchers.Main) {
            try {
                val dialog = ensureUpdateDialog()

                updateTitle?.text = context.getString(R.string.rofgha_update_title)
                updateTitle?.setTextColor(getColorCompat(R.color.rofgha_gold))
                setStepAppearance(1, StepState.Pending)
                setStepAppearance(2, StepState.Pending)
                setStepAppearance(3, StepState.Pending)
                updateProgressBar?.progress = 4
                updateError?.visibility = View.GONE
                updateClose?.visibility = View.GONE

                updating = true
                updateButton.isEnabled = false
                updateButton.alpha = 0.55f

                if (dialog.isShowing) {
                    // already visible
                } else {
                    dialog.show()
                }
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun setUpdateStep(index: Int, stepState: StepState, progress: Int? = null) {
        withContext(Dispatchers.Main) {
            if (!updating) return@withContext
            try {
                setStepAppearance(index, stepState)
                if (progress != null) {
                    updateProgressBar?.progress = progress.coerceIn(0, 100)
                }
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun setUpdateProgress(progress: Int) {
        withContext(Dispatchers.Main) {
            if (!updating) return@withContext
            try {
                updateProgressBar?.progress = progress.coerceIn(0, 100)
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun finishUpdate(success: Boolean, message: String? = null) {
        withContext(Dispatchers.Main) {
            try {
                updating = false
                updateButton.isEnabled = true
                updateButton.alpha = 1f

                if (success) {
                    updateTitle?.text = context.getString(R.string.rofgha_update_title_done)
                    updateTitle?.setTextColor(getColorCompat(R.color.rofgha_gold))
                    setStepAppearance(1, StepState.Done)
                    setStepAppearance(2, StepState.Done)
                    setStepAppearance(3, StepState.Done)
                    updateProgressBar?.progress = 100
                    updateError?.visibility = View.GONE
                } else {
                    updateTitle?.text = context.getString(R.string.rofgha_update_title_failed)
                    updateTitle?.setTextColor(getColorCompat(R.color.rofgha_step_failed))
                    updateError?.text = message ?: context.getString(R.string.rofgha_update_failed_detail)
                    updateError?.visibility = View.VISIBLE
                }
                updateClose?.visibility = View.VISIBLE
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun dismissUpdateModal() {
        withContext(Dispatchers.Main) {
            try {
                updateDialog?.takeIf { it.isShowing }?.dismiss()
            } catch (_: Throwable) {
            }
        }
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}
