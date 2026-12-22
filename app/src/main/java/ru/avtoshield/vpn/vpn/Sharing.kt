package ru.avtoshield.vpn.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.TetheringManager
import android.net.TetheringInterface
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.avtoshield.vpn.engine.GoCoreNative
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import ru.avtoshield.vpn.brain.BrainController
import java.util.Base64

data class ShareInfo(val address: String = "", val password: String = "", val error: String = "", val profiles: List<String> = emptyList(), val totals: List<Long> = emptyList())

class Sharing(private val context: Context, private val core: GoCoreNative) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val observed = if (Build.VERSION.SDK_INT >= 36) observeHotspot(context) else null
    private val state = MutableStateFlow(ShareInfo())
    val info = state.asStateFlow()

    @Suppress("DEPRECATION")
    private fun hotspot(): String? = runCatching {
        val active = observed?.value
        val uplinks = cm.allNetworks.mapNotNull { cm.getLinkProperties(it)?.interfaceName }.toSet()
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && it.name !in uplinks && (active?.contains(it.name) ?: it.name.matches(Regex("(ap_br_)?(wlan|softap|ap)\\d+"))) }
            .flatMap { it.interfaceAddresses }
            .firstOrNull { it.address is Inet4Address && it.address.isSiteLocalAddress && it.networkPrefixLength.toInt() == 24 }
            ?.address?.hostAddress
    }.getOrNull()

    @Synchronized fun start(brain: BrainController) {
        val key = brain.prepareDefaultServer()
        stop()
        val ip = hotspot()
        state.value = when {
            key.isBlank() -> ShareInfo(error = "Подключите VPN с доступным сервером")
            ip == null -> ShareInfo(error = "Включите точку доступа Wi-Fi в настройках телефона и повторите попытку.")
            else -> {
                val cfg = brain.settings.value
                val seeds = cfg.guestSeeds.takeIf { it.size == 5 } ?: newSeeds().also { tokens ->
                    brain.updateSettings { it.copy(guestSeeds = tokens) }
                }
                if (cfg.smartSharing) {
                    val servers = brain.servers.value
                    val keys = listOf(key) + (brain.health.standby(servers, key) + servers)
                        .asSequence().distinctBy { it.key }.filterNot { brain.health.isDead(it.key) }
                        .filter { it.supported && it.key != key }
                        .map { it.key }.take(6).filter { brain.ensureServerLoaded(it) }.take(2).toList()
                    val profiles = core.gateway(ip, keys, seeds.take(4))
                    if (profiles.size == 2) ShareInfo(ip, profiles = profiles)
                    else ShareInfo(error = "Туннель не запустился. Проверьте точку доступа.")
                } else {
                    val pass = seeds.last().take(16)
                    if (core.share(ip, pass, key)) ShareInfo(ip, pass)
                    else ShareInfo(error = "Не удалось открыть прокси на точке доступа")
                }
            }
        }
    }

    @Synchronized fun stop() {
        if (state.value.address.isNotBlank()) core.unshare()
        state.value = ShareInfo()
    }

    private fun newSeeds(): List<String> {
        val rng = SecureRandom()
        return List(5) { Base64.getEncoder().encodeToString(ByteArray(32).also(rng::nextBytes)) }
    }

    @Synchronized fun verify() {
        val prev = state.value.address
        if (prev.isNotBlank() && prev != hotspot()) stop()
        else if (state.value.profiles.isNotEmpty()) state.value = state.value.copy(totals = core.guestTraffic())
    }
}


// Process lifetime observer. Android 16+ can distinguish a hotspot from a Wi-Fi client.
@RequiresApi(36)
private fun observeHotspot(context: Context): MutableStateFlow<Set<String>?>? = runCatching {
    val result = MutableStateFlow<Set<String>?>(null)
    val manager = context.getSystemService(TetheringManager::class.java)
    manager.registerTetheringEventCallback(context.mainExecutor, object : TetheringManager.TetheringEventCallback {
        override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
            result.value = interfaces.filter { it.type == TetheringManager.TETHERING_WIFI }
                .mapTo(mutableSetOf()) { it.getInterface() }
        }
    })
    result
}.getOrNull()
