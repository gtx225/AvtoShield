package ru.avtoshield.vpn.subscription

import ru.avtoshield.vpn.model.ServerEntry
import java.net.URI

internal fun isSubscriptionUrl(input: String): Boolean {
    val uri = try { URI(input.trim()) } catch (_: java.net.URISyntaxException) { return false }
    return (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
        !uri.host.isNullOrBlank() && (uri.port == -1 || uri.port in 1..65535)
}

// Keep each source's labels and tags on disk, but expose a single route per server.
internal class SubscriptionCatalog(initial: List<ServerEntry>) {
    var entries = initial
        private set
    val routes get() = entries.distinctBy { it.key }

    fun replace(id: String, servers: List<ServerEntry>) {
        entries = entries.filterNot { it.subscriptionId == id } + servers
    }
}
