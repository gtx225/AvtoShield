package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.ServerEntry

/** Limits for a single discovery pass. The full comparison is optional on unmetered networks. */
internal data class ProbePolicy(val tcp: Int, val tunnels: Int, val compareAll: Boolean) {
    companion object {
        fun forDevice(metered: Boolean, lowMemory: Boolean, cores: Int) = when {
            lowMemory || cores <= 4 -> ProbePolicy(8, 2, false)
            metered -> ProbePolicy(12, 3, false)
            else -> ProbePolicy(24, 4, true)
        }
    }
}

/** Loading an outbound is required even if it recently passed the network check. */
internal fun firstLoadable(
    preferred: String, candidates: List<ServerEntry>, health: ServerHealth, load: (String) -> Boolean
): ServerEntry? {
    val choices = (sequenceOf(candidates.firstOrNull { it.key == preferred }).filterNotNull() +
        health.live(candidates).asSequence() + candidates.asSequence().filterNot { health.isDead(it.key) })
        .filter { it.supported }.distinctBy { it.key }.take(4)
    for (server in choices) {
        if (load(server.key)) return server
        health.fail(server.key)
    }
    return null
}
