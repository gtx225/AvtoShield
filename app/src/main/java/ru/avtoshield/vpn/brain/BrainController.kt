package ru.avtoshield.vpn.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.avtoshield.vpn.data.JsonStore
import ru.avtoshield.vpn.engine.ProxyEngineBackend
import ru.avtoshield.vpn.engine.RootNfqwsManager
import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.AppRuntimeState
import ru.avtoshield.vpn.model.AppSettings
import ru.avtoshield.vpn.model.BrainLogEntry
import ru.avtoshield.vpn.model.DpiStrategyRecord
import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.PersistedState
import ru.avtoshield.vpn.model.ProbeRequest
import ru.avtoshield.vpn.model.RouteDecision
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.model.SubscriptionConfig
import ru.avtoshield.vpn.model.TelemetryEvent
import ru.avtoshield.vpn.subscription.SubscriptionCatalog
import ru.avtoshield.vpn.subscription.isSubscriptionUrl
import ru.avtoshield.vpn.subscription.SubscriptionFetcher
import ru.avtoshield.vpn.subscription.SubscriptionParser
import ru.avtoshield.vpn.vpn.ConnectionState
import ru.avtoshield.vpn.vpn.VpnState
import java.util.UUID
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * Central autonomous orchestrator ("Мозг"):
 * - Maintains subscriptions, servers, per-app rules, 2D ScoreMatrix, and per-domain DPI strategies.
 * - Detects WHITELIST mode and automatically disables DPI bypass / root nfqws while WL is active.
 * - Evaluates passive telemetry and triggers instant per-app failover + active probes.
 */
class BrainController(
    private val store: JsonStore,
    val backend: ProxyEngineBackend,
    val rootNfqws: RootNfqwsManager = RootNfqwsManager(),
    private val deviceIdProvider: () -> String = { "android-default" }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probeDispatcher = Dispatchers.IO.limitedParallelism(3)
    private val opMutex = Mutex()

    private val loaded = store.load()
    val scoreMatrix = ScoreMatrix(loaded.scores)
    val dpiStrategies = DpiStrategyManager(loaded.dpiStrategies)
    val whitelistDetector = WhitelistDetector()
    val telemetryEvaluator = TelemetryEvaluator(scoreMatrix)
    val routePlanner = RoutePlanner(scoreMatrix, dpiStrategies)

    private val updater = ru.avtoshield.vpn.subscription.SubscriptionUpdater(backend, deviceIdProvider) { level, text ->
        log(level, text)
    }
    private val _subscriptions = MutableStateFlow(loaded.subscriptions)
    val subscriptions: StateFlow<List<SubscriptionConfig>> = _subscriptions.asStateFlow()

    private val catalog = SubscriptionCatalog(loaded.servers)
    private val _refreshing = MutableStateFlow(emptySet<String>())
    val refreshing = _refreshing.asStateFlow()
    private val _servers = MutableStateFlow(catalog.routes)
    val servers: StateFlow<List<ServerEntry>> = _servers.asStateFlow()

    private val _rules = MutableStateFlow(loaded.rules)
    val rules: StateFlow<Map<String, AppRule>> = _rules.asStateFlow()

    private val _settings = MutableStateFlow(loaded.settings)
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val connection = ConnectionState()
    val vpnRunning = connection.running
    val storageUnavailable get() = store.unavailable
    val storageIssue = MutableStateFlow(if (store.unavailable) "Не удалось открыть хранилище. Данные не перезаписаны." else if (store.recovered) "Восстановлена резервная копия" else "")

    private val _networkMode = MutableStateFlow(whitelistDetector.currentMode(loaded.settings.modeOverride))
    val networkMode: StateFlow<NetworkMode> = _networkMode.asStateFlow()

    private val _networkId = MutableStateFlow("default")
    val networkId: StateFlow<String> = _networkId.asStateFlow()

    private val _networkLabel = MutableStateFlow("Сеть не определена")
    val networkLabel: StateFlow<String> = _networkLabel.asStateFlow()

    private val _rootAvailable = MutableStateFlow(false)
    val rootAvailable: StateFlow<Boolean> = _rootAvailable.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _scanProgress = MutableStateFlow("")
    val scanProgress: StateFlow<String> = _scanProgress.asStateFlow()

    private val _wlCheckStatus = MutableStateFlow("")
    val wlCheckStatus: StateFlow<String> = _wlCheckStatus.asStateFlow()

    private val _lastActivePkg = MutableStateFlow("")
    val lastActivePkg: StateFlow<String> = _lastActivePkg.asStateFlow()

    private val statistics = AppStatistics()
    val appStates = statistics.states

    private val diagnostics = Diagnostics()
    val logs = diagnostics.logs

    private val _dpiList = MutableStateFlow(dpiStrategies.allRecords())
    val dpiList: StateFlow<List<DpiStrategyRecord>> = _dpiList.asStateFlow()

    private val appLabels = ConcurrentHashMap<String, String>()
    private val appIsSystem = ConcurrentHashMap<String, Boolean>()
    private val loadedServerCache = ConcurrentHashMap.newKeySet<String>()
    private val autoTuningInFlight = ConcurrentHashMap.newKeySet<String>()
    private val lastActiveProbeMs = ConcurrentHashMap<String, Long>()
    private val failedProbeBackoffUntilMs = ConcurrentHashMap<String, Long>()
    private val lastRoutineWlLogMs = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var pendingNetworkCheckJob: Job? = null

    @Volatile
    private var defaultVpnKey: String = ""

    @Volatile
    private var hasGlobalIpv6: Boolean = false
    @Volatile private var networkDns: String? = null

    init {
        if (loaded.settings.rootNfqwsEnabled) scope.launch {
            _rootAvailable.value = rootNfqws.isRootAvailable()
            if (_rootAvailable.value) {
                log("INFO", "Обнаружен root (su): доступен опциональный режим ядра nfqws")
            }
        }
        // Seed initial state from persisted servers.
        refreshDefaultVpnKey()
    }

    fun registerInstalledApps(apps: List<Triple<String, String, Boolean>>) {
        val before = appStates.value
        val next = before.toMutableMap()
        val mode = _networkMode.value
        val netId = _networkId.value
        val srvs = _servers.value
        val rls = _rules.value
        for ((pkg, label, isSys) in apps) {
            appLabels[pkg] = label
            appIsSystem[pkg] = isSys
            if (pkg !in next) {
                val dec = routePlanner.decide(pkg, "", "", 443, "tcp", mode, netId, rls[pkg], srvs)
                next[pkg] = AppRuntimeState(
                    packageName = pkg,
                    appLabel = label,
                    currentRoute = dec.kind,
                    currentServerKey = dec.serverKey.ifBlank { null },
                    currentDpiStrategy = dec.dpiStrategy.ifBlank { null },
                    isSystem = isSys
                )
            }
        }
        statistics.mergeNew(next)
    }

    fun setVpnRunning(running: Boolean) {
        connection.set(if (running) VpnState.ONLINE else VpnState.STOPPING)
        if (!running) {
            pendingNetworkCheckJob?.cancel()
            loadedServerCache.clear()
            _networkId.value = "default"
            networkDns = null
            if (rootNfqws.isRunning) {
                rootNfqws.stop()
                log("DPI", "Root nfqws остановлен вместе с VPN")
            }
        }
        if (running) {
            syncRootNfqwsForMode(_networkMode.value)
        }
    }

    fun onNetworkChanged(newNetId: String, label: String, localDns: String?, hasIpv6: Boolean = false) {
        if (newNetId == "net:unknown") {
            pendingNetworkCheckJob?.cancel()
            _networkId.value = newNetId
            _networkLabel.value = label
            return
        }
        val prevNetId = _networkId.value
        val changed = newNetId != prevNetId
        val dnsChanged = localDns != networkDns
        val v6Changed = hasIpv6 != hasGlobalIpv6
        _networkId.value = newNetId
        _networkLabel.value = label
        hasGlobalIpv6 = hasIpv6
        networkDns = localDns?.takeIf { it.isNotBlank() }
        if (changed) {
            // Keep whitelistDetector aligned with current _networkMode so the immediate probe below
            // always triggers applyNetworkMode() on a real mode change (never sticks in old WHITELIST).
            whitelistDetector.resetOnNetworkChange(_networkMode.value)
            // Preserve persisted DPI cooldowns across cold-start ("default" -> actual network);
            // only clear them when genuinely switching from one real network to another.
            if (prevNetId != "default") {
                scoreMatrix.clearDpiCooldown()
                telemetryEvaluator.clear()
            }
            val dnsInfo = if (!localDns.isNullOrBlank()) ", DNS=$localDns" else ""
            log("INFO", "Смена сети: $label ($newNetId$dnsInfo, IPv6=${if (hasIpv6) "да" else "нет"})")
            // Push updated LocalDNS/NetworkID/HasIPv6 into gVisor immediately before WL HTTP probes run.
            syncTunConfig()
            // Debounce WL probe by 4s on real network switches so Wi-Fi <-> LTE handoff, routes,
            // and DNS finish settling before RU/global probes run.
            pendingNetworkCheckJob?.cancel()
            val delayMs = if (prevNetId == "default") 0L else 4_000L
            _wlCheckStatus.value = if (delayMs > 0L) {
                "Смена сети, проверю через ${delayMs / 1000} с..."
            } else {
                "Определяю режим сети..."
            }
            pendingNetworkCheckJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                detectWhitelistMode(immediate = true)
                syncTunConfig()
            }
        } else if (v6Changed || dnsChanged) {
            syncTunConfig()
        }
    }

    fun selectRouteForFlow(pkg: String, domain: String, dstIp: String, dstPort: Int, proto: String): RouteDecision {
        val cleanPkg = pkg.ifBlank { "unknown" }
        if (cleanPkg != "unknown") {
            _lastActivePkg.value = cleanPkg
        }
        val mode = _networkMode.value
        val netId = _networkId.value
        val srvs = _servers.value
        val rule = _rules.value[cleanPkg]
        var dec = routePlanner.decide(cleanPkg, domain, dstIp, dstPort, proto, mode, netId, rule, srvs)

        // Ensure chosen VPN server is hot-loaded inside the single xray-core instance.
        if (dec.kind == RouteKind.VPN && !ensureServerLoaded(dec.serverKey)) {
            dec = RouteDecision(RouteKind.BLOCK)
            if (rule?.mode != AppRuleMode.PIN_SERVER) triggerAppProbe(cleanPkg, skipDirectAndDpi = true)
        }

        // Record lightweight runtime snapshot (without spamming StateFlow on unknown packets).
        if (cleanPkg != "unknown") {
            val prev = appStates.value[cleanPkg]
            val rec = scoreMatrix.get(cleanPkg, if (dec.kind == RouteKind.VPN) dec.serverKey else dec.kind.name)
            val domains = if (domain.isNotBlank()) {
                (listOf(domain) + (prev?.recentDomains ?: emptyList())).distinct().take(6)
            } else {
                prev?.recentDomains ?: emptyList()
            }
            if (prev == null || prev.currentRoute != dec.kind || prev.currentServerKey != dec.serverKey.ifBlank { null } || prev.recentDomains != domains) {
                val routeChanged = prev != null && (prev.currentRoute != dec.kind || prev.currentServerKey != dec.serverKey.ifBlank { null })
                val updated = (prev ?: AppRuntimeState(
                    packageName = cleanPkg,
                    appLabel = appLabels[cleanPkg] ?: cleanPkg,
                    isSystem = appIsSystem[cleanPkg] ?: false
                )).copy(
                    currentRoute = dec.kind,
                    currentServerKey = dec.serverKey.ifBlank { null },
                    currentDpiStrategy = dec.dpiStrategy.ifBlank { null },
                    score = rec.score,
                    recentDomains = domains,
                    lastReason = if (routeChanged) "" else prev?.lastReason.orEmpty(),
                    lastActiveMs = System.currentTimeMillis()
                )
                statistics.modify(cleanPkg) { latest ->
                    if (latest == null) updated else updated.copy(
                        txBytes = latest.txBytes, rxBytes = latest.rxBytes,
                        latencyMs = if (routeChanged) 0 else latest.latencyMs
                    )
                }
            }
        }

        return dec
    }

    fun onTelemetryBatch(events: List<TelemetryEvent>) {
        val now = System.currentTimeMillis()
        val mode = _networkMode.value
        val stale = mutableSetOf<Int>()
        for ((index, ev) in events.withIndex()) {
            val pkg = ev.pkg
            val hasPkg = pkg.isNotBlank() && pkg != "unknown"
            val prev = if (hasPkg) appStates.value[pkg] else null
            val staleDpi = hasPkg && TelemetryEvaluator.isStaleDpiEvent(
                ev = ev,
                mode = mode,
                ruleMode = _rules.value[pkg]?.mode,
                currentRoute = prev?.currentRoute,
                dpiBenched = scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI, now)
            )
            if (ev.route == "DPI_BYPASS" && ev.outcome != "ok" && ev.outcome != "tls_ok") {
                if (staleDpi) {
                    log("INFO", "Устаревший сокет DPI (${ev.strategy}) на ${ev.domain.ifBlank { ev.dstIp }} [$pkg]: ${ev.outcome}", pkg)
                } else {
                    log("DPI", "Сбой DPI (${ev.strategy}) на ${ev.domain.ifBlank { ev.dstIp }} [${pkg.ifBlank { "uid?" }}]: ${ev.outcome} tx=${ev.txBytes} rx=${ev.rxBytes} ${ev.error}", pkg)
                }
            }
            if (!hasPkg) continue
            if (staleDpi) {
                stale += index
                continue
            }
            val action = telemetryEvaluator.onEvent(ev, now)
            if (action.shouldFailover) {
                val ruleMode = _rules.value[pkg]?.mode
                // Never override an explicit user PIN_SERVER or react to idle push-notification blackholes.
                if (ruleMode == AppRuleMode.PIN_SERVER || ruleMode == AppRuleMode.BLOCK || ruleMode == AppRuleMode.FORCE_DIRECT || ev.domain == "notifications-pa.googleapis.com") {
                    continue
                }
                log("SWITCH", "Автопереключение для ${appLabels[pkg] ?: pkg} [${ev.route}]: ${action.reason}", pkg)
                // Browsers visit both RU (DIRECT) and blocked foreign sites in the same package:
                // learn the failing non-RU TCP domain as VPN instead of breaking the whole browser or falsely
                // probing connectivitycheck.gstatic.com over DPI. Ignore WebRTC STUN/TURN UDP probes.
                if (SeedRules.isBrowserPackage(pkg) && ev.domain.isNotBlank() &&
                    ev.proto != "udp" &&
                    !ev.domain.lowercase().startsWith("stun.") &&
                    !ev.domain.lowercase().startsWith("turn.") &&
                    !SeedRules.isRussianDomain(ev.domain) &&
                    (ev.route == ScoreMatrix.ROUTE_DIRECT || ev.route == ScoreMatrix.ROUTE_DPI)
                ) {
                    val before = routePlanner.isAutoVpnDomain(ev.domain, now)
                    routePlanner.markAutoVpnDomain(ev.domain, nowMs = now)
                    if (!before && routePlanner.isAutoVpnDomain(ev.domain, now)) {
                        if (defaultVpnKey.isNotBlank()) ensureServerLoaded(defaultVpnKey)
                        log("SWITCH", "Браузер: домен ${ev.domain} переведён на VPN (остальные сайты не затронуты)", pkg)
                    }
                    continue
                }
                if (SeedRules.isVendorBackgroundPackage(pkg)) {
                    continue
                }
                if (action.shouldAutoTuneDpi && _networkMode.value == NetworkMode.NORMAL) {
                    // TelemetryEvaluator already benched ROUTE_DPI right before returning shouldAutoTuneDpi=true,
                    // so pass fromTelemetry=true to run autoTuneDpi and escalate to VPN if needed.
                    triggerDomainAutoTune(ev.domain, pkg, failedStrategy = ev.strategy, fromTelemetry = true)
                } else if (ev.route == ScoreMatrix.ROUTE_DPI) {
                    // Bare-IP DPI blackhole (e.g. googlevideo IP without SNI): escalate straight to VPN
                    // instead of probing www.youtube.com/generate_204 and clearing the DPI cooldown.
                    triggerAppProbe(pkg, skipDirectAndDpi = true)
                } else {
                    triggerAppProbe(pkg)
                }
            }
        }
        statistics.applyBatch(events, stale, now)
    }

    private fun triggerDomainAutoTune(
        domain: String,
        pkg: String = "",
        failedStrategy: String = "",
        fromTelemetry: Boolean = false
    ) {
        if (domain.isBlank()) return
        if (!fromTelemetry && pkg.isNotBlank() && _rules.value[pkg]?.mode != AppRuleMode.FORCE_DPI &&
            scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI)
        ) {
            return
        }
        if (!autoTuningInFlight.add(domain)) return
        val netId = _networkId.value
        scope.launch {
            try {
                log("DPI", "Автоподбор DPI-стратегии для $domain ($netId)...")
                val res = backend.autoTuneDpi(netId, domain, 443, 3500)
                if (res.ok && res.bestStrategy.isNotBlank() && res.bestStrategy != failedStrategy) {
                    dpiStrategies.save(netId, domain, res.bestStrategy, res.bestLatencyMs, ok = true)
                    backend.setDpiStrategy(netId, domain, res.bestStrategy)
                    _dpiList.value = dpiStrategies.allRecords()
                    persist()
                    log("DPI", "Найдена стратегия $domain → ${res.bestStrategy} (${res.bestLatencyMs} ms)")
                } else {
                    // DPI bypass failed (or only matched the already-failing strategy) for this domain:
                    // escalate the app to a real verified VPN server instead of looping on dead DPI.
                    if (pkg.isNotBlank()) {
                        val cooldownMs = if (SeedRules.isVideoCdnDomain(domain)) 30 * 60_000L else 15 * 60_000L
                        val reason = if (res.ok && res.bestStrategy == failedStrategy) {
                            "dpi-same-strategy-failed:$domain"
                        } else {
                            "dpi-failed:$domain"
                        }
                        scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DPI, reason = reason, amount = 0.40, cooldownMs = cooldownMs)
                        scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DIRECT, reason = reason, amount = 0.40, cooldownMs = cooldownMs)
                        log("WARN", "TLS-стратегия для $domain не подошла — подбираю VPN для ${appLabels[pkg] ?: pkg}", pkg)
                        probeAndOptimizeApp(pkg, force = true, skipDirectAndDpi = true)
                        persist()
                    } else {
                        log("WARN", "TLS-стратегия для $domain не подошла")
                    }
                }
            } finally {
                autoTuningInFlight.remove(domain)
            }
        }
    }

    private fun triggerAppProbe(pkg: String, skipDirectAndDpi: Boolean = false) {
        val now = System.currentTimeMillis()
        val backoffUntil = failedProbeBackoffUntilMs[pkg] ?: 0L
        if (now < backoffUntil) return
        val last = lastActiveProbeMs[pkg] ?: 0L
        val cooldown = _settings.value.activeScanCooldownSec * 1000L
        if (now - last < cooldown / 4) return
        lastActiveProbeMs[pkg] = now
        scope.launch {
            probeAndOptimizeApp(pkg, skipDirectAndDpi = skipDirectAndDpi)
            persist()
        }
    }

    /** 1-tap "Не грузит" button from notification or UI. */
    fun reportAppNotLoading(pkg: String = _lastActivePkg.value) {
        val target = pkg.ifBlank { log("INFO", "Сначала откройте нужное приложение"); return }
        val manual = rules.value[target]?.mode
        if (manual != null && manual != AppRuleMode.AUTO) {
            scope.launch { probeAndOptimizeApp(target, force = true) }
            return
        }
        val state = appStates.value[target]
        val routeId = when (state?.currentRoute) {
            RouteKind.VPN -> state.currentServerKey ?: ScoreMatrix.ROUTE_DIRECT
            RouteKind.DPI_BYPASS -> ScoreMatrix.ROUTE_DPI
            else -> ScoreMatrix.ROUTE_DIRECT
        }
        val escalateToVpn = routeId == ScoreMatrix.ROUTE_DPI || routeId == ScoreMatrix.ROUTE_DIRECT
        scoreMatrix.penalize(target, routeId, reason = "manual-not-loading", amount = 0.35, cooldownMs = 15 * 60_000L)
        log("SWITCH", "Кнопка «Не грузит»: понижен маршрут $routeId для ${appLabels[target] ?: target}", target)
        scope.launch {
            probeAndOptimizeApp(target, force = true, skipDirectAndDpi = escalateToVpn)
            persist()
        }
    }

    suspend fun detectWhitelistMode(immediate: Boolean = false): NetworkMode {
        val cfg = _settings.value
        if (cfg.modeOverride != ModeOverride.AUTO) {
            val forced = whitelistDetector.currentMode(cfg.modeOverride)
            val label = if (cfg.modeOverride == ModeOverride.FORCE_WHITELIST) "БС" else "Обычный"
            _wlCheckStatus.value = "Ручной режим: $label (для авто — выбери «Авто»)"
            applyNetworkMode(forced, "ручной режим: ${cfg.modeOverride}")
            return forced
        }

        if (immediate) {
            _wlCheckStatus.value = "Проверяю сеть (RU и зарубеж)..."
        }

        val startNetwork = networkId.value
        val (ruOk, globalOk) = coroutineScope {
            val ruJobs = cfg.ruProbeUrls.map { url ->
                async(probeDispatcher) {
                    backend.probeUrl(ProbeRequest(RouteKind.DIRECT, url = url, timeoutMs = 3500)).ok
                }
            }
            val globalJobs = cfg.globalProbeUrls.map { url ->
                async(probeDispatcher) {
                    backend.probeUrl(ProbeRequest(RouteKind.DIRECT, url = url, timeoutMs = 3500)).ok
                }
            }
            ruJobs.awaitAll().count { it } to globalJobs.awaitAll().count { it }
        }
        if (startNetwork != networkId.value || cfg.modeOverride != settings.value.modeOverride) return networkMode.value
        val sample = WhitelistDetector.MatrixSample(
            ruOkCount = ruOk,
            ruTotal = cfg.ruProbeUrls.size,
            globalOkCount = globalOk,
            globalTotal = cfg.globalProbeUrls.size
        )
        val res = whitelistDetector.evaluate(sample, cfg.modeOverride, immediate = immediate)
        // Always compare against _networkMode.value so detector and UI state can never drift apart.
        if (res.changed || _networkMode.value != res.mode) {
            applyNetworkMode(res.mode, res.reason)
            lastRoutineWlLogMs.set(System.currentTimeMillis())
        } else {
            val now = System.currentTimeMillis()
            val last = lastRoutineWlLogMs.get()
            if (immediate || now - last >= 30 * 60_000L) {
                lastRoutineWlLogMs.set(now)
                log("WL", "Проверка БС: ${res.reason}")
            }
        }
        val prefix = if (res.mode == NetworkMode.WHITELIST) "⚠ " else "✓ "
        _wlCheckStatus.value = prefix + res.reason
        return _networkMode.value
    }

    private fun applyNetworkMode(mode: NetworkMode, reason: String) {
        val prev = _networkMode.value
        _networkMode.value = mode
        if (prev != mode) {
            log("WL", "Режим сети: $prev → $mode ($reason)")
        }
        syncRootNfqwsForMode(mode)
        refreshDefaultVpnKey()
        recomputeAppStates()
        syncTunConfig()
    }

    private fun syncRootNfqwsForMode(mode: NetworkMode) {
        val cfg = _settings.value
        if (mode == NetworkMode.WHITELIST || !cfg.rootNfqwsEnabled) {
            if (rootNfqws.isRunning) {
                rootNfqws.stop()
                log("DPI", "Root nfqws поставлен на паузу (режим WL)")
            }
            return
        }
        if (vpnRunning.value && cfg.rootNfqwsEnabled && _rootAvailable.value && !rootNfqws.isRunning) {
            val res = rootNfqws.start(cfg.nfqwsBinaryPath, cfg.nfqwsExtraPortsUdp)
            if (res.isSuccess) {
                log("DPI", "Root nfqws запущен (${cfg.nfqwsExtraPortsUdp})")
            } else {
                log("ERROR", "Root nfqws не запустился: ${res.exceptionOrNull()?.message}")
            }
        }
    }

    /** Tests and picks the best working route/server specifically for one app. */
    suspend fun probeAndOptimizeApp(pkg: String, force: Boolean = false, skipDirectAndDpi: Boolean = false) =
        kotlinx.coroutines.withContext(probeDispatcher) { probeApp(pkg, force, skipDirectAndDpi) }

    private fun probeApp(pkg: String, force: Boolean, skipDirectAndDpi: Boolean) {
        val currentRule = _rules.value[pkg]
        val srvs = _servers.value.filter {
            it.supported && (currentRule?.mode != AppRuleMode.PIN_SERVER || it.key == currentRule.pinnedServerKey)
        }
        val mode = _networkMode.value
        val netId = _networkId.value
        val rule = _rules.value[pkg]
        val prevDomains = appStates.value[pkg]?.recentDomains.orEmpty()
        val probes = SeedRules.defaultProbesForPackage(pkg, prevDomains)
        val probe = probes.first()
        val label = appLabels[pkg] ?: pkg

        if (rule?.mode == AppRuleMode.BLOCK) return

        val directBenched = scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DIRECT) && rule?.mode != AppRuleMode.FORCE_DIRECT
        val dpiBenched = scoreMatrix.isBenched(pkg, ScoreMatrix.ROUTE_DPI) && rule?.mode != AppRuleMode.FORCE_DPI
        val profile = SeedRules.classifyPackage(pkg)
        val isGeoSensitive = profile == SeedRules.AppProfile.GEO_SENSITIVE
        val isDynamicProbe = probe.url != "https://connectivitycheck.gstatic.com/generate_204" &&
            profile == SeedRules.AppProfile.GENERAL
        val preferGeminiTag = pkg.lowercase().contains("bard") || pkg.lowercase().contains("gemini")

        // Step 1: Test DIRECT (skip when escalating straight to VPN, benched, or for geo-sensitive apps)
        if ((!skipDirectAndDpi || rule?.mode == AppRuleMode.FORCE_DIRECT) && !directBenched && (rule?.mode == AppRuleMode.FORCE_DIRECT ||
            (rule?.mode != AppRuleMode.FORCE_VPN_AUTO && rule?.mode != AppRuleMode.PIN_SERVER && !isGeoSensitive))
        ) {
            val directRes = backend.probeUrl(
                ProbeRequest(RouteKind.DIRECT, url = probe.url, timeoutMs = 4000, readBody = probe.readBody)
            )
            if (directRes.ok) {
                scoreMatrix.reward(pkg, ScoreMatrix.ROUTE_DIRECT, amount = 0.20, latencyMs = directRes.latencyMs)
                updateAppRuntime(pkg, RouteKind.DIRECT, null, null, true, "DIRECT ok (${directRes.latencyMs} ms)")
                log("INFO", "$label: работает DIRECT (${directRes.latencyMs} ms)", pkg)
                return
            } else if (directRes.regionBlocked) {
                scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DIRECT, "region-blocked", 0.40)
            } else {
                scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DIRECT, directRes.error.ifBlank { "HTTP ${directRes.statusCode}" }, 0.22)
            }
        }

        if (rule?.mode == AppRuleMode.FORCE_DIRECT) {
            updateAppRuntime(pkg, RouteKind.DIRECT, null, null, false, "Прямой маршрут недоступен")
            return
        }

        // Step 2: Test DPI_BYPASS in NORMAL mode only.
        // Never run DPI_BYPASS for GEO_SENSITIVE apps (e.g. Gemini returns HTTP 200 HTML even from RU IP, then fails chat with 1060!).
        if (!skipDirectAndDpi && !dpiBenched && !isGeoSensitive && mode == NetworkMode.NORMAL &&
            rule?.mode != AppRuleMode.FORCE_VPN_AUTO && rule?.mode != AppRuleMode.PIN_SERVER
        ) {
            val dom = extractHost(probe.url)
            val strat = dpiStrategies.getStrategy(netId, dom)?.strategy ?: "oob-midsld"
            val dpiRes = backend.probeUrl(
                ProbeRequest(RouteKind.DPI_BYPASS, strategy = strat, url = probe.url, timeoutMs = 4500, readBody = probe.readBody)
            )
            if (dpiRes.ok) {
                scoreMatrix.reward(pkg, ScoreMatrix.ROUTE_DPI, amount = 0.22, latencyMs = dpiRes.latencyMs)
                updateAppRuntime(pkg, RouteKind.DPI_BYPASS, null, strat, true, "DPI ($strat) ok (${dpiRes.latencyMs} ms)")
                log("DPI", "$label: работает DPI $strat (${dpiRes.latencyMs} ms)", pkg)
                return
            } else if (dom.isNotBlank() && (force || SeedRules.isDpiDomain(dom))) {
                val tuned = backend.autoTuneDpi(netId, dom, 443, 3500)
                if (tuned.ok && tuned.bestStrategy.isNotBlank()) {
                    dpiStrategies.save(netId, dom, tuned.bestStrategy, tuned.bestLatencyMs, ok = true)
                    backend.setDpiStrategy(netId, dom, tuned.bestStrategy)
                    _dpiList.value = dpiStrategies.allRecords()
                    scoreMatrix.reward(pkg, ScoreMatrix.ROUTE_DPI, amount = 0.25, latencyMs = tuned.bestLatencyMs)
                    updateAppRuntime(pkg, RouteKind.DPI_BYPASS, null, tuned.bestStrategy, true, "DPI автоподбор: ${tuned.bestStrategy}")
                    log("DPI", "$label: автоподбор $dom → ${tuned.bestStrategy} (${tuned.bestLatencyMs} ms)", pkg)
                    return
                }
            }
            scoreMatrix.penalize(pkg, ScoreMatrix.ROUTE_DPI, dpiRes.error.ifBlank { "dpi-fail" }, 0.25)
        }

        // Step 3: Probe top VPN candidates tailored to this app and network mode.
        val maxAttempts = if (isGeoSensitive || profile == SeedRules.AppProfile.DPI_PREFERRED) 6 else 4
        val tried = mutableSetOf<String>()
        for (attempt in 0 until minOf(maxAttempts, srvs.size)) {
            val candidate = scoreMatrix.bestServer(
                pkg = pkg,
                candidates = srvs,
                whitelistMode = mode == NetworkMode.WHITELIST,
                excludeKeys = tried,
                ignoreCooldown = attempt >= 3,
                preferGeminiTag = preferGeminiTag
            ) ?: break
            tried += candidate.key
            if (!ensureServerLoaded(candidate.key)) {
                scoreMatrix.penalize(pkg, candidate.key, "xray-load-failed", 0.30)
                continue
            }
            // For geo-sensitive apps (Gemini/ChatGPT/Claude/etc.), verify exit country isn't blocked (RU/BY/etc.),
            // because gemini.google.com/app returns HTTP 200 HTML even from RU IPs before failing chat with 1060.
            var exitLoc = ""
            if (isGeoSensitive && (preferGeminiTag || probe.checkGeoBlock)) {
                val traceRes = backend.probeUrl(
                    ProbeRequest(
                        mode = RouteKind.VPN,
                        serverKey = candidate.key,
                        url = "https://1.1.1.1/cdn-cgi/trace",
                        timeoutMs = 5000,
                        readBody = true
                    )
                )
                if (!traceRes.ok) {
                    scoreMatrix.penalize(pkg, candidate.key, traceRes.error.ifBlank { "trace-fail" }, 0.22)
                    continue
                }
                exitLoc = Regex("(?m)^loc=([A-Z]{2})").find(traceRes.bodySnippet)?.groupValues?.get(1).orEmpty()
                if (exitLoc in setOf("RU", "BY", "CN", "IR", "KP", "SY", "CU")) {
                    scoreMatrix.penalize(pkg, candidate.key, "region-block:$exitLoc", 0.45)
                    log("WARN", "$label: ${candidate.label} не подходит по региону ($exitLoc), пробую другой", pkg)
                    continue
                }
            }
            val vpnRes = backend.probeUrl(
                ProbeRequest(
                    mode = RouteKind.VPN,
                    serverKey = candidate.key,
                    url = probe.url,
                    timeoutMs = 6000,
                    readBody = probe.readBody
                )
            )
            if (vpnRes.ok) {
                failedProbeBackoffUntilMs.remove(pkg)
                scoreMatrix.reward(
                    pkg, candidate.key,
                    amount = 0.22,
                    latencyMs = vpnRes.latencyMs,
                    whitelistVerified = mode == NetworkMode.WHITELIST
                )
                val locTag = if (exitLoc.isNotBlank()) " · $exitLoc" else ""
                updateAppRuntime(pkg, RouteKind.VPN, candidate.key, null, true, "${candidate.label} (${vpnRes.latencyMs} ms$locTag)")
                log("SWITCH", "$label → ${candidate.label} (${vpnRes.latencyMs} ms$locTag)", pkg)
                refreshDefaultVpnKey()
                syncTunConfig()
                return
            } else {
                // Prevent burning all 159 VPN servers when a GENERAL app's custom recentDomain
                // doesn't respond to HTTP GET / (e.g. IoT/push socket).
                if (isDynamicProbe) {
                    val refRes = backend.probeUrl(
                        ProbeRequest(
                            mode = RouteKind.VPN,
                            serverKey = candidate.key,
                            url = "https://connectivitycheck.gstatic.com/generate_204",
                            timeoutMs = 4000
                        )
                    )
                    if (refRes.ok) {
                        failedProbeBackoffUntilMs[pkg] = System.currentTimeMillis() + 15 * 60_000L
                        log("INFO", "$label: сервер ${candidate.label} исправен, но домен пробы не отвечает — пауза 15 мин", pkg)
                        return
                    }
                }
                val errReason = when {
                    vpnRes.regionBlocked -> "region-block"
                    mode == NetworkMode.WHITELIST -> "wl-fail"
                    else -> vpnRes.error.ifBlank { "HTTP ${vpnRes.statusCode}" }
                }
                scoreMatrix.penalize(pkg, candidate.key, errReason, amount = if (vpnRes.regionBlocked) 0.40 else 0.22)
            }
        }
        failedProbeBackoffUntilMs[pkg] = System.currentTimeMillis() + 15 * 60_000L
        val fallback = routePlanner.decide(pkg, "", "", 443, "tcp", mode, netId, rule, srvs)
        updateAppRuntime(pkg, fallback.kind, fallback.serverKey.ifBlank { null }, null, false, "Рабочий маршрут не найден")
        log("WARN", "$label: ни один маршрут не прошёл проверку (пауза 15 мин)", pkg)
    }

    /** Manual "Проверить все приложения" action requested by the user. */
    fun scanAllApps() {
        if (!_scanning.compareAndSet(false, true)) return
        scope.launch {
            opMutex.withLock {
                _scanning.value = true
                try {
                    _scanProgress.value = "Определяю режим сети..."
                    detectWhitelistMode(immediate = true)
                    val targets = appStates.value.values
                        .filter {
                            val isSys = appIsSystem[it.packageName] ?: it.isSystem
                            val pkg = it.packageName
                            !isSys || pkg == "com.google.android.apps.bard" || pkg == "com.google.android.youtube"
                        }
                        .filterNot { it.packageName == "com.google.android.gsf" }
                        .sortedByDescending { it.lastActiveMs }
                    targets.forEachIndexed { idx, app ->
                        _scanProgress.value = "${idx + 1}/${targets.size}: ${app.appLabel.ifBlank { app.packageName }}"
                        probeAndOptimizeApp(app.packageName, force = true)
                    }
                    persist()
                    log("INFO", "Полная проверка завершена (${targets.size} приложений)")
                } finally {
                    _scanProgress.value = ""
                    _scanning.value = false
                }
            }
        }
    }

    @Synchronized
    fun updateAppRule(rule: AppRule) {
        _rules.value = _rules.value + (rule.packageName to rule)
        if (rule.mode == AppRuleMode.PIN_SERVER && !rule.pinnedServerKey.isNullOrBlank()) {
            ensureServerLoaded(rule.pinnedServerKey)
        }
        val dec = routePlanner.decide(
            rule.packageName, "", "", 443, "tcp",
            _networkMode.value, _networkId.value, rule, _servers.value
        )
        updateAppRuntime(rule.packageName, dec.kind, dec.serverKey.ifBlank { null }, dec.dpiStrategy.ifBlank { null }, true, "правило: ${rule.mode}")
        log("INFO", "Правило для ${appLabels[rule.packageName] ?: rule.packageName}: ${rule.mode}", rule.packageName)
        persist()
    }

    fun resetAppScores(pkg: String) {
        scoreMatrix.resetApp(pkg)
        log("INFO", "Сброшены оценки для ${appLabels[pkg] ?: pkg}", pkg)
        persist()
    }

    @Synchronized
    fun setModeOverride(override: ModeOverride) {
        _settings.value = _settings.value.copy(modeOverride = override)
        val newMode = whitelistDetector.currentMode(override)
        applyNetworkMode(newMode, "ручное переключение: $override")
        persist()
    }

    @Synchronized
    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val requested = transform(_settings.value)
        if (requested.rootNfqwsEnabled && !_rootAvailable.value) {
            _rootAvailable.value = rootNfqws.isRootAvailable()
            if (!_rootAvailable.value) log("WARN", "Root недоступен")
        }
        _settings.value = requested.copy(rootNfqwsEnabled = requested.rootNfqwsEnabled && _rootAvailable.value)
        syncRootNfqwsForMode(_networkMode.value)
        syncTunConfig()
        persist()
    }

    @Synchronized
    fun addSubscription(name: String, url: String, sendHwid: Boolean): Boolean {
        val cleanUrl = url.trim()
        if (!isSubscriptionUrl(cleanUrl) || _subscriptions.value.any { it.url == cleanUrl }) return false
        val id = UUID.randomUUID().toString().take(8)
        val sub = SubscriptionConfig(id = id, name = name.ifBlank { "Подписка" }, url = cleanUrl, sendHwid = sendHwid)
        _subscriptions.value = _subscriptions.value + sub
        persist()
        scope.launch { refreshSubscription(id) }
        return true
    }

    @Synchronized
    fun importRawContent(name: String, content: String): Boolean {
        val id = "import-${UUID.randomUUID().toString().take(6)}"
        val parsed = SubscriptionParser.parse(content, id)
        if (parsed.servers.isEmpty()) {
            log("ERROR", "Импорт не удался: проверьте формат списка")
            return false
        }
        val sub = SubscriptionConfig(
            id = id,
            name = name.ifBlank { "Импорт" },
            url = "",
            lastUpdatedMs = System.currentTimeMillis(),
            serverCount = parsed.servers.size
        )
        _subscriptions.value = _subscriptions.value + sub
        mergeServersForSub(id, parsed.servers)
        log("INFO", "Импортировано ${parsed.servers.size} серверов")
        persist()
        return true
    }

    @Synchronized
    fun removeSubscription(id: String) {
        _subscriptions.value = _subscriptions.value.filterNot { it.id == id }
        mergeServersForSub(id, emptyList())
        persist()
    }

    @Synchronized
    fun toggleSubscriptionHwid(id: String, enabled: Boolean) {
        _subscriptions.value = _subscriptions.value.map { if (it.id == id) it.copy(sendHwid = enabled) else it }
        persist()
    }

    suspend fun refreshSubscription(id: String): Boolean {
        val sub = synchronized(this) {
            val current = _subscriptions.value.firstOrNull { it.id == id } ?: return false
            if (current.url.isBlank() || id in _refreshing.value) return false
            _refreshing.value += id
            current
        }
        try {
            val result = updater.fetch(sub, defaultVpnKey)
            return applyRefresh(sub, result)
        } finally {
            synchronized(this) { _refreshing.value -= id }
        }
    }

    @Synchronized
    private fun applyRefresh(sub: SubscriptionConfig, result: SubscriptionFetcher.FetchResult): Boolean {
        // A deletion or settings change while the network request was running wins.
        if (sub !in _subscriptions.value) return false
        val id = sub.id
        val now = System.currentTimeMillis()
        if (result.ok) {
            mergeServersForSub(id, result.servers)
            _subscriptions.value = _subscriptions.value.map {
                if (it.id == id) it.copy(
                    lastUpdatedMs = now,
                    lastError = "",
                    serverCount = result.servers.size,
                    uploadBytes = result.uploadBytes,
                    downloadBytes = result.downloadBytes,
                    totalBytes = result.totalBytes,
                    expireEpochSec = result.expireEpochSec
                ) else it
            }
            log("INFO", "Подписка обновлена: ${result.servers.size} серверов")
            persist()
            return true
        } else {
            _subscriptions.value = _subscriptions.value.map {
                if (it.id == id) it.copy(lastError = result.error) else it
            }
            log("ERROR", "Ошибка обновления подписки")
            persist()
            return false
        }
    }

    fun refreshAllSubscriptions() {
        scope.launch {
            _subscriptions.value.filter { it.enabled && it.url.isNotBlank() }.forEach { refreshSubscription(it.id) }
        }
    }

    private fun mergeServersForSub(subId: String, newList: List<ServerEntry>) {
        val previous = _servers.value
        catalog.replace(subId, newList)
        val merged = catalog.routes
        _servers.value = merged
        val keys = merged.mapTo(mutableSetOf()) { it.key }
        for (server in previous) {
            if (server.key in keys) continue
            loadedServerCache.remove(server.key)
            if (backend.isAvailable) backend.removeServer(server.key)
        }
        scoreMatrix.pruneRemovedServers(keys)
        refreshDefaultVpnKey()
        syncTunConfig()
        recomputeAppStates()
    }

    private fun recomputeAppStates() {
        val mode = _networkMode.value
        val netId = _networkId.value
        val srvs = _servers.value
        val rls = _rules.value
        val before = appStates.value
        val next = before.toMutableMap()
        for ((pkg, prev) in next) {
            val dec = routePlanner.decide(pkg, "", "", 443, "tcp", mode, netId, rls[pkg], srvs)
            if (prev.currentRoute != dec.kind || prev.currentServerKey != dec.serverKey.ifBlank { null }) {
                val rec = scoreMatrix.get(pkg, if (dec.kind == RouteKind.VPN) dec.serverKey else dec.kind.name)
                next[pkg] = prev.copy(
                    currentRoute = dec.kind,
                    currentServerKey = dec.serverKey.ifBlank { null },
                    currentDpiStrategy = dec.dpiStrategy.ifBlank { null },
                    score = rec.score
                )
            }
        }
        statistics.reconcile(before, next)
    }

    @Synchronized
    fun ensureServerLoaded(key: String): Boolean {
        if (!backend.isAvailable) return false
        if (key.isBlank()) return false
        if (key in loadedServerCache) return true
        val srv = _servers.value.firstOrNull { it.key == key && it.supported } ?: return false
        val res = backend.upsertServer(key, srv.outboundJson)
        if (res.isFailure) {
            log("ERROR", "Не удалось загрузить конфигурацию сервера")
            return false
        }
        loadedServerCache.add(key)
        return true
    }

    private fun refreshDefaultVpnKey() {
        val srvs = _servers.value
        val wl = _networkMode.value == NetworkMode.WHITELIST
        val best = if (wl) {
            scoreMatrix.bestWhitelistVerifiedServer(srvs)
                ?: scoreMatrix.bestServer(
                    pkg = "com.google.android.apps.bard",
                    candidates = srvs,
                    whitelistMode = true
                )
        } else {
            scoreMatrix.bestServer(
                pkg = "com.google.android.apps.bard",
                candidates = srvs,
                whitelistMode = false
            )
        }
        defaultVpnKey = best?.key.orEmpty()
    }

    private fun syncTunConfig() {
        if (!backend.isAvailable || !vpnRunning.value) return
        val cfg = _settings.value
        if (defaultVpnKey.isNotBlank()) ensureServerLoaded(defaultVpnKey)
        backend.updateTun(
            mode = _networkMode.value,
            networkId = _networkId.value,
            localDns = networkDns ?: cfg.localDns,
            remoteDns = cfg.remoteDns,
            defaultVpnKey = defaultVpnKey,
            splitDns = cfg.splitDnsEnabled,
            hasIpv6 = hasGlobalIpv6
        )
    }

    fun saveDpiStrategy(networkId: String, domain: String, strategy: String, latencyMs: Long) {
        dpiStrategies.save(networkId, domain, strategy, latencyMs, ok = true)
        backend.setDpiStrategy(networkId, domain, strategy)
        scoreMatrix.clearDpiCooldown()
        _dpiList.value = dpiStrategies.allRecords()
        persist()
    }

    private fun updateAppRuntime(
        pkg: String,
        route: RouteKind,
        serverKey: String?,
        dpiStrategy: String?,
        healthOk: Boolean,
        reason: String
    ) {
        val rec = scoreMatrix.get(pkg, if (route == RouteKind.VPN && serverKey != null) serverKey else route.name)
        statistics.modify(pkg) { prev ->
            (prev ?: AppRuntimeState(packageName = pkg, appLabel = appLabels[pkg] ?: pkg,
                isSystem = appIsSystem[pkg] ?: false)).copy(
                currentRoute = route, currentServerKey = serverKey, currentDpiStrategy = dpiStrategy,
                score = rec.score, latencyMs = rec.avgLatencyMs, healthOk = healthOk,
                lastReason = reason, lastActiveMs = System.currentTimeMillis()
            )
        }
    }

    fun prepareDefaultServer(): String {
        refreshDefaultVpnKey()
        return defaultVpnKey.takeIf { ensureServerLoaded(it) }.orEmpty()
    }

    fun getDefaultVpnKey(): String = defaultVpnKey

    fun clearLogs() = diagnostics.clear()

    @Suppress("UNUSED_PARAMETER")
    fun log(level: String, message: String, pkg: String = "") = diagnostics.record(level, message)

    @Synchronized
    fun persist() {
        try {
            store.save(
                PersistedState(
                subscriptions = _subscriptions.value,
                servers = catalog.entries,
                rules = _rules.value,
                scores = scoreMatrix.snapshot(),
                dpiStrategies = dpiStrategies.snapshot(),
                settings = _settings.value
            )
            )
        } catch (_: java.io.IOException) {
            storageIssue.value = "Не удалось сохранить данные. Проверьте свободное место."
            log("ERROR", storageIssue.value)
        }
    }

    private fun extractHost(url: String): String {
        return try {
            java.net.URI(url).host.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }
}
