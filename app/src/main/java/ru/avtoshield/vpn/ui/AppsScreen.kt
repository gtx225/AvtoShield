package ru.avtoshield.vpn.ui

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.AppRuntimeState
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.ui.theme.Amber
import ru.avtoshield.vpn.ui.theme.AmberSoft
import ru.avtoshield.vpn.ui.theme.BgDark
import ru.avtoshield.vpn.ui.theme.BorderDark
import ru.avtoshield.vpn.ui.theme.Emerald
import ru.avtoshield.vpn.ui.theme.EmeraldSoft
import ru.avtoshield.vpn.ui.theme.Indigo
import ru.avtoshield.vpn.ui.theme.IndigoSoft
import ru.avtoshield.vpn.ui.theme.Rose
import ru.avtoshield.vpn.ui.theme.RoseSoft
import ru.avtoshield.vpn.ui.theme.SurfaceDark
import ru.avtoshield.vpn.ui.theme.TextPrimary
import ru.avtoshield.vpn.ui.theme.TextSecondary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(vm: MainViewModel, initialRoute: RouteKind? = null) {
    val settings by vm.settings.collectAsState()
    val appStates by vm.appStates.collectAsState()
    val rules by vm.rules.collectAsState()
    val servers by vm.servers.collectAsState()

    var query by remember { mutableStateOf("") }
    val startingFilter = when (initialRoute) {
            RouteKind.VPN -> "VPN"
            RouteKind.DPI_BYPASS -> "DPI"
            RouteKind.DIRECT -> "DIRECT"
            else -> "ALL"
    }
    var filter by androidx.compose.runtime.saveable.rememberSaveable(initialRoute) {
        mutableStateOf(startingFilter)
    }
    var hideSystem by androidx.compose.runtime.saveable.rememberSaveable(initialRoute) { mutableStateOf(initialRoute == null) }
    val help = remember { mutableStateOf(false) }
    var followUp by remember { mutableStateOf<String?>(null) }
    androidx.compose.runtime.LaunchedEffect(help.value) { if (!help.value) followUp = null }
    var editingApp by remember { mutableStateOf<AppRuntimeState?>(null) }
    val context = LocalContext.current

    val serverByKey = remember(servers) { servers.associateBy { it.key } }

    val filtered = remember(appStates, query, filter, hideSystem, rules) {
        appStates.values
            .filter { !hideSystem || !it.isSystem }
            .filter {
                query.isBlank() ||
                    it.appLabel.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
            }
            .filter {
                when (filter) {
                    "VPN" -> it.currentRoute == RouteKind.VPN
                    "DPI" -> it.currentRoute == RouteKind.DPI_BYPASS
                    "DIRECT" -> it.currentRoute == RouteKind.DIRECT
                    "BAD" -> !it.healthOk
                    "RULES" -> rules.containsKey(it.packageName) && rules[it.packageName]?.mode != AppRuleMode.AUTO
                    else -> true
                }
            }
            .sortedWith(compareByDescending<AppRuntimeState> { it.lastActiveMs }.thenBy { it.appLabel.lowercase() })
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        val hints = when {
            followUp != null -> listOfNotNull(followUp)
            appStates.isEmpty() -> listOf("Нажми «Обновить», чтобы я загрузил список приложений.")
            filtered.isEmpty() -> listOf("Совпадений нет. Нажми «Показать все приложения» и попробуй снова.")
            query.isNotBlank() -> listOf("Нашёл нужное приложение? Нажми на него, чтобы выбрать маршрут.",
                "Открой строку приложения. Я объясню, что делает каждый режим.")
            filter != "ALL" -> listOf("Нажми на приложение, чтобы изменить его маршрут. «Все» снимет фильтр.",
                "Здесь только часть списка. Чтобы вернуться к остальным, нажми «Все».")
            else -> listOf(
                "Нажми на приложение, и я помогу выбрать маршрут.",
                "Ищешь приложение? Введи название в строку поиска.",
                "Хочешь видеть только свои правила? Выбери «С правилом».",
                "Нажми «Через VPN», чтобы увидеть приложения с этим маршрутом.",
                "Если приложение не загружается, открой его карточку и нажми «Проверить».",
                "Чтобы найти системную службу, отключи фильтр «Без системных»."
            )
        }
        GuardianHelp("Приложения (${filtered.size})", hints, settings.festiveHat, help)

        OutlinedTextField(
            value = query,
            onValueChange = { followUp = null; query = it },
            placeholder = { Text("Поиск по названию или пакету") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                "ALL" to "Все",
                "VPN" to "Через VPN",
                "DPI" to "TLS",
                "DIRECT" to "Напрямую",
                "RULES" to "С правилом",
                "BAD" to "Проблемы"
            ).sortedByDescending { it.first == startingFilter }.forEach { (id, label) ->
                FilterChip(selected = filter == id, onClick = { followUp = null; filter = id }, label = { Text(label) })
            }
            FilterChip(
                selected = hideSystem,
                onClick = { followUp = null; hideSystem = !hideSystem },
                label = { Text("Без системных") }
            )
        }

        Spacer(Modifier.height(8.dp))

        if (appStates.size in 1..19) {
            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                border = BorderStroke(1.dp, Amber),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "Доступно приложений: ${appStates.size}",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Amber
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Если список неполный, проверьте доступ к установленным приложениям в настройках телефона.",
                        fontSize = 11.sp,
                        color = TextSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.refreshInstalledApps() }) {
                            Text("Обновить")
                        }
                        Button(
                            onClick = {
                                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                    .setData(Uri.fromParts("package", context.packageName, null))
                                context.startActivity(intent)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Amber)
                        ) {
                            Text("Открыть настройки", color = BgDark)
                        }
                    }
                }
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (filtered.isEmpty()) {
                item {
                    Text(
                        if (appStates.isEmpty()) "Список приложений пока пуст."
                        else "Ничего не найдено. Измените запрос или фильтры.",
                        color = TextSecondary
                    )
                    OutlinedButton(onClick = {
                        if (appStates.isEmpty()) vm.refreshInstalledApps()
                        else { query = ""; filter = "ALL"; hideSystem = false }
                    }) { Text(if (appStates.isEmpty()) "Обновить" else "Показать все приложения") }
                }
            }
            items(filtered, key = { it.packageName }) { app ->
                val rule = rules[app.packageName]
                val serverLabel = app.currentServerKey?.let { serverByKey[it]?.label }
                AppRowCard(
                    app = app,
                    rule = rule,
                    serverLabel = serverLabel,
                    onClick = { editingApp = app }
                )
            }
        }
    }

    editingApp?.let { target ->
        val sheetHelp = remember { mutableStateOf(help.value) }
        androidx.compose.runtime.LaunchedEffect(target.packageName) {
            help.value = false
            followUp = null
        }
        fun finish(message: String) {
            if (sheetHelp.value) {
                followUp = message
                help.value = true
            }
            editingApp = null
        }
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { editingApp = null },
            sheetState = sheetState,
            containerColor = SurfaceDark
        ) {
            AppRuleSheet(
                app = target,
                help = sheetHelp,
                hat = settings.festiveHat,
                currentRule = rules[target.packageName] ?: AppRule(target.packageName),
                servers = servers.filter { it.supported },
                onSave = { updated ->
                    vm.updateAppRule(updated)
                    finish(if (updated.mode == AppRuleMode.BLOCK)
                        "Выбрана блокировка. Чтобы вернуть доступ, выбери «Авто» и сохрани правило."
                    else "Теперь открой приложение заново. Если связи нет, вернись в карточку и нажми «Проверить».")
                },
                onProbeNow = {
                    vm.probeSingleApp(target.packageName)
                    finish("Посмотри на задержку в строке приложения. Для замера нужен включённый VPN.")
                },
                onResetScores = {
                    vm.resetAppScores(target.packageName)
                    finish("Чтобы заново оценить маршруты, открой карточку и нажми «Проверить».")
                }
            )
        }
    }
}

@Composable
private fun AppRowCard(
    app: AppRuntimeState,
    rule: AppRule?,
    serverLabel: String?,
    onClick: () -> Unit
) {
    val (badgeText, badgeColor, badgeBg) = when (app.currentRoute) {
        RouteKind.DIRECT -> Triple("Напрямую", Emerald, EmeraldSoft)
        RouteKind.DPI_BYPASS -> Triple("TLS ${app.currentDpiStrategy ?: ""}".trim(), Amber, AmberSoft)
        RouteKind.VPN -> Triple(serverLabel ?: "VPN", Indigo, IndigoSoft)
        RouteKind.BLOCK -> Triple("Блок", Rose, RoseSoft)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, if (!app.healthOk) Rose else BorderDark)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val pm = LocalContext.current.packageManager
            val icon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, app.packageName) {
                value = withContext(Dispatchers.IO) {
                    runCatching { pm.getApplicationIcon(app.packageName).toBitmap(108,108).asImageBitmap() }.getOrNull()
                }
            }
            icon?.let { Image(it, null, Modifier.size(36.dp)) } ?: Spacer(Modifier.size(36.dp))
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    app.appLabel.ifBlank { app.packageName },
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    app.packageName,
                    fontSize = 11.sp,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (rule != null && rule.mode != AppRuleMode.AUTO) {
                    Text(
                        "Правило: ${ruleLabel(rule.mode)}",
                        fontSize = 11.sp,
                        color = Amber
                    )
                }
                if (app.lastReason.isBlank() && (rule == null || rule.mode == AppRuleMode.AUTO)) {
                    Text("Автовыбор по сети и сервису", fontSize = 11.sp, color = TextSecondary)
                }
                if (app.lastReason.isNotBlank()) {
                    Text(app.lastReason, fontSize = 11.sp, color = TextSecondary, maxLines = 1)
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.widthIn(max = 112.dp), horizontalAlignment = Alignment.End) {
                Surface(shape = RoundedCornerShape(8.dp), color = badgeBg) {
                    Text(
                        badgeText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = badgeColor,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    if (app.latencyMs > 0) "${app.latencyMs} мс" else "Нет замера",
                    fontSize = 11.sp,
                    color = TextSecondary
                )
            }
        }
    }
}

@Composable
private fun AppRuleSheet(
    app: AppRuntimeState,
    help: androidx.compose.runtime.MutableState<Boolean>,
    hat: Boolean,
    currentRule: AppRule,
    servers: List<ServerEntry>,
    onSave: (AppRule) -> Unit,
    onProbeNow: () -> Unit,
    onResetScores: () -> Unit
) {
    var picked by remember { mutableStateOf(false) }
    var selectedMode by remember { mutableStateOf(currentRule.mode) }
    var pinnedKey by remember { mutableStateOf(currentRule.pinnedServerKey) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 10.dp)
    ) {
        val validPin = servers.any { it.key == pinnedKey }
        val step = when {
            selectedMode == AppRuleMode.PIN_SERVER && servers.isEmpty() ->
                listOf("Сначала добавь серверы в «Настройки → Подписки». Затем вернись сюда.")
            selectedMode == AppRuleMode.PIN_SERVER && !validPin ->
                listOf("Выбери сервер в списке ниже. Если он отключится, я подожду его восстановления.",
                    "Нажми на нужный сервер ниже. После этого сможешь сохранить правило.")
            !picked && selectedMode == AppRuleMode.AUTO -> listOf(
                "Для обычной работы оставь «Авто». Если нужен только VPN, нажми «Авто-VPN».",
                "Хочешь закрепить один адрес? Выбери «Свой сервер». Для автоматического выбора оставь «Авто».",
                "Я сам подберу маршрут в режиме «Авто». Для подключения без VPN выбери «Напрямую».")
            else -> ruleHints(selectedMode)
        }
        GuardianHelp(app.appLabel.ifBlank { app.packageName }, step, hat, help)
        Text(app.packageName, fontSize = 12.sp, color = TextSecondary)
        if (app.recentDomains.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Домены: ${app.recentDomains.joinToString(", ")}",
                fontSize = 11.sp,
                color = TextSecondary,
                maxLines = 2
            )
        }

        Spacer(Modifier.height(14.dp))
        Text("Режим маршрутизации", fontWeight = FontWeight.SemiBold, color = TextPrimary)
        Spacer(Modifier.height(8.dp))

        val modes = AppRuleMode.entries
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            modes.chunked(2).forEach { rowModes ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    rowModes.forEach { m ->
                        FilterChip(
                            selected = selectedMode == m,
                            onClick = { picked = true; selectedMode = m },
                            label = { Text(ruleLabel(m), maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        if (selectedMode == AppRuleMode.PIN_SERVER) {
            Spacer(Modifier.height(10.dp))
            Text("Выбери сервер:", fontSize = 12.sp, color = TextSecondary)
            Spacer(Modifier.height(6.dp))
            LazyColumn(modifier = Modifier.height(160.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(servers, key = { it.key }) { s ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { pinnedKey = s.key },
                        shape = RoundedCornerShape(8.dp),
                        color = if (pinnedKey == s.key) IndigoSoft else Color.Transparent,
                        border = BorderStroke(1.dp, if (pinnedKey == s.key) Indigo else BorderDark)
                    ) {
                        Text(
                            s.label,
                            fontSize = 13.sp,
                            color = TextPrimary,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onProbeNow, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Проверить")
            }
            OutlinedButton(onClick = onResetScores, modifier = Modifier.weight(1f)) {
                Text("Сброс баллов")
            }
        }
        Spacer(Modifier.height(8.dp))
        Button(
            enabled = selectedMode != AppRuleMode.PIN_SERVER || validPin,
            onClick = { onSave(currentRule.copy(mode = selectedMode, pinnedServerKey = pinnedKey)) },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = Emerald)
        ) {
            Text("Сохранить правило", fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(18.dp))
    }
}

private fun ruleLabel(mode: AppRuleMode): String = when (mode) {
    AppRuleMode.AUTO -> "Авто (умный)"
    AppRuleMode.FORCE_DIRECT -> "Напрямую"
    AppRuleMode.FORCE_DPI -> "TLS-тюнинг"
    AppRuleMode.FORCE_VPN_AUTO -> "Авто-VPN"
    AppRuleMode.PIN_SERVER -> "Свой сервер"
    AppRuleMode.BLOCK -> "Блокировать"
}

private fun ruleHints(mode: AppRuleMode): List<String> {
    val choices = when (mode) {
        AppRuleMode.AUTO -> listOf("Я сам подберу маршрут по сети и сервису.", "Маршрут смогу менять автоматически.")
        AppRuleMode.FORCE_DIRECT -> listOf("Приложение будет выходить в интернет напрямую.", "Этот режим оставляет приложение без VPN.")
        AppRuleMode.FORCE_DPI -> listOf("Попробую настроить TLS. При белых списках выберу другой маршрут.", "В обычной сети применю TLS-тюнинг.")
        AppRuleMode.FORCE_VPN_AUTO -> listOf("Буду выбирать только VPN. Без рабочего сервера связи не будет.", "Если сервер откажет, поищу другой VPN.")
        AppRuleMode.PIN_SERVER -> listOf("Буду использовать только отмеченный сервер.", "При сбое выбранного сервера дождусь его восстановления.")
        AppRuleMode.BLOCK -> listOf("Пока АвтоЩит включён, я закрою приложению доступ к сети.", "В этом режиме я блокирую подключения приложения.")
    }
    return choices.map { "$it Нажми «Сохранить правило»." }
}
