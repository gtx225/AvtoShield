package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.subscription.SubscriptionCatalog
import ru.avtoshield.vpn.subscription.isSubscriptionUrl
import ru.avtoshield.vpn.subscription.SubscriptionParser

class SubscriptionCatalogTest {
    private val first = ServerEntry("same", "First", "vless", outboundJson = "{}", subscriptionId = "a")
    private val second = first.copy(label = "Second", subscriptionId = "b")

    @Test
    fun sharedServerSurvivesReloadAndDeletion() {
        val catalog = SubscriptionCatalog(listOf(first))
        catalog.replace("b", listOf(second))
        assertEquals(listOf(first), catalog.routes)
        val restored = SubscriptionCatalog(catalog.entries)
        restored.replace("a", emptyList())
        assertEquals(listOf(second), restored.routes)
        restored.replace("b", emptyList())
        assertTrue(restored.routes.isEmpty())
    }

    @Test
    fun refreshReplacesOnlyOneSource() {
        val catalog = SubscriptionCatalog(listOf(first, second))
        val next = second.copy(key = "new")
        catalog.replace("b", listOf(next))
        assertEquals(listOf(first, next), catalog.routes)
    }

    @Test
    fun subscriptionLinkMustBeAnHttpAddress() {
        assertTrue(isSubscriptionUrl(" https://example.org:443/sub?k=1 "))
        assertTrue(isSubscriptionUrl("http://[::1]:8080"))
        listOf("", "vless://user@example.org", "https:///x", "https://x:70000", "[]", "base64")
            .forEach { assertFalse(isSubscriptionUrl(it), it) }
    }

    @Test
    fun malformedJsonDoesNotEchoInput() {
        val result = SubscriptionParser.parse("[secret", "a")
        assertTrue(result.servers.isEmpty())
        assertFalse(result.notice.contains("secret"))
    }
}
