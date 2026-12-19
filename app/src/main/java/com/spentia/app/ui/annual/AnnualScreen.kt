package com.spentia.app.ui.annual

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.isSpendOffset
import com.spentia.app.data.money.AmountConverter
import com.spentia.app.data.money.ConvertedTotals
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.money.convertedIncome
import com.spentia.app.data.money.convertedNet
import com.spentia.app.data.money.fxKeys
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.ui.components.CategoryDonut
import com.spentia.app.ui.components.DonutSlice
import com.spentia.app.ui.util.CategoryColors
import com.spentia.app.ui.util.formatCents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.time.Instant
import java.time.Month
import java.time.Year
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs

data class CategoryYear(
    val category: CategoryEntity,
    val spentCents: Long,
    val incomeCents: Long,
    val spentTotals: ConvertedTotals = ConvertedTotals.EMPTY
) {
    /** Categoría de ingresos (Nómina...): cobra más de lo que gasta. */
    val isIncome: Boolean get() = incomeCents > spentCents
    val netCents: Long get() = spentCents - incomeCents
}

data class AnnualUiState(
    val year: Int = Year.now().value,
    val canGoForward: Boolean = false,
    val spentCents: Long = 0,
    val incomeCents: Long = 0,
    val spentTotals: ConvertedTotals = ConvertedTotals.EMPTY,
    val categories: List<CategoryYear> = emptyList(),
    val selectedCategoryId: Long? = null,
    /** 12 importes (ene-dic) de la selección actual. */
    val months: List<Long> = List(12) { 0L },
    val selectionIsIncome: Boolean = false,
    val monthsElapsed: Int = 12
)

@HiltViewModel
class AnnualViewModel @Inject constructor(
    expenseRepository: ExpenseRepository,
    categoryRepository: CategoryRepository,
    private val fxRates: FxRateRepository
) : ViewModel() {

    private val yearOffset = MutableStateFlow(0)
    private val selected = MutableStateFlow<Long?>(null)
    private val zone = ZoneId.systemDefault()

    val uiState: StateFlow<AnnualUiState> = combine(
        expenseRepository.observeAll(),
        categoryRepository.observeAll(),
        yearOffset,
        selected,
        fxRates.changes
    ) { all, cats, offset, selId, _ ->
        val now = Instant.now().atZone(zone)
        val year = now.year + offset
        val catMap = cats.associateBy { it.id }
        fun ExpenseEntity.date() = Instant.ofEpochMilli(timestamp).atZone(zone)
        val inYear = all.filter { it.date().year == year }
        val expenses = inYear.filter { it.countsInTotals() }

        val rates = fxRates.ratesFor(all.fxKeys().map { it.first }.toSet())
        fun eur(e: ExpenseEntity): Long? = when (
            val c = AmountConverter.convert(
                e.amountCents, e.currency, FxDates.of(e, zone), rates
            )
        ) {
            is AmountConverter.Converted.Same -> c.eurCents
            is AmountConverter.Converted.Fixed -> c.eurCents
            is AmountConverter.Converted.Estimated -> c.eurCents
            AmountConverter.Converted.Missing -> null
        }

        // FX-01: neto por categoría en EUR = gasto − reintegros; las
        // categorías de ingresos (Nómina) se muestran por lo cobrado.
        val byCat = inYear.groupBy { it.categoryId }.mapNotNull { (id, list) ->
            val cat = catMap[id] ?: return@mapNotNull null
            val t = list.filter { it.countsInTotals() || it.isSpendOffset() }
                .convertedNet(rates)
            CategoryYear(
                category = cat,
                spentCents = t.knownCents,
                incomeCents = list.convertedIncome(rates).knownCents,
                spentTotals = t
            )
        }.filter { it.netCents != 0L }
            .sortedByDescending { abs(it.netCents) }

        val sel = byCat.firstOrNull { it.category.id == selId }
        val months = LongArray(12)
        if (sel == null) {
            // Sin selección: neto del año = gasto − reintegros.
            inYear.forEach {
                val w = if (it.isSpendOffset()) -1L else 1L
                if (it.countsInTotals() || it.isSpendOffset()) {
                    eur(it)?.let { v ->
                        months[it.date().monthValue - 1] += w * v
                    }
                }
            }
        } else {
            inYear.filter {
                it.categoryId == selId &&
                    (it.type == "INCOME" || it.countsInTotals() || it.isSpendOffset())
            }.forEach {
                val v = eur(it) ?: return@forEach
                val income = when {
                    it.isSpendOffset() -> v
                    it.type == "INCOME" -> v
                    else -> -v
                }
                months[it.date().monthValue - 1] += if (sel.isIncome) income else -income
            }
        }
        val maxYear = all.maxOfOrNull { it.date().year } ?: year
        val yearNet = inYear.convertedNet(rates)
        AnnualUiState(
            year = year,
            canGoForward = year < maxOf(now.year, maxYear),
            spentCents = yearNet.knownCents,
            spentTotals = yearNet,
            incomeCents = inYear.convertedIncome(rates).knownCents,
            categories = byCat,
            selectedCategoryId = sel?.category?.id,
            months = months.map { it.coerceAtLeast(0) },
            selectionIsIncome = sel?.isIncome == true,
            monthsElapsed = if (year == now.year) now.monthValue else 12
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AnnualUiState())

    fun previousYear() {
        yearOffset.value -= 1
    }

    fun nextYear() {
        if (uiState.value.canGoForward) yearOffset.value += 1
    }

    fun select(categoryId: Long?) {
        selected.value = categoryId
    }


}

private val monthNames = (1..12).map {
    Month.of(it).getDisplayName(TextStyle.SHORT, Locale("es", "ES"))
        .replaceFirstChar { c -> c.uppercaseChar() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnnualScreen(
    onBack: () -> Unit = {},
    onOpenMonth: (year: Int, monthIndex: Int) -> Unit = { _, _ -> },
    viewModel: AnnualViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    val selected = state.categories.firstOrNull { it.category.id == state.selectedCategoryId }
    val barColor = selected?.let { CategoryColors.parse(it.category.colorHex) }
        ?: MaterialTheme.colorScheme.primary

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Resumen anual") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Atrás")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { viewModel.previousYear() }) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Año anterior")
                    }
                    Text("${state.year}", style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = { viewModel.nextYear() }, enabled = state.canGoForward) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Año siguiente")
                    }
                }
            }

            item { YearSummary(state.spentCents, state.incomeCents, state.spentTotals) }

            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    FilterChip(
                        selected = state.selectedCategoryId == null,
                        onClick = { viewModel.select(null) },
                        label = { Text("Todas") }
                    )
                    state.categories.forEach { c ->
                        FilterChip(
                            selected = c.category.id == state.selectedCategoryId,
                            onClick = { viewModel.select(c.category.id) },
                            label = { Text(c.category.name) }
                        )
                    }
                }
            }

            item {
                MonthBars(
                    months = state.months,
                    color = barColor,
                    title = when {
                        selected == null -> "Gasto por mes"
                        state.selectionIsIncome -> "${selected.category.name} · cobrado por mes"
                        else -> "${selected.category.name} · gasto por mes"
                    },
                    totalLabel = if (state.selectionIsIncome) "Total cobrado" else "Total gastado",
                    monthsElapsed = state.monthsElapsed,
                    onMonthClick = { onOpenMonth(state.year, it) }
                )
            }

            val slices = state.categories.filter { !it.isIncome && it.netCents > 0 }
            if (slices.isNotEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text("Gasto por categoría", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(12.dp))
                            CategoryDonut(
                                slices = slices.map {
                                    DonutSlice(
                                        color = CategoryColors.parse(it.category.colorHex),
                                        valueCents = it.netCents,
                                        label = it.category.name
                                    )
                                },
                                centerLabel = formatCents(slices.sumOf { it.netCents })
                            )
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun YearSummary(
    spentCents: Long,
    incomeCents: Long,
    spentTotals: ConvertedTotals = ConvertedTotals.EMPTY
) {
    val saved = incomeCents - spentCents
    val green = Color(0xFF66BB6A)
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SummaryCell(
                "Gastado (neto)",
                spentTotals.display { formatCents(it) },
                MaterialTheme.colorScheme.onSurface
            )
            SummaryCell("Ingresado", formatCents(incomeCents), green)
            SummaryCell(
                "Ahorro",
                formatCents(saved),
                if (saved >= 0) green else MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun SummaryCell(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(
            value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = color
        )
    }
}

/** Un mes por fila: barra horizontal + importe exacto. Cabe en cualquier ancho. */
@Composable
private fun MonthBars(
    months: List<Long>,
    color: Color,
    title: String,
    totalLabel: String,
    monthsElapsed: Int,
    onMonthClick: (Int) -> Unit = {}
) {
    val max = (months.maxOrNull() ?: 0L).coerceAtLeast(1L)
    val total = months.sum()
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            months.forEachIndexed { i, cents ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onMonthClick(i) }
                        .padding(vertical = 2.dp)
                ) {
                    Text(
                        monthNames[i],
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(40.dp)
                    )
                    Box(
                        Modifier
                            .weight(1f)
                            .height(14.dp)
                    ) {
                        if (cents > 0) {
                            Box(
                                Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(cents.toFloat() / max)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(color)
                            )
                        }
                    }
                    Text(
                        if (cents > 0) formatCents(cents) else "—",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .width(92.dp)
                            .padding(start = 8.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "$totalLabel: ${formatCents(total)}  ·  media " +
                    "${formatCents(total / monthsElapsed.coerceAtLeast(1))}/mes",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
