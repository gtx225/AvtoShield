package ru.avtoshield.vpn.brain

import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.TelemetryEvent
import java.util.ArrayDeque

/**
 * Evaluates passive connection telemetry per (packageName, routeId).
 * Triggers score updates and failover signals on RST storms, timeouts, or blackholes (tx>0 && rx==0).
 */
class TelemetryEvaluator(
    private val scoreMatrix: ScoreMatrix,
    private val failureThreshold: Int = 3,
    private val windowMs: Long = 20_000L
) {
    companion object {
        /**
         * Returns true when a DPI_BYPASS telemetry event belongs to an old in-flight socket
         * after the app/mode has already moved off DPI (e.g. switched to VPN, WL mode, or benched DPI).
         */
        fun isStaleDpiEvent(
            ev: TelemetryEvent,
            mode: NetworkMode,
            ruleMode: AppRuleMode?,
            currentRoute: RouteKind?,
            dpiBenched: Boolean
        ): Boolean {
            if (ev.route != ScoreMatrix.ROUTE_DPI) return false
            if (mode == NetworkMode.WHITELIST) return true
            if (ruleMode == AppRuleMode.FORCE_DPI) return false
            if (ruleMode == AppRuleMode.FORCE_VPN_AUTO ||
                ruleMode == AppRuleMode.PIN_SERVER ||
                ruleMode == AppRuleMode.FORCE_DIRECT ||
                ruleMode == AppRuleMode.BLOCK
            ) {
                return true
            }
            return dpiBenched || currentRoute == RouteKind.VPN
        }
    }

    data class EvaluationAction(
        val shouldFailover: Boolean = false,
        val shouldAutoTuneDpi: Boolean = false,
        val reason: String = ""
    )

    private val recentFailures = mutableMapOf<String, ArrayDeque<Long>>()

    @Synchronized
    fun onEvent(ev: TelemetryEvent, nowMs: Long = if (ev.ts > 0) ev.ts else System.currentTimeMillis()): EvaluationAction {
        val pkg = ev.pkg.ifBlank { return EvaluationAction() }
        // Ignore untagged legacy/empty VPN events so no bogus "VPN" row pollutes ScoreMatrix.
        if (ev.route == "VPN" || ev.route == "VPN:") return EvaluationAction()
        val routeId = if (ev.route.startsWith("VPN:")) ev.route.removePrefix("VPN:") else ev.route
        val key = "$pkg|$routeId"

        return when (ev.outcome) {
            "ok", "tls_ok" -> {
                recentFailures.remove(key)
                if (ev.rxBytes > 0 || ev.outcome == "tls_ok") {
                    scoreMatrix.reward(pkg, routeId, amount = 0.08, latencyMs = ev.latencyMs, nowMs = nowMs)
                }
                EvaluationAction()
            }

            "blackhole", "timeout", "rst", "connect_fail", "tls_fail" -> {
                val q = recentFailures.getOrPut(key) { ArrayDeque() }
                q.addLast(nowMs)
                while (q.isNotEmpty() && nowMs - q.first() > windowMs) {
                    q.removeFirst()
                }
                val penalty = when (ev.outcome) {
                    "blackhole" -> 0.22
                    "timeout" -> 0.18
                    "tls_fail" -> 0.20
                    else -> 0.12
                }
                if (q.size >= failureThreshold) {
                    q.clear()
                    val prevFails = scoreMatrix.get(pkg, routeId).fail
                    val cooldown = when {
                        routeId == ScoreMatrix.ROUTE_DIRECT -> 3 * 60_000L
                        routeId == ScoreMatrix.ROUTE_DPI && prevFails >= 4 -> 6 * 60 * 60_000L
                        routeId == ScoreMatrix.ROUTE_DPI && prevFails >= 2 -> 2 * 60 * 60_000L
                        else -> 10 * 60_000L
                    }
                    scoreMatrix.penalize(
                        pkg = pkg,
                        routeId = routeId,
                        reason = "${ev.outcome} (${ev.domain.ifBlank { ev.dstIp }})",
                        amount = penalty,
                        cooldownMs = cooldown,
                        nowMs = nowMs
                    )
                    EvaluationAction(
                        shouldFailover = true,
                        shouldAutoTuneDpi = routeId == ScoreMatrix.ROUTE_DPI && ev.domain.isNotBlank(),
                        reason = "${ev.outcome} x$failureThreshold на ${ev.domain.ifBlank { ev.dstIp }}"
                    )
                } else {
                    EvaluationAction()
                }
            }

            else -> EvaluationAction()
        }
    }

    @Synchronized
    fun clear() {
        recentFailures.clear()
    }
}
