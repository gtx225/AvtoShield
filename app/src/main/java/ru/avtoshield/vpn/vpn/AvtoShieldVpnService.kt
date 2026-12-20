package ru.avtoshield.vpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.AvtoShieldApp
import ru.avtoshield.vpn.MainActivity
import ru.avtoshield.vpn.R
import ru.avtoshield.vpn.engine.GoCoreNative
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteDecision
import ru.avtoshield.vpn.model.TelemetryEvent
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

class AvtoShieldVpnService : VpnService(), GoCoreNative.HostCallbacks {

    companion object {
        const val ACTION_START = "ru.avtoshield.vpn.START"
        const val ACTION_STOP = "ru.avtoshield.vpn.STOP"
        const val ACTION_NOT_LOADING = "ru.avtoshield.vpn.NOT_LOADING"
        private const val CHANNEL_ID = "avtoshield_vpn_channel"
        private const val NOTIF_ID = 1001
        private const val TUN_IPV4 = "10.111.0.1"
        private const val TUN_DNS_V4 = "10.111.0.2"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunInterface: ParcelFileDescriptor? = null
    private var monitorJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val uidPkgCache = ConcurrentHashMap<Int, String>()

    private val app: AvtoShieldApp get() = application as AvtoShieldApp
    private val connectivityManager: ConnectivityManager
        get() = getSystemService(ConnectivityManager::class.java)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_NOT_LOADING -> {
                app.brain.reportAppNotLoading()
                updateNotification()
                return START_STICKY
            }
            else -> {
                startVpn()
                return START_STICKY
            }
        }
    }

    private fun startVpn() {
        if (tunInterface != null) return
        val notif = buildNotification("Запуск АвтоЩит...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        // Register installed packages with the Brain for UI and seed rules.
        scope.launch {
            app.brain.registerInstalledApps(loadInstalledApps())
        }

        val netInfo = inspectActiveNetwork()

        val builder = Builder()
            .setSession("AvtoShield")
            .setMtu(1500)
            .addAddress(TUN_IPV4, 30)
            .addDnsServer(TUN_DNS_V4)
            .addRoute("0.0.0.0", 0)

        // Only capture IPv6 when the physical network actually has global IPv6 connectivity.
        if (netInfo.hasGlobalIpv6) {
            builder.addAddress("fd00:111::1", 126)
            builder.addRoute("::", 0)
        }

        // Exclude LAN & Tailscale subnets at the OS routing table level on Android 13+
        // so LAN ICMP ping and Tailscale run natively without entering tun0.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(
                "10.0.0.0" to 8,
                "172.16.0.0" to 12,
                "192.168.0.0" to 16,
                "100.64.0.0" to 10
            ).forEach { (ip, prefix) ->
                try {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(ip), prefix))
                } catch (_: Exception) {
                }
            }
        }

        // Exclude ourselves so outbound Xray/DPI/probe sockets never loop back into TUN.
        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }

        tunInterface = try {
            builder.establish()
        } catch (e: Exception) {
            app.brain.log("ERROR", "Не удалось создать TUN: ${e.message}")
            stopSelf()
            return
        }

        val pfd = tunInterface ?: return
        val goCore = app.goCore
        goCore.registerCallbacks(this)

        scope.launch {
            if (!goCore.isAvailable) {
                app.brain.log("ERROR", "Нативная библиотека libavtoshield.so не загружена")
                return@launch
            }
            val startRes = goCore.startEngine()
            if (startRes.isFailure) {
                app.brain.log("ERROR", "Ошибка запуска Xray: ${startRes.exceptionOrNull()?.message}")
                stopVpn()
                return@launch
            }
            app.brain.onNetworkChanged(netInfo.id, netInfo.label, netInfo.dns, netInfo.hasGlobalIpv6)
            val cfg = app.brain.settings.value
            val tunRes = goCore.startTun(
                tunFd = pfd.fd,
                mtu = 1500,
                localDns = netInfo.dns ?: cfg.localDns,
                remoteDns = cfg.remoteDns,
                networkId = netInfo.id,
                mode = app.brain.networkMode.value,
                defaultVpnKey = app.brain.getDefaultVpnKey(),
                hasIpv6 = netInfo.hasGlobalIpv6
            )
            if (tunRes.isFailure) {
                app.brain.log("ERROR", "Ошибка запуска TUN-стека: ${tunRes.exceptionOrNull()?.message}")
                stopVpn()
                return@launch
            }
            app.brain.setVpnRunning(true)
            app.brain.log("INFO", "АвтоЩит запущен (ядро Xray + gVisor + per-app DPI)")
            updateNotification()
            registerNetworkWatcher()
            startBackgroundMonitor()
        }
    }

    private fun stopVpn() {
        monitorJob?.cancel()
        monitorJob = null
        unregisterNetworkWatcher()
        app.brain.setVpnRunning(false)
        app.goCore.stopTun()
        app.goCore.stopEngine()
        try {
            tunInterface?.close()
        } catch (_: Exception) {
        }
        tunInterface = null
        app.brain.persist()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    // ---- GoCoreNative.HostCallbacks ----

    override fun protectFd(fd: Int): Boolean {
        return try {
            protect(fd)
        } catch (_: Exception) {
            false
        }
    }

    override fun resolveApp(proto: Int, srcIp: String, srcPort: Int, dstIp: String, dstPort: Int): String {
        return try {
            val osProto = if (proto == 17) OsConstants.IPPROTO_UDP else OsConstants.IPPROTO_TCP
            val uid = connectivityManager.getConnectionOwnerUid(
                osProto,
                InetSocketAddress(srcIp, srcPort),
                InetSocketAddress(dstIp, dstPort)
            )
            if (uid <= 0) return ""
            uidPkgCache.getOrPut(uid) {
                packageManager.getPackagesForUid(uid)?.firstOrNull().orEmpty()
            }
        } catch (_: Exception) {
            ""
        }
    }

    override fun selectRoute(pkg: String, domain: String, dstIp: String, dstPort: Int, proto: String): RouteDecision {
        return app.brain.selectRouteForFlow(pkg, domain, dstIp, dstPort, proto)
    }

    override fun onTelemetry(events: List<TelemetryEvent>) {
        app.brain.onTelemetryBatch(events)
    }

    // ---- Network monitoring & periodic WL / subscription check ----

    private fun registerNetworkWatcher() {
        unregisterNetworkWatcher()
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refreshActiveNetwork()
            }

            override fun onLost(network: Network) {
                // On Wi-Fi -> LTE handoff, cellular is already connected so onAvailable(lte) won't fire.
                // Re-inspect excluding the lost network so localDns & networkId switch immediately.
                val info = refreshActiveNetwork(excludeNetwork = network)
                if (info.id == "net:unknown") {
                    app.brain.log("WARN", "Активная физическая сеть потеряна")
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                refreshActiveNetwork()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                refreshActiveNetwork()
            }
        }
        networkCallback = cb
        try {
            connectivityManager.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkWatcher() {
        networkCallback?.let { cb ->
            try {
                connectivityManager.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
    }

    private fun startBackgroundMonitor() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            // Initial whitelist check shortly after start.
            delay(1500)
            app.brain.detectWhitelistMode()
            updateNotification()

            var tick = 0
            while (isActive) {
                delay(45_000)
                tick++
                app.brain.detectWhitelistMode()
                updateNotification()
                // Refresh stale subscriptions every ~30 min check cycle.
                if (tick % 40 == 0) {
                    app.brain.subscriptions.value
                        .filter { it.enabled && it.url.isNotBlank() }
                        .forEach { sub ->
                            val ageMs = System.currentTimeMillis() - sub.lastUpdatedMs
                            if (ageMs >= sub.autoUpdateHours * 3600_000L) {
                                app.brain.refreshSubscription(sub.id)
                            }
                        }
                }
            }
        }
    }

    private data class NetInfo(val id: String, val label: String, val dns: String?, val hasGlobalIpv6: Boolean)

    private fun refreshActiveNetwork(excludeNetwork: Network? = null): NetInfo {
        val info = inspectActiveNetwork(excludeNetwork)
        app.brain.onNetworkChanged(info.id, info.label, info.dns, info.hasGlobalIpv6)
        updateNotification()
        return info
    }

    private fun inspectActiveNetwork(excludeNetwork: Network? = null): NetInfo {
        val cm = connectivityManager
        @Suppress("DEPRECATION")
        val nets = cm.allNetworks
        var bestScore = -1
        var bestInfo: NetInfo? = null
        for (n in nets) {
            if (excludeNetwork != null && n == excludeNetwork) continue
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            val lp = cm.getLinkProperties(n)
            val dns = lp?.dnsServers?.firstOrNull { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }?.hostAddress
            val hasGlobalIpv6 = lp?.linkAddresses?.any { la ->
                val a = la.address
                a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress && !a.isSiteLocalAddress
            } ?: false
            var score = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 4
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 3
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                else -> 1
            }
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 10
            if (!dns.isNullOrBlank()) score += 1
            if (score > bestScore) {
                bestScore = score
                bestInfo = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetInfo("wifi:${lp?.interfaceName ?: "wlan"}", "Wi-Fi", dns, hasGlobalIpv6)
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetInfo("cell:${lp?.interfaceName ?: "rmnet"}", "Мобильная сеть", dns, hasGlobalIpv6)
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetInfo("eth:${lp?.interfaceName ?: "eth"}", "Ethernet", dns, hasGlobalIpv6)
                    else -> NetInfo("net:other", "Сеть", dns, hasGlobalIpv6)
                }
            }
        }
        return bestInfo ?: NetInfo("net:unknown", "Нет активной сети", null, false)
    }

    private fun loadInstalledApps(): List<Triple<String, String, Boolean>> {
        return try {
            val pm = packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PackageManager.ApplicationInfoFlags.of(0)
            } else null
            val list = if (flags != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(flags)
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            list.filter { it.packageName != packageName }
                .map { info ->
                    val label = try { pm.getApplicationLabel(info).toString() } catch (_: Exception) { info.packageName }
                    val isSys = (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    Triple(info.packageName, label, isSys)
                }
                .sortedBy { it.second.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vpn_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.vpn_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun updateNotification() {
        val mode = app.brain.networkMode.value
        val modeText = if (mode == NetworkMode.WHITELIST) "Белые списки (DPI пауза)" else "Обычная сеть (DPI активен)"
        val netLabel = app.brain.networkLabel.value
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification("$netLabel · $modeText"))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AvtoShieldVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notLoadingIntent = PendingIntent.getService(
            this, 2,
            Intent(this, AvtoShieldVpnService::class.java).setAction(ACTION_NOT_LOADING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield_tile)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.action_not_loading), notLoadingIntent).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.action_stop), stopIntent).build())
            .build()
    }
}
