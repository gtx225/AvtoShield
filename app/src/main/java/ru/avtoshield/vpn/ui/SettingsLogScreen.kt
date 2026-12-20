package ru.avtoshield.vpn.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.BuildConfig
import ru.avtoshield.vpn.ui.theme.Amber
import ru.avtoshield.vpn.ui.theme.BorderDark
import ru.avtoshield.vpn.ui.theme.Emerald
import ru.avtoshield.vpn.ui.theme.Indigo
import ru.avtoshield.vpn.ui.theme.Rose
import ru.avtoshield.vpn.ui.theme.SurfaceDark
import ru.avtoshield.vpn.ui.theme.TextPrimary
import ru.avtoshield.vpn.ui.theme.TextSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsLogScreen(vm: MainViewModel) {
    val subs by vm.subscriptions.collectAsState()
    val settings by vm.settings.collectAsState()
    val rootAvailable by vm.rootAvailable.collectAsState()
    val logs by vm.logs.collectAsState()
    val context = LocalContext.current

    var section by remember { mutableIntStateOf(0) }
    var subName by remember { mutableStateOf("") }
    var subUrl by remember { mutableStateOf("") }
    var sendHwid by remember { mutableStateOf(true) }
    var importText by remember { mutableStateOf("") }
    var showImport by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text("Настройки и лог", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = section == 0, onClick = { section = 0 }, label = { Text("Подписки") })
            FilterChip(selected = section == 1, onClick = { section = 1 }, label = { Text("Система") })
            FilterChip(selected = section == 2, onClick = { section = 2 }, label = { Text("Лог (${logs.size})") })
        }

        Spacer(Modifier.height(10.dp))

        when (section) {
            0 -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("Добавить подписку", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = subName,
                                onValueChange = { subName = it },
                                label = { Text("Название (необязательно)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(6.dp))
                            OutlinedTextField(
                                value = subUrl,
                                onValueChange = { subUrl = it },
                                label = { Text("Ссылка Happ JSON / base64 / vless://") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Отправлять x-hwid", fontSize = 13.sp, color = TextPrimary)
                                Switch(checked = sendHwid, onCheckedChange = { sendHwid = it })
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = {
                                        if (subUrl.isNotBlank()) {
                                            vm.addSubscription(subName, subUrl, sendHwid)
                                            subName = ""
                                            subUrl = ""
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.buttonColors(containerColor = Emerald)
                                ) {
                                    Text("Добавить")
                                }
                                OutlinedButton(onClick = { showImport = !showImport }) {
                                    Text("Импорт")
                                }
                            }
                            if (showImport) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = importText,
                                    onValueChange = { importText = it },
                                    label = { Text("Вставь JSON или vless:// / base64") },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(100.dp)
                                )
                                Spacer(Modifier.height(6.dp))
                                Button(
                                    onClick = {
                                        if (importText.isNotBlank()) {
                                            vm.importRaw("Импорт", importText)
                                            importText = ""
                                            showImport = false
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Импортировать список")
                                }
                            }
                        }
                    }
                }

                if (subs.isNotEmpty()) {
                    item {
                        OutlinedButton(
                            onClick = { vm.refreshAllSubscriptions() },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Обновить все подписки")
                        }
                    }
                }

                items(subs, key = { it.id }) { s ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, if (s.lastError.isNotBlank()) Rose else BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(s.name, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                                    Text("Серверов: ${s.serverCount} · x-hwid: ${if (s.sendHwid) "вкл" else "выкл"}", fontSize = 11.sp, color = TextSecondary)
                                    if (s.downloadBytes > 0) {
                                        val gb = s.downloadBytes / (1024.0 * 1024.0 * 1024.0)
                                        Text("Трафик: ${"%.1f".format(gb)} ГБ", fontSize = 11.sp, color = TextSecondary)
                                    }
                                    if (s.lastError.isNotBlank()) {
                                        Text("Ошибка: ${s.lastError}", fontSize = 11.sp, color = Rose)
                                    }
                                }
                                Switch(checked = s.sendHwid, onCheckedChange = { vm.toggleSubscriptionHwid(s.id, it) })
                                IconButton(onClick = { vm.removeSubscription(s.id) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Удалить", tint = Rose)
                                }
                            }
                        }
                    }
                }
            }

            1 -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("TLS-адаптация и Root (nfqws)", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (rootAvailable) "Root (su) обнаружен — можно включить внешний бинарник nfqws для TCP и UDP."
                                else "Root не найден — работает встроенная userspace TLS-адаптация по доменам.",
                                fontSize = 12.sp,
                                color = if (rootAvailable) Emerald else TextSecondary
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Режим ядра nfqws", color = TextPrimary)
                                Switch(
                                    checked = settings.rootNfqwsEnabled,
                                    enabled = rootAvailable,
                                    onCheckedChange = { en -> vm.updateSettings { it.copy(rootNfqwsEnabled = en) } }
                                )
                            }
                            if (rootAvailable) {
                                OutlinedTextField(
                                    value = settings.nfqwsBinaryPath,
                                    onValueChange = { p -> vm.updateSettings { it.copy(nfqwsBinaryPath = p) } },
                                    label = { Text("Путь к nfqws") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(6.dp))
                                OutlinedTextField(
                                    value = settings.nfqwsExtraPortsUdp,
                                    onValueChange = { p -> vm.updateSettings { it.copy(nfqwsExtraPortsUdp = p) } },
                                    label = { Text("UDP-порты (игры/Discord)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("Сеть и DNS", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Умный Split-DNS (RU локально, зарубеж через VPN)", fontSize = 13.sp, color = TextPrimary, modifier = Modifier.weight(1f))
                                Switch(
                                    checked = settings.splitDnsEnabled,
                                    onCheckedChange = { v -> vm.updateSettings { it.copy(splitDnsEnabled = v) } }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Автозапуск после перезагрузки", fontSize = 13.sp, color = TextPrimary)
                                Switch(
                                    checked = settings.autoStartOnBoot,
                                    onCheckedChange = { v -> vm.updateSettings { it.copy(autoStartOnBoot = v) } }
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Локальные сети (10/8, 172.16/12, 192.168/16) и Tailscale (100.64/10) всегда идут напрямую.",
                                fontSize = 11.sp,
                                color = TextSecondary
                            )
                        }
                    }
                }
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("О приложении", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "АвтоЩит v${BuildConfig.VERSION_NAME}",
                                fontSize = 13.sp,
                                color = TextPrimary
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Сборка ${BuildConfig.BUILD_TYPE} · MIT License · Без зашитых подписок и ключей",
                                fontSize = 11.sp,
                                color = TextSecondary
                            )
                            Spacer(Modifier.height(8.dp))
                            val repoUrl = "https://github.com/gtx225/AvtoShield"
                            Text(
                                text = "GitHub: github.com/gtx225/AvtoShield",
                                fontSize = 13.sp,
                                color = Indigo,
                                textDecoration = TextDecoration.Underline,
                                modifier = Modifier.clickable {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(repoUrl)))
                                }
                            )
                        }
                    }
                }
            }

            2 -> Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Журнал мозга", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                    OutlinedButton(onClick = { vm.clearLogs() }) {
                        Text("Очистить")
                    }
                }
                Spacer(Modifier.height(8.dp))
                val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(logs, key = { idx, it -> "${idx}-${it.ts}" }) { _, entry ->
                        val color = when (entry.level) {
                            "ERROR" -> Rose
                            "WARN" -> Amber
                            "SWITCH" -> Indigo
                            "WL" -> Amber
                            "DPI" -> Emerald
                            else -> TextSecondary
                        }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                            border = BorderStroke(1.dp, BorderDark),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Row(modifier = Modifier.padding(8.dp)) {
                                Text(
                                    "${fmt.format(Date(entry.ts))} [${entry.level}] ",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = color
                                )
                                Text(
                                    entry.message,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = TextPrimary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
