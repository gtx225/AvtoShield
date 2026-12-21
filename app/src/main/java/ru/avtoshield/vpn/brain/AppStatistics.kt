package ru.avtoshield.vpn.brain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ru.avtoshield.vpn.model.AppRuntimeState
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.TelemetryEvent

/** Publish once per JNI batch. A stale flow can contribute bytes, never route health. */
internal class AppStatistics {
    private val entries = MutableStateFlow<Map<String, AppRuntimeState>>(emptyMap())
    val states = entries.asStateFlow()

    fun modify(pkg: String, action: (AppRuntimeState?) -> AppRuntimeState) {
        entries.update { it + (pkg to action(it[pkg])) }
    }

    fun mergeNew(apps: Map<String, AppRuntimeState>) {
        entries.update { apps + it }
    }

    fun reconcile(before: Map<String, AppRuntimeState>, after: Map<String, AppRuntimeState>) {
        entries.update { current ->
            val next = current.toMutableMap()
            for ((pkg, app) in after) {
                val live = current[pkg] ?: continue
                val old = before[pkg] ?: continue
                if (old !== app && old.currentRoute == live.currentRoute && old.currentServerKey == live.currentServerKey) {
                    next[pkg] = live.copy(currentRoute = app.currentRoute, currentServerKey = app.currentServerKey,
                        currentDpiStrategy = app.currentDpiStrategy, score = app.score,
                        latencyMs = 0, lastReason = "", healthOk = true)
                }
            }
            next
        }
    }

    fun applyBatch(events: List<TelemetryEvent>, stale: Set<Int>, now: Long) {
        if (events.isEmpty()) return
        entries.update { current ->
            val next = current.toMutableMap()
            for ((index, ev) in events.withIndex()) {
                val app = next[ev.pkg] ?: continue
                val active = if (app.currentRoute == RouteKind.VPN) "VPN:${app.currentServerKey}" else app.currentRoute.name
                val valid = index !in stale && ev.route == active
                next[ev.pkg] = app.copy(
                    txBytes = app.txBytes + ev.txBytes, rxBytes = app.rxBytes + ev.rxBytes,
                    latencyMs = ev.latencyMs.takeIf { valid && it > 0 } ?: app.latencyMs,
                    lastActiveMs = now,
                    healthOk = if (valid) ev.outcome == "ok" || ev.outcome == "tls_ok" else app.healthOk
                )
            }
            next
        }
    }
}
