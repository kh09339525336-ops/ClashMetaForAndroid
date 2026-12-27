package com.github.kr328.clash

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.util.clashDir
import org.json.JSONArray
import org.json.JSONObject

/**
 * Rofgha VPN v2.1.0 — keeps mihomo from stalling on unreachable upstream DNS servers that ship
 * with public subscriptions (223.5.5.5 / dns.alidns.com / doh.pub from Chinese template
 * profiles, which are routinely unreachable outside China).
 *
 * The Clash core applies `override.json` (Persist override) on top of EVERY loaded profile
 * (see core/src/main/golang/native/config/process.go → patchOverride → mihomo RawConfig). The
 * existing YAML stays untouched (so mihomo parses it exactly as before); the override simply
 * swaps the DNS upstream lists for reachable global resolvers and appends Android's own system
 * DNS (`system://` via `clash-for-android.append-system-dns`) as an always-reachable fallback.
 *
 * Any DNS value the user already customised in the override is preserved. The write happens
 * once (marked with [MARKER]); deleting app data resets it.
 */
object RofghaDns {
    private const val MARKER = "rofgha_dns_v1"

    private val SAFE_NAMESERVERS = listOf(
        "1.1.1.1",
        "https://cloudflare-dns.com/dns-query",
        "8.8.8.8",
        "https://dns.google/dns-query",
        "9.9.9.9"
    )
    private val SAFE_BOOTSTRAP = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")
    private val SAFE_PROXY_SERVER_DNS = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "223.5.5.5")

    fun ensureReachableDns(context: Context) {
        try {
            val dir = context.clashDir
            dir.mkdirs()

            val file = dir.resolve("override.json")
            val root = if (file.exists()) {
                try {
                    JSONObject(file.readText())
                } catch (_: Throwable) {
                    JSONObject()
                }
            } else {
                JSONObject()
            }

            if (root.optBoolean(MARKER, false)) return

            val dns = root.optJSONObject("dns") ?: JSONObject()
            if (dns.optJSONArray("nameserver") == null) {
                dns.put("nameserver", JSONArray(SAFE_NAMESERVERS))
            }
            if (dns.optJSONArray("default-nameserver") == null) {
                dns.put("default-nameserver", JSONArray(SAFE_BOOTSTRAP))
            }
            if (dns.optJSONArray("proxy-server-nameserver") == null) {
                dns.put("proxy-server-nameserver", JSONArray(SAFE_PROXY_SERVER_DNS))
            }
            root.put("dns", dns)

            val cfa = root.optJSONObject("clash-for-android") ?: JSONObject()
            if (!cfa.has("append-system-dns")) {
                cfa.put("append-system-dns", true)
            }
            root.put("clash-for-android", cfa)

            root.put(MARKER, true)

            file.writeText(root.toString())
            Log.i("Rofgha DNS override written: ${file.absolutePath}")
        } catch (t: Throwable) {
            Log.w("Rofgha DNS override failed: ${t.message}", t)
        }
    }
}
