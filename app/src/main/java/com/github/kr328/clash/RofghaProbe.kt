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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-traffic exit probes used by the Rofgha v2 home screen.
 *
 * Every request is made by the app itself. While the VpnService tunnel is up, Android routes
 * this traffic into the TUN device, mihomo forwards it through the active proxy group, and the
 * response tells us the real exit IP + country. If the tunnel is not working we either get no
 * response (timeout) or an Iranian exit (loc=IR), in which case the UI is NOT switched to
 * "متصل شد / روشن شدی !".
 *
 * All geo endpoints are raced in parallel with generous mobile-network timeouts (8s connect /
 * 8s read, one shared round budget) so a single blocked/slow host can never stall verification.
 */
object RofghaProbe {
    data class ExitInfo(val ip: String, val countryCode: String, val elapsedMs: Int)

    sealed class ProbeResult {
        /** Traffic left through a non-Iran exit: the tunnel works. */
        data class Exit(val info: ExitInfo) : ProbeResult()

        /** Traffic reached the internet with an Iranian exit: the tunnel is not carrying data. */
        data class BlockedIran(val info: ExitInfo) : ProbeResult()

        /** Nothing answered inside the round budget. */
        object NoResponse : ProbeResult()
    }

    private const val USER_AGENT = "RofghaVPN/2.0.1"
    private const val CONNECT_TIMEOUT_MS = 8000
    private const val READ_TIMEOUT_MS = 8000
    private const val MAX_BODY_BYTES = 32768

    /** Upper bound of one verification round (all endpoints race inside it). */
    const val ROUND_TIMEOUT_MS = 9000L

    private val probeExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "rofgha-probe").apply { isDaemon = true }
    }

    private class Endpoint(val url: String, val parse: (String) -> Pair<String, String>?)

    private val endpoints = listOf(
        Endpoint("https://1.1.1.1/cdn-cgi/trace") { parseCloudflareTrace(it) },
        Endpoint("https://www.cloudflare.com/cdn-cgi/trace") { parseCloudflareTrace(it) },
        Endpoint("https://api.country.is/") { parseCountryIs(it) },
        Endpoint("https://ipwho.is/") { parseIpwhoIs(it) },
        Endpoint("https://ipapi.co/json/") { parseIpapiCo(it) },
        Endpoint("https://ipinfo.io/json") { parseIpinfoIo(it) },
    )

    private val connectivityUrls = listOf(
        "https://connectivitycheck.gstatic.com/generate_204",
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
    )

    /**
     * Races every geo endpoint in parallel and returns as soon as one of them answers with
     * an exit IP + country code. An IR answer is reported as [ProbeResult.BlockedIran];
     * if nothing answers inside [timeoutMs] the round is [ProbeResult.NoResponse].
     */
    fun probeExitInfo(timeoutMs: Long = ROUND_TIMEOUT_MS): ProbeResult {
        val latch = CountDownLatch(1)
        val winner = AtomicReference<ProbeResult?>(null)
        val blocked = AtomicReference<ExitInfo?>(null)
        val pending = AtomicInteger(endpoints.size)

        val startedAt = SystemClock.elapsedRealtime()

        for (endpoint in endpoints) {
            try {
                probeExecutor.execute {
                    try {
                        val info = fetchExitInfo(endpoint, startedAt)
                        if (info != null) {
                            if (info.countryCode.equals("IR", ignoreCase = true)) {
                                blocked.compareAndSet(null, info)
                            } else if (winner.compareAndSet(null, ProbeResult.Exit(info))) {
                                latch.countDown()
                            }
                        }
                    } catch (_: Throwable) {
                        // try next endpoint
                    } finally {
                        if (pending.decrementAndGet() == 0) {
                            latch.countDown()
                        }
                    }
                }
            } catch (_: Throwable) {
                if (pending.decrementAndGet() == 0) latch.countDown()
            }
        }

        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        winner.get()?.let { return it }
        blocked.get()?.let { return ProbeResult.BlockedIran(it) }
        return ProbeResult.NoResponse
    }

    /**
     * Lightweight "is anything passing through the tunnel at all?" check that races the
     * Android/Cloudflare generate_204 endpoints. Used to warm a freshly switched proxy
     * before another full geo round instead of giving up right away.
     */
    fun probeTunnelAlive(timeoutMs: Long = 4000L): Boolean {
        val latch = CountDownLatch(1)
        val alive = AtomicInteger(0)
        val pending = AtomicInteger(connectivityUrls.size)

        for (url in connectivityUrls) {
            try {
                probeExecutor.execute {
                    try {
                        val response = httpGet(url, 3500, 3500)
                        if (response != null) {
                            alive.set(1)
                            latch.countDown()
                        }
                    } catch (_: Throwable) {
                    } finally {
                        if (pending.decrementAndGet() == 0) latch.countDown()
                    }
                }
            } catch (_: Throwable) {
                if (pending.decrementAndGet() == 0) latch.countDown()
            }
        }

        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return alive.get() == 1
    }

    /**
     * Measures a real TCP connect round-trip through the tunnel to Cloudflare (1.1.1.1:443),
     * falling back to Google DNS (8.8.8.8:443) and Quad9 (9.9.9.9:443). Returns ms or null.
     */
    fun measurePingMs(): Int? {
        val targets = arrayOf("1.1.1.1" to 443, "8.8.8.8" to 443, "9.9.9.9" to 443)
        for ((host, port) in targets) {
            try {
                val start = SystemClock.elapsedRealtime()
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 4000)
                }
                val elapsed = (SystemClock.elapsedRealtime() - start).toInt()
                if (elapsed >= 0) return elapsed.coerceAtLeast(1)
            } catch (_: Throwable) {
                // try next target
            }
        }
        return null
    }

    private fun fetchExitInfo(endpoint: Endpoint, startedAt: Long): ExitInfo? {
        val response = httpGet(endpoint.url, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS) ?: return null
        val (body, code) = response
        if (code !in 200..299) return null
        val parsed = try {
            endpoint.parse(body)
        } catch (_: Throwable) {
            null
        } ?: return null
        val ip = parsed.first.trim()
        val country = parsed.second.trim().uppercase(Locale.US)
        if (ip.isEmpty() || country.length != 2) return null
        val elapsed = (SystemClock.elapsedRealtime() - startedAt).toInt().coerceAtLeast(1)
        return ExitInfo(ip, country, elapsed)
    }

    private fun httpGet(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<String, Int>? {
        var connection: HttpURLConnection? = null
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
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

            body to code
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

    private fun parseCloudflareTrace(text: String): Pair<String, String>? {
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
        return exitIp to country
    }

    private fun parseCountryIs(text: String): Pair<String, String>? {
        val json = JSONObject(text)
        val ip = json.optString("ip", "").trim()
        val country = json.optString("country", "").trim()
        if (ip.isEmpty() || country.length != 2) return null
        return ip to country
    }

    private fun parseIpwhoIs(text: String): Pair<String, String>? {
        val json = JSONObject(text)
        if (!json.optBoolean("success", false)) return null
        val ip = json.optString("ip", "").trim()
        val country = json.optString("country_code", "").trim()
        if (ip.isEmpty() || country.length != 2) return null
        return ip to country
    }

    private fun parseIpapiCo(text: String): Pair<String, String>? {
        val json = JSONObject(text)
        if (json.optBoolean("error", false)) return null
        val ip = json.optString("ip", "").trim()
        val country = json.optString("country_code", "").trim()
        if (ip.isEmpty() || country.length != 2) return null
        return ip to country
    }

    private fun parseIpinfoIo(text: String): Pair<String, String>? {
        val json = JSONObject(text)
        val ip = json.optString("ip", "").trim()
        val country = json.optString("country", "").trim()
        if (ip.isEmpty() || country.length != 2) return null
        return ip to country
    }
}
