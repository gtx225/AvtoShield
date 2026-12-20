package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.DpiStrategyRecord

/**
 * Stores learned per-(networkId, domain) DPI-bypass strategies (separate for YouTube, Discord, etc.)
 * and automatically suppresses DPI bypass during WHITELIST mode.
 */
class DpiStrategyManager(initial: Map<String, DpiStrategyRecord> = emptyMap()) {

    private val records = initial.toMutableMap()

    private fun key(networkId: String, domain: String): String {
        return "${networkId.lowercase().trim()}|${domain.lowercase().trim().trimEnd('.')}"
    }

    @Synchronized
    fun save(networkId: String, domain: String, strategy: String, latencyMs: Long, ok: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val k = key(networkId, domain)
        records[k] = DpiStrategyRecord(
            networkId = networkId,
            domain = domain.lowercase().trimEnd('.'),
            strategy = strategy,
            latencyMs = latencyMs,
            lastTestedMs = nowMs,
            ok = ok
        )
    }

    @Synchronized
    fun getStrategy(networkId: String, domain: String): DpiStrategyRecord? {
        val d = domain.lowercase().trim().trimEnd('.')
        records[key(networkId, d)]?.takeIf { it.ok }?.let { return it }
        // Wildcard parent lookup (e.g., rr1---sn-xxx.googlevideo.com -> googlevideo.com)
        val parts = d.split('.')
        for (i in 1 until parts.size - 1) {
            val parent = parts.subList(i, parts.size).joinToString(".")
            records[key(networkId, parent)]?.takeIf { it.ok }?.let { return it }
        }
        return null
    }

    @Synchronized
    fun allRecords(): List<DpiStrategyRecord> = records.values.sortedByDescending { it.lastTestedMs }

    @Synchronized
    fun snapshot(): Map<String, DpiStrategyRecord> = records.toMap()
}
