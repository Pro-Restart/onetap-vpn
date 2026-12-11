package com.onetapvpn.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import java.util.UUID

internal data class ServerPickerEntry(val id: UUID, val name: String, val mode: String?)

@Composable
internal fun ServerPickerContent(
    profiles: List<ServerPickerEntry>?,
    activeId: UUID?,
    onDismiss: () -> Unit,
    onSelect: (UUID) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val height = LocalConfiguration.current.screenHeightDp.dp * 0.70f
    Surface(color = colors.surface, shape = MaterialTheme.shapes.extraLarge, border = BorderStroke(1.dp, PanelEdge)) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = height),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Text("Выберите сервер", style = MaterialTheme.typography.titleLarge)
            }
            when {
                profiles == null -> item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text("Загрузка профилей…", color = colors.onSurfaceVariant)
                    }
                }
                profiles.isEmpty() -> item {
                    Text("Доступных профилей нет", color = colors.onSurfaceVariant)
                }
                else -> items(profiles, key = { it.id }) { (id, name, mode) ->
                    val active = id == activeId
                    Surface(
                        onClick = { onSelect(id) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = if (active) colors.primaryContainer else PanelInset,
                        border = BorderStroke(1.dp, if (active) colors.primary.copy(alpha = 0.45f) else PanelEdge)
                    ) {
                        Row(
                            Modifier.heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            StatusDot(if (active) StatusGreen else colors.outline)
                            Column {
                                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                mode?.takeUnless { it == name }?.let {
                                    Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (active) Text("Активен", color = StatusGreen, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("Закрыть") }
                }
            }
        }
    }
}
