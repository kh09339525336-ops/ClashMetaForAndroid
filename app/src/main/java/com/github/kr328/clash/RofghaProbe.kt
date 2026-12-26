package com.github.kr328.clash

import android.os.SystemClock
import com.github.kr328.clash.common.log.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.Locale

/**
 * Real-traffic exit probes used by the Rofgha v2 home screen.
 *
 * Every request is made by the app itself. While the VpnService tunnel is up, Android routes
 * this traffic into the TUN device, mihomo forwards it through the active proxy group, and the
 * response tells us the real exit IP + country. If the tunnel is not working we either get no
 * response (timeout) or an Iranian exit (loc=IR), in which case the UI is NOT switched to
 * "متصل شد / روشن شدی !".
 */
object RofghaProbe {
    data class ExitInfo(val ip: String, val countryCode: String, val elapsedMs: Int)

    private const val USER_AGENT = "RofghaVPN/2.0"
    private const val CONNECT_TIMEOUT_MS = 4000
    private const val READ_TIMEOUT_MS = 4000
    private const val MAX_BODY_BYTES = 32768

    fun probeExitInfo(): ExitInfo? {
        cloudflareTrace()?.let { return it }
        countryIs()?.let { return it }
        ipwhoIs()?.let { return it }
        return null
    }

    /**
     * Measures a real TCP connect round-trip through the tunnel to Cloudflare (1.1.1.1:443),
     * falling back to Google DNS (8.8.8.8:443). Returns milliseconds or null on failure.
     */
    fun measurePingMs(): Int? {
        val targets = arrayOf("1.1.1.1" to 443, "8.8.8.8" to 443)
        for ((host, port) in targets) {
            try {
                val start = SystemClock.elapsedRealtime()
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 3500)
                }
                val elapsed = (SystemClock.elapsedRealtime() - start).toInt()
                if (elapsed >= 0) return elapsed.coerceAtLeast(1)
            } catch (_: Throwable) {
                // try next target
            }
        }
        return null
    }

    private fun httpGet(url: String): Pair<Int, String>? {
        var connection: HttpURLConnection? = null
        return try {
            val start = SystemClock.elapsedRealtime()
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Connection", "close")
            }
            connection = conn

            val code = conn.responseCode
            if (code !in 200..299) {
                return null
            }

            val body = conn.inputStream.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                var total = 0
                while (true) {
                    val read = input.read(chunk)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_BODY_BYTES) break
                    buffer.write(chunk, 0, read)
                }
                buffer.toString("UTF-8")
            }

            val elapsed = (SystemClock.elapsedRealtime() - start).toInt().coerceAtLeast(1)
            elapsed to body
        } catch (t: Throwable) {
            Log.w("Rofgha probe failed ($url): ${t.message}")
            null
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun cloudflareTrace(): ExitInfo? {
        val (elapsed, text) = httpGet("https://1.1.1.1/cdn-cgi/trace") ?: return null

        var ip: String? = null
        var loc: String? = null
        for (line in text.lineSequence()) {
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim()
            val value = line.substring(idx + 1).trim()
            when (key) {
                "ip" -> ip = value
                "loc" -> loc = value
            }
        }

        val exitIp = ip?.takeIf { it.isNotBlank() } ?: return null
        val country = loc?.takeIf { it.length == 2 } ?: return null
        return ExitInfo(exitIp, country.uppercase(Locale.US), elapsed)
    }

    private fun countryIs(): ExitInfo? {
        val (elapsed, text) = httpGet("https://api.country.is/") ?: return null
        return try {
            val json = JSONObject(text)
            val ip = json.optString("ip", "").trim()
            val country = json.optString("country", "").trim().uppercase(Locale.US)
            if (ip.isEmpty() || country.length != 2) null else ExitInfo(ip, country, elapsed)
        } catch (_: Throwable) {
            null
        }
    }

    private fun ipwhoIs(): ExitInfo? {
        val (elapsed, text) = httpGet("https://ipwho.is/") ?: return null
        return try {
            val json = JSONObject(text)
            if (!json.optBoolean("success", false)) return null
            val ip = json.optString("ip", "").trim()
            val country = json.optString("country_code", "").trim().uppercase(Locale.US)
            if (ip.isEmpty() || country.length != 2) null else ExitInfo(ip, country, elapsed)
        } catch (_: Throwable) {
            null
        }
    }
}
