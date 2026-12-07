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
import com.onetapvpn.routing.RouteTarget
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
                Text("Правила маршрутизации", style = MaterialTheme.typography.titleLarge)
                Text("Выбранные приложения и российские сайты открываются напрямую без VPN, если подключение поддерживает такой обход.",
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            val routeTabs = listOf("Приложения", "Напрямую", "Через VPN", "Блок")
            ScrollableTabRow(selectedTabIndex = tab, edgePadding = 8.dp) {
                routeTabs.forEachIndexed { index, title ->
                    Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title) })
                }
            }
            if (tab > 0) {
                RouteRulesList(RouteTarget.entries[tab - 1], settings.sites, update)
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
