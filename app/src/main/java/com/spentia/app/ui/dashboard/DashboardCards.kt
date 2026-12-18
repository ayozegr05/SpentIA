package com.spentia.app.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.ui.util.CategoryColors
import com.spentia.app.ui.theme.ExpenseRed
import com.spentia.app.ui.theme.IncomeGreen
import com.spentia.app.data.money.ConvertedTotals
import com.spentia.app.ui.util.formatCents
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale


@Composable
internal fun SummaryCard(
    totalCents: Long,
    count: Int,
    deltaPercent: Float?,
    incomeCents: Long,
    monthTotals: ConvertedTotals = ConvertedTotals.EMPTY,
    incomeTotals: ConvertedTotals = ConvertedTotals.EMPTY,
    deltaEstimated: Boolean = false
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Gasto del mes (neto)", style = MaterialTheme.typography.titleMedium)
            Text(
                monthTotals.display { formatCents(it) },
                style = MaterialTheme.typography.displayMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text("$count movimientos", style = MaterialTheme.typography.bodyMedium)
            if (incomeCents > 0) {
                val max = maxOf(incomeCents, totalCents).toFloat()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CompareBar(
                        "Ingresos", incomeCents, max, IncomeGreen,
                        incomeTotals.display { formatCents(it) }
                    )
                    CompareBar(
                        "Gastos", totalCents, max, ExpenseRed,
                        monthTotals.display { formatCents(it) }
                    )
                }
                val balance = incomeCents - totalCents
                Text(
                    "Balance: ${if (balance >= 0) "+" else "−"}${formatCents(kotlin.math.abs(balance))}",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (balance >= 0)
                        IncomeGreen
                    else
                        ExpenseRed
                )
            }
            deltaPercent?.let { delta ->
                val sign = if (delta >= 0) "+" else ""
                val color = if (delta > 0)
                    MaterialTheme.colorScheme.error
                else
                    MaterialTheme.colorScheme.tertiary
                Text(
                    String.format(
                        Locale("es", "ES"),
                        "%s%s%.0f%% vs mes anterior",
                        if (deltaEstimated) "≈ " else "", sign, delta
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = color
                )
            }
        }
    }
}


@Composable
private fun CompareBar(
    label: String,
    cents: Long,
    max: Float,
    color: Color,
    amountLabel: String = formatCents(cents)
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(56.dp)
        )
        LinearProgressIndicator(
            progress = { (cents / max).coerceIn(0f, 1f) },
            modifier = Modifier
                .weight(1f)
                .height(8.dp),
            color = color,
            trackColor = MaterialTheme.colorScheme.surfaceVariant
        )
        Spacer(Modifier.width(8.dp))
        Text(amountLabel, style = MaterialTheme.typography.bodySmall)
    }
}


@Composable
internal fun ChartCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}


/**
 * Ranking de comercios: inicial con color de categoría + barra de peso.
 * La inicial se sustituirá por el icono del comercio cuando lo haya.
 */
@Composable
internal fun MerchantList(items: List<MerchantTotal>, onSelect: (String) -> Unit) {
    if (items.isEmpty()) return
    var showAll by remember { mutableStateOf(false) }
    val max = items.maxOf { it.totalCents }.coerceAtLeast(1)
    val visible = if (showAll) items else items.take(5)
    run {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            visible.forEach { m ->
                val color = CategoryColors.parse(m.colorHex)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onSelect(m.merchant) }
                        .padding(vertical = 6.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(color.copy(alpha = 0.22f))
                    ) {
                        Text(
                            m.merchant.firstOrNull { it.isLetterOrDigit() }
                                ?.uppercase() ?: "?",
                            style = MaterialTheme.typography.titleMedium,
                            color = color
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                m.merchant,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                formatCents(m.totalCents),
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (m.count == 1) "1 movimiento" else "${m.count} movimientos",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(96.dp)
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(m.totalCents.toFloat() / max)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(color)
                                )
                            }
                        }
                    }
                }
            }
            if (items.size > 5) {
                TextButton(
                    onClick = { showAll = !showAll },
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(if (showAll) "Ver menos ▴" else "Ver todos (${items.size}) ▾")
                }
            }
        }
    }
}


@Composable
internal fun BudgetRow(cat: CategoryTotal) {
    val ratio = cat.spentRatio ?: return
    val overBudget = ratio > 1f
    val color = if (overBudget)
        MaterialTheme.colorScheme.error
    else
        CategoryColors.parse(cat.colorHex)

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(cat.name)
            Text(
                "${cat.totals.display { formatCents(it) }} / ${formatCents(cat.budgetCents!!)}",
                style = MaterialTheme.typography.titleSmall,
                color = if (overBudget) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface
            )
        }
        LinearProgressIndicator(
            progress = { ratio.coerceAtMost(1f) },
            modifier = Modifier.fillMaxWidth(),
            color = color
        )
    }
}


internal val shortDate = DateTimeFormatter.ofPattern("d MMM", Locale("es", "ES"))


/** Acceso al resumen anual con el adelanto del año en curso. */
@Composable
internal fun AnnualTeaserCard(
    year: Int,
    spentCents: Long,
    incomeCents: Long,
    onClick: () -> Unit
) {
    val saved = incomeCents - spentCents
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        listOf(Color(0xFF3949AB), Color(0xFF7B1FA2))
                    )
                )
                .padding(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Resumen $year",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    AnnualTeaserCell("Gastado", formatCents(spentCents), Color.White)
                    AnnualTeaserCell("Ingresado", formatCents(incomeCents), Color(0xFFA5D6A7))
                    AnnualTeaserCell(
                        if (saved >= 0) "Ahorro" else "Déficit",
                        formatCents(kotlin.math.abs(saved)),
                        if (saved >= 0) Color(0xFFA5D6A7) else Color(0xFFFFAB91)
                    )
                }
            }
        }
    }
}


@Composable
private fun AnnualTeaserCell(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = Color(0xFFE8EAF6))
        Text(
            value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = color
        )
    }
}


/** Tarjeta del viaje en curso: total acumulado y días restantes. */
@Composable
internal fun ActiveTripCard(
    trip: TripEntity,
    totalCents: Long,
    count: Int,
    onClick: () -> Unit
) {
    val zone = ZoneId.systemDefault()
    val start = Instant.ofEpochMilli(trip.startDate).atZone(zone).format(shortDate)
    val end = Instant.ofEpochMilli(trip.endDate).atZone(zone).format(shortDate)
    val daysLeft = ChronoUnit.DAYS.between(
        LocalDate.now(),
        Instant.ofEpochMilli(trip.endDate).atZone(zone).toLocalDate()
    )
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    Icons.Default.Flight,
                    contentDescription = null,
                    tint = CategoryColors.parse("#29B6F6"),
                    modifier = Modifier.size(28.dp)
                )
                Column {
                    Text(
                        trip.name,
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        "$start – $end · " +
                            if (daysLeft > 0) "quedan $daysLeft días" else "último día",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(formatCents(totalCents), style = MaterialTheme.typography.titleMedium)
                Text(
                    "$count gastos",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}


/** Plazos pendientes de este mes y el siguiente. */
@Composable
internal fun UpcomingInstallmentsCard(items: List<InstallmentEntity>) {
    val endThisMonth = MonthStats.range(0).second
    val thisMonth = items.filter { it.dueDate <= endThisMonth }.sumOf { it.amountCents }
    val nextMonth = items.filter { it.dueDate > endThisMonth }.sumOf { it.amountCents }
    val now = System.currentTimeMillis()
    ChartCard(title = "Próximos plazos") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Este mes: ${formatCents(thisMonth)} · Mes que viene: ${formatCents(nextMonth)}",
                style = MaterialTheme.typography.bodyMedium
            )
            items.filter { it.dueDate <= endThisMonth }.forEach { item ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "${item.merchant ?: "PayPal"} · ${item.number}/${item.total}",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            Instant.ofEpochMilli(item.dueDate)
                                .atZone(ZoneId.systemDefault())
                                .format(shortDate),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        formatCents(item.amountCents, item.currency),
                        style = MaterialTheme.typography.titleSmall
                    )
                }
            }
        }
    }
}
