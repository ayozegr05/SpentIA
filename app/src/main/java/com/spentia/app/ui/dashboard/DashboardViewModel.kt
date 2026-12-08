package com.spentia.app.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.spentia.app.SpentIAApp
import com.spentia.app.core.InstallmentPlans
import com.spentia.app.core.PayMethods
import com.spentia.app.data.analysis.PatternAnalyzer
import com.spentia.app.data.analysis.RecurringCandidate
import com.spentia.app.data.analysis.RecurringDetector
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.CsvExporter
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.GeminiRepository.TicketAnalysis
import com.spentia.app.widget.SpentIAWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.Year
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Calendar

data class CategoryTotal(
    val categoryId: Long?,
    val name: String,
    val colorHex: String,
    val icon: String,
    val totalCents: Long,
    val count: Int,
    val budgetCents: Long?
) {
    val spentRatio: Float?
        get() = budgetCents?.takeIf { it > 0 }?.let { totalCents.toFloat() / it }
}

data class MerchantTotal(
    val merchant: String,
    val totalCents: Long,
    val count: Int,
    val colorHex: String = "#9E9E9E"
)

data class ExpenseFilters(
    val categoryId: Long? = null,
    val payMethod: String? = null,
    val query: String = "",
    val fromTs: Long? = null,
    val toTs: Long? = null,
    val minCents: Long? = null,
    val maxCents: Long? = null
) {
    val hasAdvanced: Boolean
        get() = fromTs != null || toTs != null || minCents != null || maxCents != null
}

data class DashboardUiState(
    val monthOffset: Long = 0,
    val yearMode: Boolean = false,
    val monthLabel: String = "",
    val totalCents: Long = 0,
    val prevMonthTotalCents: Long = 0,
    val deltaPercent: Float? = null,
    val count: Int = 0,
    val expenses: List<ExpenseEntity> = emptyList(),
    val categories: Map<Long, CategoryEntity> = emptyMap(),
    val categoryList: List<CategoryEntity> = emptyList(),
    val byCategory: List<CategoryTotal> = emptyList(),
    val byMerchant: List<MerchantTotal> = emptyList(),
    val weeklyTotals: List<Long> = emptyList(),
    val weeklyLabels: List<String> = emptyList(),
    val recurring: List<RecurringCandidate> = emptyList(),
    val insights: List<PatternAnalyzer.Insight> = emptyList(),
    val monthlyTotals: List<MonthTotal> = emptyList(),
    val filters: ExpenseFilters = ExpenseFilters(),
    val maxForwardOffset: Long = 0,
    val incomeCents: Long = 0,
    val upcomingInstallments: List<InstallmentEntity> = emptyList(),
    val trips: List<TripEntity> = emptyList(),
    val tripMap: Map<Long, TripEntity> = emptyMap(),
    val activeTrip: TripEntity? = null,
    val activeTripCents: Long = 0,
    val activeTripCount: Int = 0,
    val noteSuggestions: List<String> = emptyList()
)

class DashboardViewModel(
    private val app: SpentIAApp,
    private val expenseRepository: ExpenseRepository,
    private val categoryRepository: CategoryRepository,
    private val geminiRepository: GeminiRepository
) : ViewModel() {

    private val monthOffset = MutableStateFlow(0L)
    private val yearMode = MutableStateFlow(false)
    private val filters = MutableStateFlow(ExpenseFilters())

    private val period = combine(monthOffset, yearMode) { o, y -> o to y }

    private val extras = combine(
        app.database.installmentDao().observePending(),
        app.database.tripDao().observeAll()
    ) { pending, trips -> pending to trips }

    val uiState: StateFlow<DashboardUiState> = combine(
        expenseRepository.observeAll(),
        categoryRepository.observeAll(),
        period,
        filters,
        extras
    ) { allExpenses, categories, (offset, yearMode), f, (pendingInstallments, trips) ->
        val catMap = categories.associateBy { it.id }
        val (from, to) = if (yearMode) MonthStats.yearRange(offset) else MonthStats.range(offset)
        val (prevFrom, prevTo) = if (yearMode) MonthStats.yearRange(offset - 1) else MonthStats.range(offset - 1)
        val expenses = allExpenses.filter { it.timestamp in from..to }
        // Solo los gastos cuentan para totales, gráficas y categorías;
        // los ingresos se muestran aparte.
        val expensesOnly = expenses.filter { it.type != "INCOME" }
        val prevExpenses = allExpenses.filter { it.timestamp in prevFrom..prevTo && it.type != "INCOME" }
        val prevTotal = prevExpenses.sumOf { it.amountCents }
        val total = expensesOnly.sumOf { it.amountCents }
        val incomeTotal = expenses.filter { it.type == "INCOME" }.sumOf { it.amountCents }
        val monthLabel =
            if (yearMode) MonthStats.yearLabel(offset) else MonthStats.label(offset)

        val maxForward = allExpenses
            .maxOfOrNull {
                if (yearMode) {
                    ChronoUnit.YEARS.between(
                        Year.now(),
                        Year.from(Instant.ofEpochMilli(it.timestamp).atZone(ZoneId.systemDefault()))
                    )
                } else {
                    ChronoUnit.MONTHS.between(
                        YearMonth.now(),
                        YearMonth.from(Instant.ofEpochMilli(it.timestamp).atZone(ZoneId.systemDefault()))
                    )
                }
            }?.coerceAtLeast(0) ?: 0

        val filtered = expenses
            .filter { f.categoryId == null || it.categoryId == f.categoryId }
            .filter { f.payMethod == null || PayMethods.of(it) == f.payMethod }
            .filter {
                f.query.isBlank() ||
                    (PayMethods.label(it) ?: "").contains(f.query, ignoreCase = true) ||
                    (it.note ?: "").contains(f.query, ignoreCase = true) ||
                    (it.merchant ?: "").contains(f.query, ignoreCase = true) ||
                    (it.rawText ?: "").contains(f.query, ignoreCase = true) ||
                    (catMap[it.categoryId]?.name ?: "").contains(f.query, ignoreCase = true)
            }
            .filter { f.fromTs == null || it.timestamp >= f.fromTs }
            .filter { f.toTs == null || it.timestamp <= f.toTs }
            .filter { f.minCents == null || it.amountCents >= f.minCents }
            .filter { f.maxCents == null || it.amountCents <= f.maxCents }

        DashboardUiState(
            monthOffset = offset,
            yearMode = yearMode,
            monthLabel = monthLabel,
            totalCents = total,
            prevMonthTotalCents = prevTotal,
            deltaPercent = MonthStats.deltaPercent(total, prevTotal),
            count = filtered.size,
            expenses = filtered,
            noteSuggestions = allExpenses
                .mapNotNull { it.note?.trim() }
                .filter {
                    it.isNotBlank() &&
                        it != "Escaneado de ticket" && it != "Escaneado de captura"
                }
                .distinct()
                .take(12),
            incomeCents = incomeTotal,
            categories = catMap,
            categoryList = categories,
            byCategory = expenses.groupBy { it.categoryId }
                .map { (catId, list) ->
                    // Neto: los ingresos de una categoría restan de su
                    // gasto (una devolución de Viajes baja el gasto en Viajes).
                    val spent = list.filter { it.type != "INCOME" }.sumOf { it.amountCents }
                    val refunded = list.filter { it.type == "INCOME" }.sumOf { it.amountCents }
                    val cat = catMap[catId]
                    CategoryTotal(
                        categoryId = catId,
                        name = cat?.name ?: "Sin categoría",
                        colorHex = cat?.colorHex ?: "#9E9E9E",
                        icon = cat?.icon ?: "category",
                        totalCents = spent - refunded,
                        count = list.size,
                        budgetCents = cat?.budgetCents
                    )
                }
                .filter { it.totalCents > 0 }
                .sortedByDescending { it.totalCents },
            byMerchant = expensesOnly
                .groupBy { (it.merchant?.trim() ?: "Desconocido").lowercase() }
                .map { (_, list) ->
                    // Color de la categoría donde más se gasta en ese comercio.
                    val mainCat = list.groupBy { it.categoryId }
                        .maxByOrNull { (_, l) -> l.sumOf { it.amountCents } }?.key
                    MerchantTotal(
                        merchant = list.first().merchant?.trim() ?: "Desconocido",
                        totalCents = list.sumOf { it.amountCents },
                        count = list.size,
                        colorHex = catMap[mainCat]?.colorHex ?: "#9E9E9E"
                    )
                }
                .sortedByDescending { it.totalCents },
            weeklyTotals = if (yearMode) {
                MonthStats.monthlyBucketsOfYear(expensesOnly, offset)
            } else {
                MonthStats.weeklyTotals(expensesOnly, offset)
            },
            weeklyLabels = if (yearMode) {
                MonthStats.yearMonthLabels()
            } else {
                MonthStats.weeklyLabels(offset)
            },
            recurring = RecurringDetector.detect(allExpenses.filter { it.type != "INCOME" }),
            monthlyTotals = MonthStats.monthlyTotals(allExpenses.filter { it.type != "INCOME" }, 6),
            insights = PatternAnalyzer.analyze(
                expensesOnly,
                prevExpenses,
                catMap,
                monthLabel
            ),
            filters = f,
            maxForwardOffset = maxForward,
            upcomingInstallments = pendingInstallments.filter {
                it.dueDate <= MonthStats.range(1).second
            },
            trips = trips,
            tripMap = trips.associateBy { it.id },
            activeTrip = trips.firstOrNull {
                System.currentTimeMillis() in it.startDate..it.endDate
            },
            activeTripCents = run {
                val t = trips.firstOrNull {
                    System.currentTimeMillis() in it.startDate..it.endDate
                }
                val own = allExpenses.filter { it.tripId == t?.id }
                own.filter { it.type != "INCOME" }.sumOf { it.amountCents } -
                    own.filter { it.type == "INCOME" }.sumOf { it.amountCents }
            },
            activeTripCount = run {
                val t = trips.firstOrNull {
                    System.currentTimeMillis() in it.startDate..it.endDate
                }
                allExpenses.count { it.tripId == t?.id && it.type != "INCOME" }
            }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DashboardUiState())

    fun previousMonth() {
        monthOffset.value = monthOffset.value - 1
    }

    fun nextMonth() {
        if (monthOffset.value < uiState.value.maxForwardOffset) {
            monthOffset.value = monthOffset.value + 1
        }
    }

    fun setMonthOffset(offset: Long) {
        monthOffset.value = offset.coerceAtMost(uiState.value.maxForwardOffset)
        yearMode.value = false
    }

    fun setYearMode(enabled: Boolean) {
        if (yearMode.value != enabled) {
            yearMode.value = enabled
            monthOffset.value = 0L
        }
    }

    fun setFilterCategory(categoryId: Long?) {
        filters.value = filters.value.copy(categoryId = categoryId)
    }

    fun setFilterPayMethod(method: String?) {
        filters.value = filters.value.copy(payMethod = method)
    }

    fun setFilterQuery(query: String) {
        filters.value = filters.value.copy(query = query)
    }

    fun setAdvancedFilters(fromTs: Long?, toTs: Long?, minCents: Long?, maxCents: Long?) {
        filters.value = filters.value.copy(
            fromTs = fromTs, toTs = toTs, minCents = minCents, maxCents = maxCents
        )
    }

    fun deleteExpense(id: Long) = viewModelScope.launch {
        expenseRepository.deleteById(id)
        // Si ese gasto abrió un plan, sus plazos pendientes se van con él.
        app.database.installmentDao().deletePendingForPlan(id)
    }

    fun updateExpense(expense: ExpenseEntity, chargeDay: Int? = null) = viewModelScope.launch {
        // El diálogo trabaja con una copia que puede no tener aún el plan:
        // se conserva el de la BD para no reabrirlo (duplicaba plazos).
        val current = app.database.expenseDao().getById(expense.id)
        var merged = expense.copy(
            installmentPlanId = expense.installmentPlanId ?: current?.installmentPlanId
        )
        // Si la fecha nueva ya no cae dentro de su viaje, se desvincula.
        if (merged.tripId != null &&
            app.database.tripDao().activeAt(merged.timestamp)?.id != merged.tripId
        ) {
            merged = merged.copy(tripId = null)
        }
        expenseRepository.update(merged)
        // Si este gasto es el origen del plan, los plazos pendientes
        // heredan el nombre/importe nuevos (antes quedaban congelados).
        if (merged.installmentPlanId == merged.id) {
            app.database.installmentDao().syncPendingForPlan(
                merged.id, merged.merchant, merged.categoryId,
                merged.amountCents, merged.currency
            )
        }
        InstallmentPlans.openPlan(app.database, merged, chargeDay)
    }

    fun confirmInstallment(item: InstallmentEntity) = viewModelScope.launch {
        InstallmentPlans.confirm(app.database, item)
        SpentIAWidget.updateAll(app)
    }

    fun snoozeInstallment(item: InstallmentEntity, days: Int) = viewModelScope.launch {
        InstallmentPlans.snooze(app.database, item, days)
    }

    fun cancelInstallment(item: InstallmentEntity) = viewModelScope.launch {
        InstallmentPlans.cancel(app.database, item)
    }

    /** Gasto nuevo: abre plan si se marcó plazo, si no busca su plazo pendiente. */
    private suspend fun addAndLink(expense: ExpenseEntity, chargeDay: Int? = null) {
        val saved = expense.copy(id = expenseRepository.add(expense))
        if (saved.installmentNo != null) InstallmentPlans.openPlan(app.database, saved, chargeDay)
        else InstallmentPlans.linkIfMatches(app.database, saved)
        SpentIAWidget.updateAll(app)
    }

    /**
     * Exporta a CSV exactamente lo que se ve ahora mismo
     * (mes seleccionado + filtros activos).
     */
    fun exportCsv(): String {
        val state = uiState.value
        return CsvExporter.buildCsv(state.expenses, state.categories)
    }

    /** Analiza un ticket escaneado con Gemini Vision. */
    suspend fun analyzeTicket(imageBase64: String, mimeType: String): Result<TicketAnalysis> =
        geminiRepository.analyzeTicket(imageBase64, mimeType, categoryRepository.getAll())

    /** True si ya existe un gasto igual: mismo comercio, importe y día. */
    suspend fun isDuplicateExpense(merchant: String, amountCents: Long, timestamp: Long): Boolean {
        val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val dayStart = cal.timeInMillis
        return expenseRepository.getAll().any {
            it.amountCents == amountCents &&
                it.timestamp in dayStart..(dayStart + 86_399_999L) &&
                (it.merchant ?: "").trim().equals(merchant.trim(), ignoreCase = true)
        }
    }

    /** Guarda el gasto confirmado desde el diálogo de ticket escaneado. */
    fun saveTicketExpense(
        merchant: String,
        amountCents: Long,
        currency: String,
        categoryId: Long?,
        timestamp: Long,
        note: String?,
        sourcePackage: String = "ticket-scan",
        installmentNo: Int? = null,
        chargeDay: Int? = null,
        type: String = ExpenseType.EXPENSE,
        tripId: Long? = null
    ) = viewModelScope.launch {
        addAndLink(
            ExpenseEntity(
                type = type,
                amountCents = amountCents,
                currency = currency,
                merchant = merchant.ifBlank { "Ticket escaneado" },
                categoryId = categoryId,
                sourcePackage = sourcePackage,
                rawText = null,
                timestamp = timestamp,
                note = note,
                payMethod = if (installmentNo != null || sourcePackage == "paypal") "PayPal" else null,
                installmentNo = installmentNo,
                installmentTotal = installmentNo?.let { InstallmentPlans.DEFAULT_TOTAL },
                tripId = if (installmentNo == null) tripId else null
            ), chargeDay
        )
    }

    fun addExpense(expense: ExpenseEntity, chargeDay: Int? = null) = viewModelScope.launch {
        addAndLink(expense, chargeDay)
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as SpentIAApp
                DashboardViewModel(
                    app, app.expenseRepository, app.categoryRepository, app.geminiRepository
                )
            }
        }
    }
}
