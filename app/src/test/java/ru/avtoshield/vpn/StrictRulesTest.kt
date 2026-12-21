package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.brain.*
import ru.avtoshield.vpn.model.*

class StrictRulesTest {
    private val planner = RoutePlanner(ScoreMatrix(), DpiStrategyManager())
    private val server = ServerEntry("selected", "Test", "vless", outboundJson = "{}", subscriptionId = "sub")

    @Test
    fun manualRulesSurviveLossAndPrivateDestinations() {
        for (ip in listOf("192.168.1.1", "1.1.1.1", "fd00::1")) {
            for (mode in NetworkMode.entries) for (proto in listOf("tcp", "udp")) {
                fun route(rule: AppRuleMode, servers: List<ServerEntry>, key: String? = null) =
                    planner.decide("example", "example.org", ip, 443, proto, mode, "test",
                        AppRule("example", rule, key), servers).kind
                val pool = listOf(server)
                assertEquals(RouteKind.BLOCK, route(AppRuleMode.BLOCK, pool))
                assertEquals(RouteKind.BLOCK, route(AppRuleMode.PIN_SERVER, pool, "gone"))
                assertEquals(RouteKind.BLOCK, route(AppRuleMode.FORCE_VPN_AUTO, emptyList()))
                assertEquals(RouteKind.VPN, route(AppRuleMode.PIN_SERVER, pool, server.key))
                assertEquals(RouteKind.VPN, route(AppRuleMode.FORCE_VPN_AUTO, pool))
                assertEquals(RouteKind.DIRECT, route(AppRuleMode.FORCE_DIRECT, pool))
            }
        }
    }
}
