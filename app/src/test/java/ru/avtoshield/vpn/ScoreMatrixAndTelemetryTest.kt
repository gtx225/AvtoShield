package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.brain.DpiStrategyManager
import ru.avtoshield.vpn.brain.ScoreMatrix
import ru.avtoshield.vpn.brain.TelemetryEvaluator
import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.TelemetryEvent

class ScoreMatrixAndTelemetryTest {

    @Test
    fun `per-app scores are isolated across apps`() {
        val matrix = ScoreMatrix()
        val s1 = ServerEntry("s1", "India", "vless", outboundJson = "{}", subscriptionId = "sub")
        val s2 = ServerEntry("s2", "Finland", "vless", outboundJson = "{}", subscriptionId = "sub")
        val servers = listOf(s1, s2)

        matrix.reward("app.gemini", "s1", amount = 0.4, nowMs = 1000)
        matrix.penalize("app.gemini", "s2", "region-block", amount = 0.4, nowMs = 1000)

        matrix.reward("app.other", "s2", amount = 0.4, nowMs = 1000)

        assertEquals("s1", matrix.bestServer("app.gemini", servers, whitelistMode = false, nowMs = 1000)?.key)
        assertEquals("s2", matrix.bestServer("app.other", servers, whitelistMode = false, nowMs = 1000)?.key)
    }

    @Test
    fun `telemetry blackhole storm triggers failover and DPI autotune`() {
        val matrix = ScoreMatrix()
        val eval = TelemetryEvaluator(matrix, failureThreshold = 3, windowMs = 20_000)
        val ev = TelemetryEvent(pkg = "com.google.android.youtube", domain = "www.youtube.com", route = "DPI_BYPASS", outcome = "blackhole", txBytes = 500, rxBytes = 0)

        assertFalse(eval.onEvent(ev, 1000).shouldFailover)
        assertFalse(eval.onEvent(ev, 2000).shouldFailover)
        val action = eval.onEvent(ev, 3000)
        assertTrue(action.shouldFailover)
        assertTrue(action.shouldAutoTuneDpi)
        assertTrue(matrix.isBenched("com.google.android.youtube", ScoreMatrix.ROUTE_DPI, 4000))
    }

    @Test
    fun `dpi strategy manager isolates networks and matches parent domains`() {
        val mgr = DpiStrategyManager()
        mgr.save("wifi:home", "googlevideo.com", "tlsrec-sni", 95, ok = true)
        assertEquals("tlsrec-sni", mgr.getStrategy("wifi:home", "rr4---sn-abc.googlevideo.com")?.strategy)
        assertEquals(null, mgr.getStrategy("cell:rmnet0", "rr4---sn-abc.googlevideo.com"))
    }

    @Test
    fun `pruning removed servers preserves DIRECT and DPI scores`() {
        val matrix = ScoreMatrix()
        matrix.reward("app.a", ScoreMatrix.ROUTE_DIRECT, amount = 0.2)
        matrix.reward("app.a", ScoreMatrix.ROUTE_DPI, amount = 0.2)
        matrix.reward("app.a", "gone-server", amount = 0.3)
        matrix.reward("app.a", "kept-server", amount = 0.3)

        matrix.pruneRemovedServers(setOf("kept-server"))
        assertTrue(matrix.get("app.a", ScoreMatrix.ROUTE_DIRECT).success == 1)
        assertTrue(matrix.get("app.a", ScoreMatrix.ROUTE_DPI).success == 1)
        assertTrue(matrix.get("app.a", "kept-server").success == 1)
        assertTrue(matrix.get("app.a", "gone-server").success == 0)
    }

    @Test
    fun `stale DPI telemetry is ignored after app moves to VPN, WL, or benched DPI`() {
        val dpiEv = TelemetryEvent(
            pkg = "com.google.android.youtube",
            domain = "rr2---sn-abc.googlevideo.com",
            route = "DPI_BYPASS",
            outcome = "blackhole",
            txBytes = 500,
            rxBytes = 0
        )
        val vpnEv = dpiEv.copy(route = "VPN:srv1")

        // Benched DPI or already switched to VPN -> stale
        assertTrue(TelemetryEvaluator.isStaleDpiEvent(dpiEv, NetworkMode.NORMAL, AppRuleMode.AUTO, RouteKind.DPI_BYPASS, dpiBenched = true))
        assertTrue(TelemetryEvaluator.isStaleDpiEvent(dpiEv, NetworkMode.NORMAL, AppRuleMode.AUTO, RouteKind.VPN, dpiBenched = false))
        // Whitelist mode -> stale even if FORCE_DPI
        assertTrue(TelemetryEvaluator.isStaleDpiEvent(dpiEv, NetworkMode.WHITELIST, AppRuleMode.FORCE_DPI, RouteKind.DPI_BYPASS, dpiBenched = false))
        // Active manual rules overriding DPI -> stale
        assertTrue(TelemetryEvaluator.isStaleDpiEvent(dpiEv, NetworkMode.NORMAL, AppRuleMode.FORCE_VPN_AUTO, RouteKind.DPI_BYPASS, dpiBenched = false))
        assertTrue(TelemetryEvaluator.isStaleDpiEvent(dpiEv, NetworkMode.NORMAL, AppRuleMode.PIN_SERVER, RouteKind.DPI_BYPASS, dpiBenched = false))
        // Active DPI route in NORMAL mode -> NOT stale
        assertFalse(TelemetryEvaluator.isStaleDpiEvent(dpiEv, NetworkMode.NORMAL, AppRuleMode.AUTO, RouteKind.DPI_BYPASS, dpiBenched = false))
        assertFalse(TelemetryEvaluator.isStaleDpiEvent(dpiEv, NetworkMode.NORMAL, AppRuleMode.FORCE_DPI, RouteKind.VPN, dpiBenched = true))
        // Non-DPI telemetry -> never marked as stale DPI
        assertFalse(TelemetryEvaluator.isStaleDpiEvent(vpnEv, NetworkMode.NORMAL, AppRuleMode.AUTO, RouteKind.VPN, dpiBenched = true))
    }

    @Test
    fun `bare-IP DPI blackhole storm benches DPI without requesting domain autotune`() {
        val matrix = ScoreMatrix()
        val eval = TelemetryEvaluator(matrix, failureThreshold = 3, windowMs = 20_000)
        val bareIpEv = TelemetryEvent(
            pkg = "com.google.android.youtube",
            domain = "",
            dstIp = "87.245.221.45",
            route = "DPI_BYPASS",
            outcome = "blackhole",
            txBytes = 1567,
            rxBytes = 0
        )

        assertFalse(eval.onEvent(bareIpEv, 1000).shouldFailover)
        assertFalse(eval.onEvent(bareIpEv, 2000).shouldFailover)
        val action = eval.onEvent(bareIpEv, 3000)
        assertTrue(action.shouldFailover)
        assertFalse(action.shouldAutoTuneDpi)
        assertTrue(matrix.isBenched("com.google.android.youtube", ScoreMatrix.ROUTE_DPI, 4000))
    }

    @Test
    fun `bestWhitelistVerifiedServer picks verified non-benched server across all apps`() {
        val matrix = ScoreMatrix()
        val wl1 = ServerEntry("wl1", "WL 1", "vless", outboundJson = "{}", subscriptionId = "sub")
        val wl2 = ServerEntry("wl2", "WL 2", "vless", outboundJson = "{}", subscriptionId = "sub")
        val servers = listOf(wl1, wl2)

        matrix.reward("com.android.shell", "wl2", amount = 0.22, latencyMs = 568, whitelistVerified = true, nowMs = 1000)
        assertEquals("wl2", matrix.bestWhitelistVerifiedServer(servers, nowMs = 1500)?.key)

        // Benched verified server is ignored
        matrix.penalize("com.android.shell", "wl2", reason = "wl-fail", nowMs = 2000)
        assertEquals(null, matrix.bestWhitelistVerifiedServer(servers, nowMs = 2500))
    }

    @Test
    fun `untagged VPN events are ignored and repeated DPI failures escalate cooldown`() {
        val matrix = ScoreMatrix()
        val eval = TelemetryEvaluator(matrix, failureThreshold = 3, windowMs = 20_000)
        val untaggedVpn = TelemetryEvent(
            pkg = "app.revanced.android.youtube",
            domain = "rr1---sn-abc.googlevideo.com",
            route = "VPN",
            outcome = "blackhole",
            txBytes = 500,
            rxBytes = 0
        )
        repeat(4) { i ->
            assertFalse(eval.onEvent(untaggedVpn, 1000L + i * 100).shouldFailover)
        }
        assertEquals(0, matrix.get("app.revanced.android.youtube", "VPN").fail)

        // Repeated DPI failures escalate cooldown from 10m -> 2h -> 6h (cleared on network change)
        val dpiEv = untaggedVpn.copy(route = "DPI_BYPASS", outcome = "timeout")
        repeat(3) { i -> eval.onEvent(dpiEv, 10_000L + i * 100) } // fail=1 -> 10m
        assertTrue(matrix.isBenched("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, 10_000L + 9 * 60_000L))
        assertFalse(matrix.isBenched("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, 10_000L + 11 * 60_000L))

        // Simulate 2 prior fails -> next bench is 2h
        matrix.penalize("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, "prev", cooldownMs = 0L, nowMs = 20_000L)
        repeat(3) { i -> eval.onEvent(dpiEv, 30_000L + i * 100) } // prevFails=2 -> 2h
        assertTrue(matrix.isBenched("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, 30_000L + 90 * 60_000L))
        assertFalse(matrix.isBenched("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, 30_000L + 125 * 60_000L))

        // Simulate >=4 prior fails -> next bench is 6h, and clearDpiCooldown unbenches for a new network
        matrix.penalize("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, "prev2", cooldownMs = 0L, nowMs = 40_000L)
        repeat(3) { i -> eval.onEvent(dpiEv, 50_000L + i * 100) } // prevFails=4 -> 6h
        assertTrue(matrix.isBenched("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, 50_000L + 5 * 3600_000L))
        matrix.clearDpiCooldown()
        assertFalse(matrix.isBenched("app.revanced.android.youtube", ScoreMatrix.ROUTE_DPI, 50_000L + 1000L))
    }
}
