package com.spentia.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.spentia.app.ui.dashboard.MonthTotal
import com.spentia.app.ui.util.formatCents

/**
 * Barras de gasto por semana del mes, dibujadas con Canvas
 * (sin librerías externas de gráficas).
 */
@Composable
fun WeeklyBarChart(
    totalsCents: List<Long>,
    labels: List<String>,
    modifier: Modifier = Modifier
) {
    if (totalsCents.isEmpty()) return
    val barColor = MaterialTheme.colorScheme.primary
    val max = totalsCents.max().coerceAtLeast(1)

    Column(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
        ) {
            val barWidth = size.width / (totalsCents.size * 2f)
            totalsCents.forEachIndexed { i, cents ->
                val ratio = cents.toFloat() / max
                val barHeight = (size.height * 0.9f) * ratio.coerceAtLeast(0.02f)
                val x = barWidth / 2 + i * (barWidth * 2)
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(x, size.height - barHeight),
                    size = Size(barWidth, barHeight),
                    cornerRadius = CornerRadius(8f, 8f)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            labels.forEach { label ->
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Evolución mensual: barras de los últimos N meses, clicables
 * (cada barra navega al mes correspondiente).
 */
@Composable
fun MonthlyBarChart(
    months: List<MonthTotal>,
    selectedOffset: Long,
    onSelect: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    if (months.isEmpty()) return
    val max = months.maxOf { it.totalCents }.coerceAtLeast(1)
    val barColor = MaterialTheme.colorScheme.primary
    val selectedColor = MaterialTheme.colorScheme.tertiary

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(140.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        months.forEach { month ->
            val selected = month.offset == selectedOffset
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onSelect(month.offset) }
                    .padding(top = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom
            ) {
                Text(
                    formatCents(month.totalCents),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) selectedColor
                        else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp)
                        .height(
                            (100 * (month.totalCents.toFloat() / max)
                                .coerceAtLeast(0.02f)).dp
                        )
                        .clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp))
                        .background(
                            if (selected) selectedColor
                            else barColor.copy(alpha = if (month.totalCents > 0) 1f else 0.3f)
                        )
                )
                Text(
                    month.label.replaceFirstChar { it.uppercaseChar() },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) selectedColor
                        else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

data class DonutSlice(
    val color: Color,
    val valueCents: Long,
    val label: String
)

/**
 * Donut de distribución por categoría con leyenda.
 */
@Composable
fun CategoryDonut(
    slices: List<DonutSlice>,
    centerLabel: String,
    modifier: Modifier = Modifier
) {
    val total = slices.sumOf { it.valueCents }
    if (total <= 0) return

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Box(
            modifier = Modifier.size(120.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
                var startAngle = -90f
                slices.forEach { slice ->
                    val sweep = (slice.valueCents.toFloat() / total) * 360f
                    drawArc(
                        color = slice.color,
                        startAngle = startAngle,
                        sweepAngle = sweep,
                        useCenter = false,
                        style = Stroke(width = 28f)
                    )
                    startAngle += sweep
                }
            }
            Text(centerLabel, style = MaterialTheme.typography.titleSmall)
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            slices.forEach { slice ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(slice.color)
                    )
                    Text(
                        "${slice.label} — ${formatCents(slice.valueCents)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}
