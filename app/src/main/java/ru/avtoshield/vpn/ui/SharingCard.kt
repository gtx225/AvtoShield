package ru.avtoshield.vpn.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.ui.theme.*

@Composable
fun SharingCard(vm: MainViewModel) {
    val context = LocalContext.current
    val info by vm.sharing.collectAsState()
    val running by vm.vpnRunning.collectAsState()
    val settings by vm.settings.collectAsState()
    var slot by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var showCode by remember(info.address) { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val profile = info.profiles.getOrNull(slot)
        if (uri != null && profile != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(profile.toByteArray()) } }.isSuccess
            }
            notice = if (ok) "Профиль сохранён. Передайте его только своему устройству." else "Ошибка записи профиля"
        }
    }
    val active = info.address.isNotBlank()
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = SurfaceDark)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Раздача VPN", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                Switch(active, { vm.toggleShare(it) }, enabled = running)
            }
            Text("Включите VPN с сервером и точку доступа Wi-Fi. Подключайте только свои устройства.", fontSize = 13.sp, color = TextSecondary)
            OutlinedButton(onClick = {
                runCatching { context.startActivity(Intent("android.settings.TETHER_SETTINGS")) }
                    .onFailure { context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
            }) { Text("Настроить точку доступа") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Умная точка доступа", Modifier.weight(1f))
                Switch(settings.smartSharing, { v -> vm.updateSettings { it.copy(smartSharing = v) } }, enabled = !active)
            }
            Text(if (settings.smartSharing) "WireGuard · отдельный туннель и выбор сервера для каждого гостя."
                else "Обычный HTTP-прокси. Вводится в настройках сети гостя.", color = TextSecondary, fontSize = 13.sp)
            if (info.error.isNotBlank()) Text(info.error, color = Amber)
            if (active && info.profiles.isNotEmpty()) {
                Text("Шлюз  " + info.address, color = Emerald)
                Text("Сохраните файл для каждого устройства и импортируйте в WireGuard один раз. Подключитесь к этой Wi-Fi сети и включите туннель. Если адрес шлюза изменится, обновите Endpoint.", fontSize = 13.sp)
                Button({ showCode = true }, Modifier.fillMaxWidth()) { Text("QR-код для телефона") }
                if (showCode) PairingCode(info.profiles.first()) { showCode = false }
                listOf("Android", "Computer").forEachIndexed { index, name ->
                    OutlinedButton(onClick = {
                        slot = index
                        save.launch("Shield-$name.conf")
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text((if (index == 0) "Телефон" else "Ноутбук") + "  ·  " + volume(info.totals.getOrNull(index) ?: 0L) + "  ↓")
                    }
                }
                Text("Файл содержит приватный ключ. Удалите копию после импорта.", fontSize = 12.sp, color = Amber)
                if (notice.isNotBlank()) Text(notice)
            } else if (active) {
                Text("HTTP-прокси   ${info.address}:8181", color = Emerald)
                Text("Логин  shield   ·   ${info.password}")
                Text("Только для приложений с поддержкой прокси. UDP не передаётся.", fontSize = 13.sp)
            }
            if (!active && settings.guestSeeds.isNotEmpty()) {
                if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false },
                    title = { Text("Отключить старые профили?") },
                    text = { Text("После сброса нужно будет заново подключить гостей. Пароль прокси тоже изменится.") },
                    confirmButton = { TextButton({ vm.updateSettings { it.copy(guestSeeds = emptyList()) }; confirmReset = false }) { Text("Сбросить", color = Rose) } },
                    dismissButton = { TextButton({ confirmReset = false }) { Text("Отмена") } })
                TextButton(onClick = { confirmReset = true }) {
                    Text("Отозвать гостевые профили", color = Rose)
                }
            }
        }
    }
}
