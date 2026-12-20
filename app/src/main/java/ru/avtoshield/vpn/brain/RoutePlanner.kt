package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteDecision
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.ServerEntry

/**
 * Pure decision engine determining the exact route for every (package, domain, dstIp) flow.
 *
 * Decision ladder:
 * 1. LAN / Tailscale IPs -> always DIRECT
 * 2. Manual user rule (FORCE_DIRECT / FORCE_DPI / FORCE_VPN_AUTO / PIN_SERVER / BLOCK)
 * 3. WHITELIST mode -> NEVER uses DPI_BYPASS; RU-white stays DIRECT; everything else uses best WL/verified VPN
 * 4. NORMAL mode:
 *    - RU_DIRECT profile / Russian domain (when not blocked) -> DIRECT (falls back to VPN if benched)
 *    - DPI_PREFERRED profile / DPI domain -> DPI_BYPASS (falls back to VPN if benched)
 *    - GEO_SENSITIVE profile / Gemini domain -> best VPN server for this app
 *    - GENERAL -> DIRECT (if healthy) -> DPI_BYPASS (if tried & ok) -> best VPN server for this app
 */
class RoutePlanner(
    private val scoreMatrix: ScoreMatrix,
    private val dpiStrategies: DpiStrategyManager
) {

    fun decide(
        pkg: String,
        domain: String,
        dstIp: String,
        dstPort: Int,
        proto: String,
        networkMode: NetworkMode,
        networkId: String,
        rule: AppRule?,
        servers: List<ServerEntry>,
        nowMs: Long = System.currentTimeMillis()
    ): RouteDecision {
        // 1. Always bypass LAN & Tailscale.
        if (SeedRules.isLanOrTailscaleIp(dstIp)) {
            return RouteDecision(RouteKind.DIRECT)
        }

        val whitelist = networkMode == NetworkMode.WHITELIST
        val bestDpi = if (!whitelist && domain.isNotBlank()) {
            dpiStrategies.getStrategy(networkId, domain)?.strategy ?: "oob-midsld"
        } else {
            "oob-midsld"
        }

        // 2. Manual user overrides (safety: DPI_BYPASS automatically pauses during WHITELIST).
        if (rule != null) {
            when (rule.mode) {
                AppRuleMode.BLOCK -> return RouteDecision(RouteKind.BLOCK)
                AppRuleMode.FORCE_DIRECT -> return RouteDecision(RouteKind.DIRECT)
                AppRuleMode.FORCE_DPI -> {
                    return if (!whitelist) {
                        RouteDecision(RouteKind.DPI_BYPASS, dpiStrategy = bestDpi, dropQuic = proto == "udp" && dstPort == 443)
                    } else {
                        pickVpnOrDirect(pkg, servers, whitelist = true, nowMs = nowMs)
                    }
                }
                AppRuleMode.PIN_SERVER -> {
                    val pinned = rule.pinnedServerKey?.let { key -> servers.firstOrNull { it.key == key && it.supported } }
                    val isDpiApp = SeedRules.classifyPackage(pkg) == SeedRules.AppProfile.DPI_PREFERRED || SeedRules.isDpiDomain(domain)
                    if (pinned != null) {
                        return RouteDecision(RouteKind.VPN, serverKey = pinned.key, dropQuic = isDpiApp)
                    }
                    return pickVpnOrDirect(pkg, servers, whitelist, dropQuic = isDpiApp, nowMs = nowMs)
                }
                AppRuleMode.FORCE_VPN_AUTO -> {
                    val isDpiApp = SeedRules.classifyPackage(pkg) == SeedRules.AppProfile.DPI_PREFERRED || SeedRules.isDpiDomain(domain)
                    return pickVpnOrDirect(pkg, servers, whitelist, dropQuic = isDpiApp, nowMs = nowMs)
                }
                AppRuleMode.AUTO -> Unit
            }
        }

        val profile = SeedRules.classifyPackage(pkg)
        val isRuDomain = SeedRules.isRussianDomain(domain)
        val isGeminiDomain = SeedRules.isGeminiDomain(domain)
        val isDpiDomain = SeedRules.isDpiDomain(domain)
        val isVideoOrDpi = profile == SeedRules.AppProfile.DPI_PREFERRED || isDpiDomain

        // 3. WHITELIST mode: DPI-bypass is OFF; RU stays DIRECT; everything else -> WL VPN server.
        if (whitelist) {
            if ((profile == SeedRules.AppProfile.RU_DIRECT || isRuDomain) && !isGeminiDomain &&
                !scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DIRECT, nowMs)
            ) {
                return RouteDecision(RouteKind.DIRECT)
            }
            return pickVpnOrDirect(
                pkg, servers, whitelist = true,
                preferGeminiTag = isGeminiDomain,
                dropQuic = isVideoOrDpi,
                nowMs = nowMs
            )
        }

        // 4. NORMAL mode autonomous ladder.
        if (isGeminiDomain || profile == SeedRules.AppProfile.GEO_SENSITIVE) {
            return pickVpnOrDirect(
                pkg, servers, whitelist = false,
                preferGeminiTag = isGeminiDomain || pkg.lowercase().contains("bard") || pkg.lowercase().contains("gemini"),
                nowMs = nowMs
            )
        }

        if ((profile == SeedRules.AppProfile.RU_DIRECT || isRuDomain) &&
            !scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DIRECT, nowMs)
        ) {
            return RouteDecision(RouteKind.DIRECT)
        }

        if (isVideoOrDpi) {
            if (!scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI, nowMs)) {
                return RouteDecision(
                    kind = RouteKind.DPI_BYPASS,
                    dpiStrategy = bestDpi,
                    dropQuic = true
                )
            }
            return pickVpnOrDirect(pkg, servers, whitelist = false, dropQuic = true, nowMs = nowMs)
        }

        // GENERAL apps: try DIRECT -> DPI_BYPASS -> best per-app VPN server.
        if (!scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DIRECT, nowMs)) {
            return RouteDecision(RouteKind.DIRECT)
        }
        if (!scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI, nowMs)) {
            return RouteDecision(
                kind = RouteKind.DPI_BYPASS,
                dpiStrategy = bestDpi,
                dropQuic = true
            )
        }
        return pickVpnOrDirect(pkg, servers, whitelist = false, nowMs = nowMs)
    }

    private fun pickVpnOrDirect(
        pkg: String,
        servers: List<ServerEntry>,
        whitelist: Boolean,
        preferGeminiTag: Boolean = false,
        dropQuic: Boolean = false,
        nowMs: Long
    ): RouteDecision {
        val chosen = scoreMatrix.bestServer(
            pkg, servers,
            whitelistMode = whitelist,
            preferGeminiTag = preferGeminiTag,
            nowMs = nowMs
        ) ?: scoreMatrix.bestServer(
            pkg, servers,
            whitelistMode = whitelist,
            ignoreCooldown = true,
            preferGeminiTag = preferGeminiTag,
            nowMs = nowMs
        )
        return if (chosen != null) {
            RouteDecision(RouteKind.VPN, serverKey = chosen.key, dropQuic = dropQuic)
        } else {
            RouteDecision(RouteKind.DIRECT)
        }
    }
}
