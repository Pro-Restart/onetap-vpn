package com.onetapvpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.onetapvpn.routing.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun RouteRulesList(
    target: RouteTarget,
    sites: SiteBypassSettings,
    update: ((AppBypassSettings) -> AppBypassSettings) -> Unit
) {
    var input by remember(target) { mutableStateOf("") }
    var error by remember(target) { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val domains = when (target) {
        RouteTarget.DIRECT -> sites.directDomains
        else -> sites.domainTargets.filterValues { it == target }.keys
    }
    val categories = RoscomRuleSets.categories.filter {
        it !in sites.disabledCategories && sites.categoryTarget(it) == target &&
            (sites.automatic || it !in RoscomRuleSets.direct || it in sites.categoryTargets)
    }
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            val title = when (target) {
                RouteTarget.DIRECT -> "Напрямую (Direct)"
                RouteTarget.PROXY -> "Через VPN (Proxy)"
                RouteTarget.BLOCK -> "Блок (Block)"
            }
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text("Редактировать правила", style = MaterialTheme.typography.titleMedium)
            Text("Доменные правила и DNS применяются в подключениях с поддержкой этих настроек.")
            if (target == RouteTarget.DIRECT) {
                RoutingSwitch("Автоматически пускать сайты РФ и их CDN напрямую", sites.automatic) { enabled ->
                    update { it.copy(sites = it.sites.copy(automatic = enabled)) }
                }
                TextButton(onClick = { advanced = !advanced }) {
                    Text(if (advanced) "Свернуть настройки" else "Расширенные настройки (для продвинутых)")
                }
            }
        }
        if (target == RouteTarget.DIRECT && advanced) item { AdvancedRoutingControls(sites, update) }
        item {
            OutlinedTextField(input, { input = it; error = false }, Modifier.fillMaxWidth(),
                label = { Text("Домен или URL") }, singleLine = true, isError = error,
                supportingText = { if (error) Text("Введите домен, например example.com") })
            Button(onClick = {
                if (sites.setDomain(input, target) == null) error = true
                else {
                    val value = input
                    update { it.copy(sites = it.sites.setDomain(value, target) ?: it.sites) }
                    input = ""
                }
            }, enabled = input.isNotBlank()) { Text("Добавить") }
            if (categories.isNotEmpty()) Text("Категории", style = MaterialTheme.typography.titleMedium)
        }
        items(categories, key = { "category:$it" }) { name ->
            RuleRow(name, target,
                onMove = { picked -> update { it.copy(sites = it.sites.setCategory(name, picked)) } },
                onDelete = { update { it.copy(sites = it.sites.copy(disabledCategories = it.sites.disabledCategories + name)) } })
        }
        if (domains.isNotEmpty()) item { Text("Домены", style = MaterialTheme.typography.titleMedium) }
        items(domains.sorted(), key = { "domain:$it" }) { name ->
            RuleRow(name, target,
                onMove = { picked -> update { it.copy(sites = it.sites.setDomain(name, picked) ?: it.sites) } },
                onDelete = { update { it.copy(sites = it.sites.removeDomain(name)) } })
        }
        if (target == RouteTarget.DIRECT && sites.disabledDomains.isNotEmpty()) {
            item { Text("Отключённые домены", style = MaterialTheme.typography.titleMedium) }
            items(sites.disabledDomains.sorted(), key = { "disabled:$it" }) { domain ->
                TextButton(onClick = { update { it.copy(sites = it.sites.withBaseDomain(domain, true)) } }) {
                    Text("Восстановить $domain")
                }
            }
        }
    }
}

@Composable
private fun RuleRow(name: String, current: RouteTarget, onMove: (RouteTarget) -> Unit, onDelete: () -> Unit) {
    var open by remember(name) { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.medium, color = PanelInset) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f))
            Box {
                TextButton(onClick = { open = true }) { Text("Действия") }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    RouteTarget.entries.filterNot { it == current }.forEach { target ->
                        val label = when (target) {
                            RouteTarget.DIRECT -> "Напрямую"
                            RouteTarget.PROXY -> "Через VPN"
                            RouteTarget.BLOCK -> "Блок"
                        }
                        DropdownMenuItem(text = { Text("Перенести: $label") }, onClick = { open = false; onMove(target) })
                    }
                    DropdownMenuItem(text = { Text("Удалить") }, onClick = { open = false; onDelete() })
                }
            }
        }
    }
}

@Composable
private fun AdvancedRoutingControls(sites: SiteBypassSettings, update: ((AppBypassSettings) -> AppBypassSettings) -> Unit) {
    val context = LocalContext.current
    val options = sites.routing
    val state by RoscomRuleCache.status.collectAsState()
    fun save(transform: (RoutingOptions) -> RoutingOptions) {
        update { it.copy(sites = it.sites.copy(routing = transform(it.sites.routing))) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (source in RuleSource.entries) {
            val current = options.source(source)
            var draft by remember(source, current) { mutableStateOf(current) }
            var invalid by remember(source, current) { mutableStateOf(false) }
            val status = state[source]
            Text(source.title, style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(draft, { draft = it; invalid = false }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(if (source == RuleSource.GEOSITE) "URL папки MRS" else "URL файла MRS") }, isError = invalid,
                supportingText = { if (invalid) Text("Укажите URL HTTPS") })
            val date = status?.updatedAt?.takeIf { it > 0 }?.let {
                SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(it))
            } ?: "—"
            Text("Последнее обновление: $date")
            Text(if (status == null || status.valid == 0) "Кэш не проверен или отсутствует"
                else "Контрольная сумма кэша: ${status.valid} из ${status.total}")
            Row {
                TextButton(onClick = {
                    val changed = options.withSource(source, draft)
                    if (changed == null) invalid = true
                    else {
                        save { it.withSource(source, draft) ?: it }
                        RoscomRuleCache.refresh(context, changed, source)
                    }
                }, enabled = draft != current) { Text("Сохранить") }
                TextButton(onClick = { RoscomRuleCache.refresh(context, options, source) },
                    enabled = status?.refreshing != true) { Text("↻ Обновить") }
            }
        }
        RoutingSwitch("Fake DNS", options.fakeDns) { checked -> save { it.copy(fakeDns = checked) } }
        Text("Стратегия доменов", style = MaterialTheme.typography.titleMedium)
        OptionMenu(options.strategy, DomainStrategy.entries) { strategy -> save { it.copy(strategy = strategy) } }
        DnsEditor("Удалённый DNS", false, options, ::save)
        DnsEditor("Локальный DNS", true, options, ::save)
        OutlinedButton(onClick = {
            update { it.copy(sites = SiteBypassSettings()) }
            RoscomRuleCache.refresh(context, RoutingOptions())
        }) { Text("Сбросить конфигурацию маршрутизации") }
    }
}

@Composable
private fun DnsEditor(label: String, local: Boolean, options: RoutingOptions, save: ((RoutingOptions) -> RoutingOptions) -> Unit) {
    val current = if (local) options.localDns else options.remoteDns
    val currentType = if (local) options.localType else options.remoteType
    var type by remember(currentType) { mutableStateOf(currentType) }
    var input by remember(current) { mutableStateOf(current) }
    var invalid by remember(current) { mutableStateOf(false) }
    Text(label, style = MaterialTheme.typography.titleMedium)
    OptionMenu(type, DnsType.entries) { type = it; invalid = false }
    OutlinedTextField(input, { input = it; invalid = false }, Modifier.fillMaxWidth(), singleLine = true, isError = invalid,
        label = { Text(if (type == DnsType.DoH) "URL HTTPS" else "IPv4") },
        supportingText = { if (invalid) Text("Проверьте адрес DNS") })
    TextButton(onClick = {
        val value = input
        if (options.withDns(local, type, value) == null) invalid = true
        else save { it.withDns(local, type, value) ?: it }
    }, enabled = input != current || type != currentType) { Text("Сохранить DNS") }
}

@Composable
private fun <T : Enum<T>> OptionMenu(value: T, options: List<T>, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text(value.name) }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(option.name) }, onClick = { open = false; onSelect(option) })
            }
        }
    }
}

@Composable
private fun RoutingSwitch(label: String, checked: Boolean, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = update),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null)
    }
}
