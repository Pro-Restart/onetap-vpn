package com.onetapvpn.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.onetapvpn.profiles.CatalogProfile
import java.util.UUID

@Composable
internal fun SelectedServerCard(
    entry: CatalogProfile?, profiles: List<CatalogProfile>, category: ProfileCategory?, latency: LatencyResult?,
    enabled: Boolean, onOpen: () -> Unit, onHelp: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onOpen, enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
        border = BorderStroke(1.dp, if (entry == null) PanelEdge else colors.primary.copy(alpha = 0.4f))
    ) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(entry?.let { catalogDisplayName(it, profiles) } ?: "Сервер не выбран",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (entry != null) Text("⌄", style = MaterialTheme.typography.titleLarge, color = colors.primary)
            }
            if (entry != null) {
                ServerCardDetails(category, freeTurnModeLabel(entry), latency, onHelp)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerCardDetails(category: ProfileCategory?, mode: String?, latency: LatencyResult?, onHelp: () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        category?.let { ProtocolBadge(it, onClick = onHelp, title = mode ?: it.title) }
        Box(Modifier.heightIn(min = 40.dp), contentAlignment = Alignment.CenterStart) { LatencyLabel(latency) }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ServerSelectionSheet(
    profiles: List<CatalogProfile>, selectedId: UUID?, latencies: Map<UUID, LatencyResult>,
    enabled: Boolean, measuring: Boolean, onRefreshLatency: () -> Unit,
    onSelect: (UUID) -> Unit, onClearCatalog: (() -> Unit)?, onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var help by remember { mutableStateOf<ProfileCategory?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surface) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.72f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item {
                Text("Серверы", style = MaterialTheme.typography.titleLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !measuring && profiles.isNotEmpty(), onClick = onRefreshLatency) {
                        Text(if (measuring) "Измеряем задержку…" else "Обновить задержку")
                    }
                    if (onClearCatalog != null) {
                        TextButton(onClick = onClearCatalog) { Text("Очистить профили", color = colors.error) }
                    }
                }
            }
            items(profiles, key = { it.id }) { entry ->
                val isSelected = entry.id == selectedId
                val category = remember(entry) { profileCategory(entry) }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = if (isSelected) colors.primaryContainer else PanelInset
                ) {
                    Row(
                        Modifier.padding(end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            Modifier.weight(1f)
                                .semantics { selected = isSelected }
                                .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Выбрать сервер") {
                                    onSelect(entry.id)
                                }
                                .heightIn(min = 52.dp)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StatusDot(if (isSelected) colors.primary else colors.outline)
                            Column {
                                Text(catalogDisplayName(entry, profiles), style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                LatencyLabel(latencies[entry.id], maxLines = 1)
                            }
                        }
                        val mode = freeTurnModeLabel(entry)
                        ProtocolBadge(category, onClick = { help = category },
                            modifier = Modifier.widthIn(max = if (mode == FAST_WIREGUARD_LABEL) 200.dp else 160.dp),
                            title = mode ?: category.title)
                    }
                }
            }
        }
        help?.let { ProtocolHelpCard(it, onDismiss = { help = null }) }
    }
}

@Composable
private fun ProtocolBadge(
    category: ProfileCategory,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = category.title
) {
    val accent = protocolColor(category)
    AssistChip(
        onClick = onClick,
        modifier = modifier,
        label = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = { Text("ⓘ", color = accent) },
        colors = AssistChipDefaults.assistChipColors(labelColor = accent, containerColor = accent.copy(alpha = 0.08f))
    )
}

@Composable
private fun LatencyLabel(result: LatencyResult?, maxLines: Int = Int.MAX_VALUE) {
    val colors = MaterialTheme.colorScheme
    val (label, color) = when (result) {
        is LatencyResult.Measured -> "${result.millis} мс" to when {
            result.millis < 100 -> StatusGreen
            result.millis < 250 -> StatusAmber
            else -> colors.error
        }
        LatencyResult.AfterConnection -> "Доступно после подключения" to colors.onSurfaceVariant
        LatencyResult.Unavailable -> "Недоступно" to colors.onSurfaceVariant
        null -> "Задержка не измерена" to colors.onSurfaceVariant
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (result is LatencyResult.Measured) StatusDot(color)
        Text(label, color = color, style = MaterialTheme.typography.labelMedium,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ProtocolHelpCard(category: ProfileCategory, onDismiss: () -> Unit) {
    val accent = protocolColor(category)
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, accent.copy(alpha = 0.55f))
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Surface(shape = CircleShape, color = accent.copy(alpha = 0.14f), contentColor = accent) {
                    Text(category.title, modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.titleLarge)
                }
                Text(category.description, style = MaterialTheme.typography.bodyLarge)
                Button(
                    onClick = onDismiss, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accent, contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Text("Понятно")
                }
            }
        }
    }
}

@Composable
private fun protocolColor(category: ProfileCategory): Color = when (category) {
    ProfileCategory.WIREGUARD, ProfileCategory.HYSTERIA2 -> StatusGreen
    ProfileCategory.BYPASS, ProfileCategory.VLESS -> MaterialTheme.colorScheme.tertiary
    else -> MaterialTheme.colorScheme.primary
}
