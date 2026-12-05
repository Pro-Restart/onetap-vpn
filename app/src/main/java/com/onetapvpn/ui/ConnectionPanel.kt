package com.onetapvpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.onetapvpn.engine.SessionPhase

@Composable
internal fun ConnectionPanel(
    phase: SessionPhase,
    status: String,
    activeName: String?,
    canDisconnect: Boolean,
    enabled: Boolean,
    traffic: TrafficDisplay?,
    compact: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val inProgress = phase in setOf(SessionPhase.CONNECTING, SessionPhase.DISCONNECTING, SessionPhase.RECONNECTING)
    val color by animateColorAsState(
        when (phase) {
            SessionPhase.CONNECTED -> StatusGreen
            SessionPhase.ERROR -> colors.error
            SessionPhase.IDLE -> colors.primary
            else -> colors.tertiary
        }, label = "connectionAccent"
    )
    val label = when (phase) {
        SessionPhase.CONNECTING -> "Подключение..."
        SessionPhase.DISCONNECTING -> "Отключение..."
        else -> if (canDisconnect) "Отключиться" else "Подключиться"
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.surface,
        border = BorderStroke(1.dp, color.copy(alpha = 0.26f))
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(listOf(color.copy(alpha = 0.13f), Color.Transparent)))
                .padding(horizontal = 12.dp, vertical = if (compact) 10.dp else 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp)
        ) {
            Surface(shape = CircleShape, color = color.copy(alpha = 0.10f)) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(if (phase == SessionPhase.IDLE) colors.onSurfaceVariant else color)
                    Text(status, style = MaterialTheme.typography.labelLarge)
                }
            }
            activeName?.let {
                Text(it, modifier = Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val diameter = if (compact) 160.dp else 172.dp
            val buttonColor = if (enabled) color else colors.onSurfaceVariant
            Box(contentAlignment = Alignment.Center) {
                Surface(
                    onClick = onClick,
                    enabled = enabled,
                    modifier = Modifier.size(diameter),
                    shape = CircleShape,
                    color = buttonColor.copy(alpha = 0.13f),
                    contentColor = if (enabled) colors.onSurface else colors.onSurfaceVariant,
                    border = BorderStroke(1.dp, buttonColor.copy(alpha = 0.7f))
                ) {
                    Box(
                        Modifier.background(Brush.radialGradient(listOf(buttonColor.copy(alpha = 0.22f), Color.Transparent))),
                        contentAlignment = Alignment.Center
                    ) {
                        if (inProgress) {
                            CircularProgressIndicator(Modifier.fillMaxSize().padding(4.dp), color = color, strokeWidth = 2.dp)
                        }
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            PowerMark(buttonColor)
                            Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
            if (canDisconnect) TrafficPanel(traffic)
        }
    }
}

@Composable
internal fun StatusDot(color: Color) {
    Box(Modifier.size(7.dp).background(color, CircleShape))
}

@Composable
private fun PowerMark(color: Color) {
    Canvas(Modifier.size(39.dp)) {
        val stroke = 2.5.dp.toPx()
        val inset = size.minDimension * 0.13f
        drawArc(
            color, startAngle = -45f, sweepAngle = 270f, useCenter = false,
            topLeft = Offset(inset, inset), size = Size(size.width - 2 * inset, size.height - 2 * inset),
            style = Stroke(stroke, cap = StrokeCap.Round)
        )
        drawLine(color, Offset(center.x, inset / 2f), Offset(center.x, center.y), stroke, StrokeCap.Round)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrafficPanel(traffic: TrafficDisplay?) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
        color = PanelInset, border = BorderStroke(1.dp, PanelEdge)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (traffic == null) {
                Text("Статистика трафика недоступна", style = MaterialTheme.typography.bodyMedium)
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Rate("Загрузка", "↓ ${traffic.down} КБ/с", colors.primary)
                    Rate("Отдача", "↑ ${traffic.up} КБ/с", colors.tertiary)
                }
                HorizontalDivider(color = PanelEdge)
                Text("${(traffic.received + traffic.sent) / 1000} КБ за сессию · оценка приложения",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Rate(label: String, value: String, color: Color) {
    Column {
        Text(value, style = MaterialTheme.typography.titleMedium, color = color)
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
