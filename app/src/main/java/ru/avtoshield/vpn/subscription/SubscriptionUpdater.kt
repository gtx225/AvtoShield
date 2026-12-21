package ru.avtoshield.vpn.subscription

import ru.avtoshield.vpn.engine.ProxyEngineBackend
import ru.avtoshield.vpn.model.ProbeRequest
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.SubscriptionConfig

class SubscriptionUpdater(
    private val backend: ProxyEngineBackend,
    private val deviceIdProvider: () -> String,
    private val log: (String, String) -> Unit
) {
    fun fetch(sub: SubscriptionConfig, defaultVpnKey: String): SubscriptionFetcher.FetchResult {
        val id = sub.id
        log("INFO", "Обновление подписки")

        // 1. Try direct fetch first
        var result = SubscriptionFetcher.fetchDirect(sub, deviceIdProvider())
        // 2. Fallback through an active VPN server if direct fails
        if (!result.ok && defaultVpnKey.isNotBlank() && backend.isAvailable) {
            log("WARN", "Не удалось обновить напрямую. Пробую через VPN.")
            val hdrs = buildMap {
                put("User-Agent", "Happ/2.0")
                put("Accept", "*/*")
                if (sub.sendHwid) {
                    put("x-hwid", SubscriptionFetcher.computeHwid(deviceIdProvider(), sub.id))
                    put("x-device-os", "Android")
                }
            }
            val pr = backend.probeUrl(
                ProbeRequest(
                    mode = RouteKind.VPN,
                    serverKey = defaultVpnKey,
                    url = sub.url,
                    timeoutMs = 15000,
                    readBody = true,
                    maxBytes = 8 * 1024 * 1024,
                    headers = hdrs
                )
            )
            if (pr.ok && pr.bodySnippet.isNotBlank()) {
                val parsed = SubscriptionParser.parse(pr.bodySnippet, id)
                if (parsed.servers.isNotEmpty()) {
                    result = SubscriptionFetcher.FetchResult(ok = true, servers = parsed.servers)
                }
            }
        }

        return result
    }
}
