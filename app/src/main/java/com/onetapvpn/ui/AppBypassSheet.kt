package com.onetapvpn.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.onetapvpn.routing.AppBypassRepository
import com.onetapvpn.routing.AppBypassSettings
import com.onetapvpn.routing.RussianAppDetector
import com.onetapvpn.routing.RussianSiteRoutes
import com.onetapvpn.routing.normalizeBypassDomain
import java.text.Collator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class BypassApp(val info: ApplicationInfo, val label: String) {
    val packageName: String get() = info.packageName
}

internal fun loadBypassApps(context: Context, repository: AppBypassRepository): List<BypassApp> {
    val pm = context.packageManager
    return repository.packages().map { BypassApp(it, it.loadLabel(pm).toString()) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppBypassSheet(
    apps: List<BypassApp>,
    settings: AppBypassSettings,
    update: ((AppBypassSettings) -> AppBypassSettings) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var tab by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf("") }
    val filtered = remember(apps, settings, search) {
        val collator = Collator.getInstance()
        apps.filter { it.label.contains(search.trim(), true) || it.packageName.contains(search.trim(), true) }
            .sortedWith(compareByDescending<BypassApp> { settings.isExcluded(it.packageName) }
                .thenComparator { a, b -> collator.compare(a.label, b.label) }.thenBy { it.packageName })
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surface) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text("Обход РФ", style = MaterialTheme.typography.titleLarge)
                Text("Выбранные приложения и российские сайты открываются напрямую без VPN, если подключение поддерживает такой обход.",
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Приложения") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Сайты") })
            }
            if (tab == 1) {
                SiteBypassList(settings, update)
            } else {
                LazyColumn(
                    Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        Row(
                            Modifier.fillMaxWidth().toggleable(settings.autoBypassRussianApps, role = Role.Switch) { checked ->
                                update { it.copy(autoBypassRussianApps = checked) }
                            }.padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Автоматически пускать РФ-приложения мимо VPN", Modifier.weight(1f))
                            Switch(checked = settings.autoBypassRussianApps, onCheckedChange = null)
                        }
                        TextButton(onClick = { update { AppBypassSettings(sites = it.sites) } }) { Text("Сбросить к автовыбору") }
                        OutlinedTextField(
                            value = search, onValueChange = { search = it },
                            label = { Text("Название приложения или пакет") }, modifier = Modifier.fillMaxWidth(), singleLine = true
                        )
                    }
                    if (filtered.isEmpty()) item { Text("Приложения не найдены", color = colors.onSurfaceVariant) }
                    items(filtered, key = { it.packageName }) { app ->
                        val selected = settings.isExcluded(app.packageName)
                        Surface(shape = MaterialTheme.shapes.medium, color = PanelInset) {
                            Row(
                                Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox) { checked ->
                                    update { it.withExclusion(app.packageName, checked) }
                                }.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                AppIcon(app)
                                Column(Modifier.weight(1f)) {
                                    Text(app.label, style = MaterialTheme.typography.titleSmall)
                                    Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                    if (RussianAppDetector.matches(app.packageName)) {
                                        Text("Авто · РФ", style = MaterialTheme.typography.labelSmall, color = colors.primary)
                                    }
                                }
                                Checkbox(selected, onCheckedChange = null)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SiteBypassList(
    settings: AppBypassSettings,
    update: ((AppBypassSettings) -> AppBypassSettings) -> Unit
) {
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    val sites = settings.sites
    LazyColumn(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().toggleable(sites.automatic, role = Role.Switch) { checked ->
                    update { it.copy(sites = it.sites.copy(automatic = checked)) }
                }.padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Автоматически пускать сайты РФ и их CDN напрямую", Modifier.weight(1f))
                Switch(sites.automatic, onCheckedChange = null)
            }
            Text("Правила по доменам доступны для подключений с поддержкой маршрутизации сайтов. Для подключений с IP-маршрутами автоподбор использует встроенный список подсетей.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                value = input, onValueChange = { input = it; invalid = false },
                modifier = Modifier.fillMaxWidth(), singleLine = true, isError = invalid,
                label = { Text("Ваш домен или URL") },
                supportingText = { if (invalid) Text("Введите домен, например example.com") }
            )
            Button(onClick = {
                val domain = normalizeBypassDomain(input)
                if (domain == null) invalid = true
                else {
                    update { it.copy(sites = it.sites.withDomain(domain) ?: it.sites) }
                    input = ""
                }
            }, enabled = input.isNotBlank()) { Text("Добавить") }
            if (sites.customDomains.isNotEmpty()) {
                Text("Ваши домены", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
            }
        }
        items(sites.customDomains.sorted(), key = { "custom:$it" }) { domain ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(domain, Modifier.weight(1f))
                TextButton(onClick = { update { it.copy(sites = it.sites.withoutDomain(domain)) } }) { Text("Удалить") }
            }
        }
        item { Text("Базовые домены РФ и CDN", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp)) }
        items(RussianSiteRoutes.domains, key = { "base:$it" }) { domain ->
            val checked = sites.automatic && domain !in sites.disabledDomains
            Row(
                Modifier.fillMaxWidth().toggleable(checked, enabled = sites.automatic, role = Role.Checkbox) { enabled ->
                    update { it.copy(sites = it.sites.withBaseDomain(domain, enabled)) }
                },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(checked, onCheckedChange = null, enabled = sites.automatic)
                Text(if (domain == "xn--p1ai") ".рф" else domain, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun AppIcon(app: BypassApp) {
    val pm = LocalContext.current.packageManager
    val icon by produceState<ImageBitmap?>(null, app.info) {
        value = withContext(Dispatchers.IO) {
            runCatching { app.info.loadIcon(pm).toBitmap(72, 72).asImageBitmap() }.getOrNull()
        }
    }
    icon?.let { Image(it, contentDescription = null, modifier = Modifier.size(36.dp)) }
        ?: Spacer(Modifier.size(36.dp))
}
