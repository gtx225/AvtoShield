package ru.avtoshield.vpn.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.AvtoShieldApp
import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppSettings
import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.vpn.AvtoShieldVpnService

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AvtoShieldApp
    val brain = app.brain

    val vpnRunning = brain.vpnRunning
    val networkMode = brain.networkMode
    val networkLabel = brain.networkLabel
    val networkId = brain.networkId
    val rootAvailable = brain.rootAvailable
    val scanning = brain.scanning
    val scanProgress = brain.scanProgress
    val wlCheckStatus = brain.wlCheckStatus
    val appStates = brain.appStates
    val servers = brain.servers
    val subscriptions = brain.subscriptions
    val rules = brain.rules
    val settings = brain.settings
    val logs = brain.logs
    val dpiList = brain.dpiList

    fun startVpn() {
        app.startForegroundService(
            Intent(app, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_START)
        )
    }

    fun stopVpn() {
        app.startService(
            Intent(app, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_STOP)
        )
    }

    fun reportNotLoading() {
        brain.reportAppNotLoading()
    }

    fun scanAllApps() = brain.scanAllApps()

    fun refreshInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
            app.refreshInstalledApps()
        }
    }

    fun checkWhitelistNow() {
        viewModelScope.launch(Dispatchers.IO) {
            brain.detectWhitelistMode(immediate = true)
        }
    }

    fun probeSingleApp(pkg: String) {
        viewModelScope.launch(Dispatchers.IO) {
            brain.probeAndOptimizeApp(pkg, force = true)
            brain.persist()
        }
    }

    fun setModeOverride(override: ModeOverride) = brain.setModeOverride(override)

    fun updateAppRule(rule: AppRule) = brain.updateAppRule(rule)

    fun resetAppScores(pkg: String) = brain.resetAppScores(pkg)

    fun addSubscription(name: String, url: String, sendHwid: Boolean) =
        brain.addSubscription(name, url, sendHwid)

    fun importRaw(name: String, content: String) = brain.importRawContent(name, content)

    fun removeSubscription(id: String) = brain.removeSubscription(id)

    fun toggleSubscriptionHwid(id: String, enabled: Boolean) =
        brain.toggleSubscriptionHwid(id, enabled)

    fun refreshAllSubscriptions() = brain.refreshAllSubscriptions()

    fun updateSettings(transform: (AppSettings) -> AppSettings) = brain.updateSettings(transform)

    fun clearLogs() = brain.clearLogs()

    fun autoTuneDomain(domain: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val netId = brain.networkId.value
            brain.log("DPI", "Ручной автоподбор для $domain...")
            val res = brain.backend.autoTuneDpi(netId, domain, 443, 3500)
            if (res.ok && res.bestStrategy.isNotBlank()) {
                brain.saveDpiStrategy(netId, domain, res.bestStrategy, res.bestLatencyMs)
                brain.log("DPI", "Готово: $domain → ${res.bestStrategy} (${res.bestLatencyMs} ms)")
            } else {
                brain.log("WARN", "Не удалось подобрать DPI-стратегию для $domain")
            }
        }
    }
}
