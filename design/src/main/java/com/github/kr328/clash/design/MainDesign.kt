package com.github.kr328.clash.design

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.res.ResourcesCompat
import com.github.kr328.clash.common.compat.isLightNavigationBarCompat
import com.github.kr328.clash.common.compat.isLightStatusBarsCompat
import com.github.kr328.clash.design.databinding.DesignAboutBinding
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.design.util.setOnInsertsChangedListener
import com.github.kr328.clash.design.view.RofghaPowerButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    enum class ConnectionState {
        Disconnected,
        Connecting,
        Connected,
    }

    enum class Request {
        ToggleStatus,
        OpenProxy,
        OpenProfiles,
        OpenProviders,
        OpenLogs,
        OpenSettings,
        OpenHelp,
        OpenAbout,
        UpdateConfig,
        OpenSupport,
    }

    private val contentView: View =
        context.layoutInflater.inflate(R.layout.design_main, context.root, false)

    private val welcomeText: TextView = contentView.findViewById(R.id.welcome_text)
    private val connectButton: RofghaPowerButton = contentView.findViewById(R.id.connect_button)
    private val statusDot: View = contentView.findViewById(R.id.status_dot)
    private val statusText: TextView = contentView.findViewById(R.id.status_text)
    private val bottomDock: View = contentView.findViewById(R.id.bottom_dock)
    private val updateButton: View = contentView.findViewById(R.id.button_update)
    private val settingsButton: View = contentView.findViewById(R.id.button_settings)
    private val supportButton: View = contentView.findViewById(R.id.button_support)

    @Volatile
    private var state: ConnectionState = ConnectionState.Disconnected

    private var updating: Boolean = false

    val connectionState: ConnectionState
        get() = state

    override val root: View
        get() = contentView

    init {
        applyWelcomeFont()
        applySystemBars()

        connectButton.setOnClickListener {
            request(Request.ToggleStatus)
        }

        updateButton.setOnClickListener {
            if (!updating) {
                request(Request.UpdateConfig)
            }
        }

        settingsButton.setOnClickListener {
            request(Request.OpenSettings)
        }

        settingsButton.setOnLongClickListener {
            showToolsDialog()
            true
        }

        supportButton.setOnClickListener {
            request(Request.OpenSupport)
        }

        try {
            contentView.setOnInsertsChangedListener(adaptLandscape = false) { insets ->
                val lp = bottomDock.layoutParams as? ViewGroup.MarginLayoutParams
                if (lp != null) {
                    val margin = insets.bottom + dp(18)
                    if (lp.bottomMargin != margin) {
                        lp.bottomMargin = margin
                        bottomDock.layoutParams = lp
                    }
                }
            }
        } catch (_: Throwable) {
        }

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
            val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES

            if (Build.VERSION.SDK_INT >= 23) {
                window.statusBarColor = Color.TRANSPARENT
                window.isLightStatusBarsCompat = !night
            }

            if (Build.VERSION.SDK_INT >= 26) {
                window.navigationBarColor = Color.TRANSPARENT
                window.isLightNavigationBarCompat = !night
            }
        } catch (_: Throwable) {
        }
    }

    private fun dp(value: Int): Int {
        return (value * context.resources.displayMetrics.density + 0.5f).toInt()
    }

    private fun applyState() {
        val statusRes: Int
        val dotRes: Int
        when (state) {
            ConnectionState.Disconnected -> {
                statusRes = R.string.rofgha_status_disconnected
                dotRes = R.drawable.rofgha_dot_off
            }
            ConnectionState.Connecting -> {
                statusRes = R.string.rofgha_status_connecting
                dotRes = R.drawable.rofgha_dot_connecting
            }
            ConnectionState.Connected -> {
                statusRes = R.string.rofgha_status_connected
                dotRes = R.drawable.rofgha_dot_on
            }
        }

        statusText.setText(statusRes)
        statusDot.setBackgroundResource(dotRes)
        connectButton.connected = state == ConnectionState.Connected
        connectButton.connecting = state == ConnectionState.Connecting
        connectButton.contentDescription = context.getString(statusRes)
    }

    suspend fun setConnectionState(value: ConnectionState) {
        withContext(Dispatchers.Main) {
            state = value
            applyState()
        }
    }

    suspend fun setClashRunning(running: Boolean) {
        withContext(Dispatchers.Main) {
            if (running) {
                state = ConnectionState.Connected
            } else if (state == ConnectionState.Connected) {
                state = ConnectionState.Disconnected
            }
            applyState()
        }
    }

    suspend fun setUpdating(value: Boolean) {
        withContext(Dispatchers.Main) {
            updating = value
            updateButton.isEnabled = !value
            updateButton.alpha = if (value) 0.55f else 1f
        }
    }

    suspend fun showAbout(versionName: String) {
        withContext(Dispatchers.Main) {
            val binding = DesignAboutBinding.inflate(context.layoutInflater).apply {
                this.versionName = versionName
            }

            AlertDialog.Builder(context)
                .setView(binding.root)
                .show()
        }
    }

    private fun showToolsDialog() {
        try {
            val items = arrayOf(
                context.getString(R.string.rofgha_tools_profiles),
                context.getString(R.string.rofgha_tools_proxy),
                context.getString(R.string.rofgha_tools_logs),
            )

            AlertDialog.Builder(context)
                .setTitle(R.string.rofgha_tools_title)
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> request(Request.OpenProfiles)
                        1 -> request(Request.OpenProxy)
                        2 -> request(Request.OpenLogs)
                    }
                }
                .show()
        } catch (_: Throwable) {
        }
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}
