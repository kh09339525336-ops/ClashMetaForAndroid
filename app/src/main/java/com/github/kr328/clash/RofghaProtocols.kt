package com.github.kr328.clash

import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.service.remote.IClashManager

/**
 * Snapshot of the proxy topology of the currently loaded Clash profile.
 *
 * Nothing here relies on hard-coded group names alone: the groups are discovered from what the
 * core actually reports ([IClashManager.queryProxyGroupNames] + [IClashManager.queryProxyGroup]),
 * and the node families are recognised by proxy type as well as by name prefix
 * (AmneziaWG → type WireGuard / name AmneziaWG-*, MASQUE → type Masque / name MASQUE_*,
 * landing → the OpenVPN relay nodes that live in the landing selector).
 */
class RofghaTopology private constructor(
    val groupNames: List<String>,
    val groups: Map<String, GroupInfo>,
    val mainGroup: String?,
    val autoGroup: String?,
    val landingGroup: String?
) {
    data class NodeInfo(val name: String, val type: String, val isGroup: Boolean, val delay: Int)
    data class GroupInfo(val name: String, val type: String, val now: String, val nodes: List<NodeInfo>)

    val isUsable: Boolean
        get() = !mainGroup.isNullOrBlank() && groups.containsKey(mainGroup)

    val hasAutoGroup: Boolean
        get() = !autoGroup.isNullOrBlank() && groups.containsKey(autoGroup)

    val hasLandingGroup: Boolean
        get() = !landingGroup.isNullOrBlank() && groups.containsKey(landingGroup)

    fun nodesOf(group: String?): List<NodeInfo> = group?.let { groups[it]?.nodes } ?: emptyList()

    fun nowOf(group: String?): String = group?.let { groups[it]?.now }?.takeIf { it.isNotBlank() } ?: ""

    fun mainNow(): String = nowOf(mainGroup)

    fun landingNow(): String = if (hasLandingGroup) nowOf(landingGroup) else mainNow()

    /** Follows a group selection chain (main → auto group → node) to the concrete exit node. */
    fun resolveEffectiveNode(): String {
        var current = mainNow()
        var guard = 0
        while (guard < 4) {
            val group = groups[current] ?: break
            val next = group.now.takeIf { it.isNotBlank() } ?: break
            if (next == current) break
            current = next
            guard++
        }
        return current
    }

    fun isAmneziaNode(node: NodeInfo): Boolean {
        return !node.isGroup && (
            node.type.equals("WireGuard", ignoreCase = true) ||
                node.name.startsWith("AmneziaWG", ignoreCase = true) ||
                node.name.contains("amnezia", ignoreCase = true)
            )
    }

    fun isMasqueNode(node: NodeInfo): Boolean {
        return !node.isGroup && (
            node.type.equals("Masque", ignoreCase = true) ||
                node.name.startsWith("MASQUE", ignoreCase = true) ||
                node.name.contains("masque", ignoreCase = true)
            )
    }

    fun isSpecialNode(node: NodeInfo): Boolean {
        return SPECIAL_NAMES.any { it.equals(node.name.trim(), ignoreCase = true) }
    }

    fun isLandingNode(node: NodeInfo): Boolean {
        return !node.isGroup && !isSpecialNode(node) && !isAmneziaNode(node) && !isMasqueNode(node)
    }

    /**
     * True when the loaded profile is NOT the Rofgha WARP subscription: it has no AmneziaWG /
     * MASQUE carrier nodes, e.g. the public free-config mix profile (VLESS / Trojan / SS /
     * Hysteria2 / VMess).
     */
    fun looksLikeFreeMixProfile(): Boolean {
        if (groups.isEmpty()) return false
        return amneziaNodes().isEmpty() && masqueNodes().isEmpty()
    }

    private fun autoNow(): String? = nowOf(autoGroup).takeIf { it.isNotBlank() }

    /** All dialable carrier nodes (AmneziaWG + MASQUE) in discovery order. */
    private fun carrierPool(): List<NodeInfo> {
        val out = LinkedHashMap<String, NodeInfo>()
        for (node in nodesOf(autoGroup)) {
            if (!node.isGroup && !isSpecialNode(node) && !out.containsKey(node.name)) out[node.name] = node
        }
        for (node in nodesOf(mainGroup)) {
            if (!node.isGroup && !isSpecialNode(node) && !out.containsKey(node.name)) out[node.name] = node
        }
        return out.values.toList()
    }

    fun amneziaNodes(): List<NodeInfo> = carrierPool().filter { isAmneziaNode(it) }

    fun masqueNodes(): List<NodeInfo> = carrierPool().filter { isMasqueNode(it) }

    fun landingNodes(): List<NodeInfo> = nodesOf(landingGroup).filter { isLandingNode(it) }

    private fun pickFrom(list: List<NodeInfo>, exclude: Set<String>): String? {
        if (list.isEmpty()) return null
        val fresh = list.filter { it.name !in exclude }
        val pool = if (fresh.isNotEmpty()) fresh else list
        val now = autoNow()
        if (now != null) {
            pool.firstOrNull { it.name == now }?.let { return it.name }
        }
        val measured = pool.filter { it.delay > 0 }.sortedBy { it.delay }
        return (measured.firstOrNull() ?: pool.first()).name
    }

    fun pickAmnezia(exclude: Set<String> = emptySet()): String? = pickFrom(amneziaNodes(), exclude)

    fun pickMasque(exclude: Set<String> = emptySet()): String? = pickFrom(masqueNodes(), exclude)

    fun pickLanding(exclude: Set<String> = emptySet()): String? {
        val list = landingNodes()
        if (list.isEmpty()) return null
        val fresh = list.filter { it.name !in exclude }
        val pool = if (fresh.isNotEmpty()) fresh else list
        val measured = pool.filter { it.delay > 0 }.sortedBy { it.delay }
        return (measured.firstOrNull() ?: pool.first()).name
    }

    companion object {
        const val PREFERRED_MAIN = "🚀 节点选择"
        const val PREFERRED_AUTO = "⚡ 自动选择"
        const val PREFERRED_LANDING = "🏠 落地选择"

        private val SPECIAL_NAMES = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE", "GLOBAL")

        /**
         * Queries the core for all proxy groups and builds the topology snapshot.
         * Returns null when the core has no profile loaded yet (empty group list).
         */
        suspend fun load(clash: IClashManager): RofghaTopology? {
            val names: List<String> = try {
                clash.queryProxyGroupNames(false)
            } catch (_: Throwable) {
                emptyList()
            }
            if (names.isEmpty()) return null

            val groups = LinkedHashMap<String, GroupInfo>()
            for (name in names) {
                val group = try {
                    clash.queryProxyGroup(name, ProxySort.Default)
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (group.type.equals("Unknown", ignoreCase = true)) continue
                groups[name] = GroupInfo(
                    name = name,
                    type = group.type,
                    now = group.now,
                    nodes = group.proxies.map { NodeInfo(it.name, it.type, it.isGroup, it.delay) }
                )
            }
            if (groups.isEmpty()) return null

            fun isAutoType(g: GroupInfo): Boolean {
                return g.type.equals("URLTest", ignoreCase = true) ||
                    g.type.equals("Fallback", ignoreCase = true) ||
                    g.type.equals("LoadBalance", ignoreCase = true) ||
                    g.type.equals("url-test", ignoreCase = true)
            }

            fun isSelectType(g: GroupInfo): Boolean {
                return g.type.equals("Selector", ignoreCase = true) || g.type.equals("select", ignoreCase = true)
            }

            val auto = groups.values.firstOrNull { isAutoType(it) }?.name
                ?: groups.keys.firstOrNull { it == PREFERRED_AUTO || it.contains("自动选择") || it.contains("auto", ignoreCase = true) }

            val selects = groups.values.filter { isSelectType(it) && it.name != auto }
            val preferredSelect = selects.firstOrNull { g ->
                val n = g.name
                n.contains("节点选择") || n.contains("选择代理") || n.contains("代理选择") ||
                    n.contains("Proxy", ignoreCase = true) || n.contains("PROXY")
            }
            val main = (if (groups.containsKey(PREFERRED_MAIN)) PREFERRED_MAIN else null)
                ?: preferredSelect?.name
                ?: selects.maxByOrNull { it.nodes.size }?.name
                ?: groups.keys.firstOrNull { it != auto }

            val landing = (if (groups.containsKey(PREFERRED_LANDING)) PREFERRED_LANDING else null)
                ?: groups.values.firstOrNull { g ->
                    g.name != main && g.nodes.any { it.isGroup && it.name == main }
                }?.name
                ?: groups.keys.firstOrNull {
                    it != main && it != auto && (it.contains("落地") || it.contains("landing", ignoreCase = true))
                }

            return RofghaTopology(names, groups, main, auto, landing)
        }
    }
}
