package ru.avtoshield.vpn.vpn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VpnState(val title: String, val active: Boolean = false) {
    OFF("VPN выключен"), STARTING("Подключение…"), ONLINE("VPN включён", true),
    RECOVERING("Жду сеть…", true), SEARCHING("Поиск сервера…", true),
    STOPPING("Отключение…"), ERROR("Ошибка подключения")
}

class ConnectionState {
    private val current = MutableStateFlow(VpnState.OFF)
    val state = current.asStateFlow()
    private val active = MutableStateFlow(false)
    val running = active.asStateFlow()
    @Synchronized fun set(value: VpnState) {
        active.value = value.active
        current.value = value
    }
}

internal fun nextCheckMs(stable: Int): Long = when (stable) {
    0 -> 30_000L
    1 -> 90_000L
    2 -> 180_000L
    else -> 300_000L
}
