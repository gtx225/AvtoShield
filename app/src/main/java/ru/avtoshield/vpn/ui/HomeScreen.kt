package ru.avtoshield.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.ui.theme.Amber
import ru.avtoshield.vpn.ui.theme.AmberSoft
import ru.avtoshield.vpn.ui.theme.BorderDark
import ru.avtoshield.vpn.ui.theme.Emerald
import ru.avtoshield.vpn.ui.theme.EmeraldSoft
import ru.avtoshield.vpn.ui.theme.Indigo
import ru.avtoshield.vpn.ui.theme.IndigoSoft
import ru.avtoshield.vpn.ui.theme.Rose
import ru.avtoshield.vpn.ui.theme.SurfaceDark
import ru.avtoshield.vpn.ui.theme.SurfaceVariantDark
import ru.avtoshield.vpn.ui.theme.TextPrimary
import ru.avtoshield.vpn.ui.theme.TextSecondary

@Composable
fun HomeScreen(
    vm: MainViewModel,
    onToggleVpn: () -> Unit,
    onOpenSubscriptions: () -> Unit
) {
    val running by vm.vpnRunning.collectAsState()
    val mode by vm.networkMode.collectAsState()
    val netLabel by vm.networkLabel.collectAsState()
    val rootAvailable by vm.rootAvailable.collectAsState()
    val scanning by vm.scanning.collectAsState()
    val scanProgress by vm.scanProgress.collectAsState()
    val wlCheckStatus by vm.wlCheckStatus.collectAsState()
    val appStates by vm.appStates.collectAsState()
    val servers by vm.servers.collectAsState()
    val subs by vm.subscriptions.collectAsState()
    val settings by vm.settings.collectAsState()

    val directCount = appStates.values.count { it.currentRoute == RouteKind.DIRECT }
    val dpiCount = appStates.values.count { it.currentRoute == RouteKind.DPI_BYPASS }
    val vpnCount = appStates.values.count { it.currentRoute == RouteKind.VPN }

    val mainColor by animateColorAsState(
        targetValue = when {
            !running -> SurfaceVariantDark
            mode == NetworkMode.WHITELIST -> Amber
            else -> Emerald
        },
        label = "powerColor"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("АвтоЩит", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Text(
                    if (running) "Защита активна" else "Нажми, чтобы включить",
                    fontSize = 13.sp,
                    color = TextSecondary,
                    maxLines = 1
                )
            }
            Spacer(Modifier.width(8.dp))
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (mode == NetworkMode.WHITELIST) AmberSoft else EmeraldSoft,
                border = BorderStroke(1.dp, if (mode == NetworkMode.WHITELIST) Amber else Emerald)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        if (mode == NetworkMode.WHITELIST) Icons.Rounded.WarningAmber else Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = if (mode == NetworkMode.WHITELIST) Amber else Emerald,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (mode == NetworkMode.WHITELIST) "Режим WL" else "Обычная сеть",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        color = if (mode == NetworkMode.WHITELIST) Amber else Emerald
                    )
                }
            }
        }

        Spacer(Modifier.height(28.dp))

        // Big Power Shield Button
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(196.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(mainColor.copy(alpha = 0.25f), Color.Transparent)
                    )
                )
        ) {
            Surface(
                modifier = Modifier
                    .size(152.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onToggleVpn),
                shape = CircleShape,
                color = if (running) mainColor.copy(alpha = 0.16f) else SurfaceDark,
                border = BorderStroke(2.5.dp, if (running) mainColor else BorderDark)
            ) {
                Column(
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        if (running) Icons.Rounded.Shield else Icons.Rounded.PowerSettingsNew,
                        contentDescription = null,
                        tint = if (running) mainColor else TextSecondary,
                        modifier = Modifier.size(48.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (running) "ВКЛЮЧЁН" else "ВКЛЮЧИТЬ",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = if (running) mainColor else TextPrimary
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "$netLabel · Серверов: ${servers.count { it.supported }} · DPI: ${
                when {
                    mode == NetworkMode.WHITELIST -> "пауза (БС)"
                    settings.rootNfqwsEnabled && rootAvailable -> "nfqws"
                    else -> "авто"
                }
            }",
            fontSize = 12.sp,
            color = TextSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )

        // Onboarding banner if no subscriptions added yet
        if (subs.isEmpty()) {
            Spacer(Modifier.height(18.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = IndigoSoft),
                border = BorderStroke(1.dp, Indigo)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = Indigo)
                        Spacer(Modifier.width(8.dp))
                        Text("Добавь подписку", fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = TextPrimary)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Вставь ссылку Happ/Xray JSON, base64 или одиночную ссылку.",
                        fontSize = 13.sp,
                        color = TextSecondary
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onOpenSubscriptions,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Indigo)
                    ) {
                        Text("Добавить подписку", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        Spacer(Modifier.height(22.dp))

        // Route summary cards
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatCard(Modifier.weight(1f), "Напрямую", "$directCount", Emerald)
            StatCard(Modifier.weight(1f), "TLS-тюнинг", "$dpiCount", Amber)
            StatCard(Modifier.weight(1f), "Через VPN", "$vpnCount", Indigo)
        }

        Spacer(Modifier.height(16.dp))

        // Mode override selector
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(1.dp, BorderDark)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Режим WL (БС)", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    "В «Авто» приложение само определяет режим WL, ставит TLS-адаптацию на паузу и переводит нужные приложения на рабочие WL-серверы.",
                    fontSize = 12.sp,
                    color = TextSecondary
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val options = listOf(
                        ModeOverride.AUTO to "Авто",
                        ModeOverride.FORCE_NORMAL to "Обычный",
                        ModeOverride.FORCE_WHITELIST to "БС"
                    )
                    options.forEach { (ov, label) ->
                        FilterChip(
                            selected = settings.modeOverride == ov,
                            onClick = { vm.setModeOverride(ov) },
                            label = {
                                Text(
                                    label,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center
                                )
                            },
                            modifier = Modifier.weight(if (ov == ModeOverride.FORCE_NORMAL) 1.35f else 0.85f),
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = if (ov == ModeOverride.FORCE_WHITELIST) AmberSoft else EmeraldSoft,
                                selectedLabelColor = if (ov == ModeOverride.FORCE_WHITELIST) Amber else Emerald
                            )
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Manual "Проверить все приложения" & "Не грузит" actions
        Button(
            onClick = { vm.scanAllApps() },
            enabled = !scanning,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Emerald)
        ) {
            Icon(Icons.Rounded.NetworkCheck, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(
                if (scanning) "Проверка..." else "Проверить все приложения",
                fontWeight = FontWeight.Bold
            )
        }

        if (scanning) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = Emerald,
                trackColor = SurfaceVariantDark
            )
            if (scanProgress.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(scanProgress, fontSize = 12.sp, color = TextSecondary)
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = { vm.reportNotLoading() },
                modifier = Modifier.weight(0.88f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                border = BorderStroke(1.dp, Rose)
            ) {
                Text("Не грузит", color = Rose, maxLines = 1, softWrap = false, fontSize = 13.sp)
            }
            OutlinedButton(
                onClick = { vm.checkWhitelistNow() },
                modifier = Modifier.weight(1.12f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                border = BorderStroke(1.dp, BorderDark)
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Проверить БС", color = TextPrimary, maxLines = 1, softWrap = false, fontSize = 13.sp)
            }
        }
        if (wlCheckStatus.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                wlCheckStatus,
                fontSize = 12.sp,
                color = if (wlCheckStatus.startsWith("⚠")) Amber else TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun StatCard(modifier: Modifier, title: String, value: String, accent: Color) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, BorderDark)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(value, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = accent)
            Text(title, fontSize = 12.sp, color = TextSecondary)
        }
    }
}
