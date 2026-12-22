package ru.avtoshield.vpn

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.brain.*
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.subscription.SubscriptionCatalog

class ExperimentalTest {
    @Test fun connectionStatusRequiresProof() {
        val online = ru.avtoshield.vpn.vpn.VpnState.ONLINE
        assertEquals("Сервер не проверен", online.title(true, false))
        assertEquals("Включён без серверов", online.title(false, false))
        assertEquals("VPN включён", online.title(true, true))
    }
    private fun server(key: String) = ServerEntry(key, key, "vless", outboundJson = "{}",
        subscriptionId = "active", address = "$key.example", port = 443)

    @Test fun failedConfigNeverReachesTun() {
        val health = ServerHealth()
        val pool = listOf(server("broken"), server("good"))
        val tried = mutableListOf<String>()
        val choice = firstLoadable("broken", pool, health) { tried.add(it); it == "good" }
        assertEquals("good", choice?.key)
        assertEquals(listOf("broken","good"), tried)
        assertTrue(health.isDead("broken"))
        assertNull(firstLoadable("broken", pool, health) { false })
    }

    @Test fun expiredSourceRetainedAndDuplicateStaysAvailable() {
        val active = server("a")
        val expired = active.copy(subscriptionId = "old")
        val catalog = SubscriptionCatalog(listOf(expired, active, server("b").copy(subscriptionId = "old")))
        val routes = catalog.available(setOf("old"))
        assertEquals(active, routes.first())
        assertFalse(routes.last().supported)
        assertEquals(3, catalog.entries.size)
        assertTrue(catalog.available(emptySet()).all { it.supported })
    }

    @Test fun conservativeOnMobileAndLowMemory() {
        assertFalse(ProbePolicy.forDevice(true,false,8).compareAll)
        assertEquals(2, ProbePolicy.forDevice(false,true,8).tunnels)
        assertEquals(8, ProbePolicy.forDevice(false,false,4).tcp)
        assertTrue(ProbePolicy.forDevice(false,false,8).compareAll)
    }

    @Test fun stopsWhenNetworkChanges() = runTest {
        val health = ServerHealth()
        var current = true
        val hunter = ServerHunter(health, openPorts = { keys ->
            current = false
            keys.associateWith { 1L }
        }) { error("old network was probed") }
        assertEquals(0, hunter.hunt(listOf(server("a")), false, stillValid = { current }))
        assertFalse(health.isLive("a"))
    }

    @Test fun lastOfEightHundredIsFoundWithinMobileBudget() = runTest {
        val policy = ProbePolicy.forDevice(true,false,8)
        val health = ServerHealth()
        val pool = (1..800).map { server("s$it") }
        val last = pool.last().address
        var largest = 0
        val hunter = ServerHunter(health,policy,openPorts = { keys ->
            largest = maxOf(largest, keys.size)
            keys.filter { it.first == last }.associateWith { 1L }
        }) { Timing(25) }
        assertEquals(1, hunter.hunt(pool, false))
        assertTrue(largest <= 12)
        assertEquals(last, health.live(pool).single().address)
    }
}
