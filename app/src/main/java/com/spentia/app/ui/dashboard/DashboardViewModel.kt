package com.spentia.app.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import com.spentia.app.data.local.SpentIADatabase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import com.spentia.app.core.InstallmentPlans
import com.spentia.app.core.PayMethods
import com.spentia.app.core.TripLinker
import com.spentia.app.data.analysis.PatternAnalyzer
import com.spentia.app.data.analysis.RecurringCandidate
import com.spentia.app.data.analysis.RecurringDetector
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.CsvExporter
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.GeminiRepository.TicketAnalysis
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.widget.SpentIAWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Calendar

/**
 * Se intentó analizar un ticket sin consentimiento del usuario.
 * La UI filtra la entrada antes, así que llegar aquí es defensivo;
 * no debe mostrarse como un error de análisis.
 */
class TicketScanNotConsented : IllegalStateException(
    "Ticket scan attempted without user consent"
)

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
    val noteSuggestions: List<String> = emptyList(),
    val year: Int = YearMonth.now().year,
    val yearSpentCents: Long = 0,
    val yearIncomeCents: Long = 0
)

@HiltViewModel
class DashboardViewModel @Inject constructor(
    private val db: SpentIADatabase,
    @ApplicationContext private val context: Context,
    private val expenseRepository: ExpenseRepository,
    private val categoryRepository: CategoryRepository,
    private val geminiRepository: GeminiRepository,
    private val settings: SettingsRepository
) : ViewModel() {

    /** Consentimiento del escáner de tickets (observable para la UI). */
    val ticketScanConsent: StateFlow<Boolean> = settings.ticketScanConsent

    fun setTicketScanConsent(granted: Boolean) =
        settings.setTicketScanConsent(granted)

    /**
     * Costura de test: el analizador real llama a Gemini; los tests
     * sustituyen esta función por un fake para contar llamadas sin
     * red ni credenciales.
     */
    var ticketAnalyzer: suspend (
        base64: String, mimeType: String, categories: List<CategoryEntity>
    ) -> Result<TicketAnalysis> =
        { b, m, c -> geminiRepository.analyzeTicket(b, m, c) }

    private val monthOffset = MutableStateFlow(0L)
    private val filters = MutableStateFlow(ExpenseFilters())

    private val extras = combine(
        db.installmentDao().observePending(),
        db.tripDao().observeAll()
    ) { pending, trips -> pending to trips }

    val uiState: StateFlow<DashboardUiState> = combine(
        expenseRepository.observeAll(),
        categoryRepository.observeAll(),
        monthOffset,
        filters,
        extras
    ) { allExpenses, categories, offset, f, (pendingInstallments, trips) ->
        val catMap = categories.associateBy { it.id }
        val (from, to) = MonthStats.range(offset)
        val (prevFrom, prevTo) = MonthStats.range(offset - 1)
        val expenses = allExpenses.filter { it.timestamp in from..to }
        val thisYear = YearMonth.now().year.let { y ->
            allExpenses.filter {
                Instant.ofEpochMilli(it.timestamp).atZone(ZoneId.systemDefault()).year == y
            }
        }
        // Solo los gastos definitivos cuentan para totales, gráficas y
        // categorías; los ingresos se muestran aparte y las retenciones
        // pendientes/liberadas no son gasto real (DEDUP-01b).
        val expensesOnly = expenses.filter { it.countsInTotals() }
        val prevExpenses = allExpenses.filter { it.timestamp in prevFrom..prevTo && it.countsInTotals() }
        val prevTotal = prevExpenses.sumOf { it.amountCents }
        val total = expensesOnly.sumOf { it.amountCents }
        val incomeTotal = expenses.filter { it.type == "INCOME" }.sumOf { it.amountCents }
        val monthLabel = MonthStats.label(offset)

        val maxForward = allExpenses
            .maxOfOrNull {
                ChronoUnit.MONTHS.between(
                    YearMonth.now(),
                    YearMonth.from(Instant.ofEpochMilli(it.timestamp).atZone(ZoneId.systemDefault()))
                )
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
                // Una sola forma por nota: "la graciosa"/"LA GRACIOSA"
                // se muestran como su variante más usada.
                .groupBy { it.lowercase() }
                .values
                .map { variants ->
                    variants.groupingBy { it }.eachCount()
                        .maxBy { it.value }.key
                }
                .take(12),
            incomeCents = incomeTotal,
            yearSpentCents = thisYear.filter { it.countsInTotals() }.sumOf { it.amountCents },
            yearIncomeCents = thisYear.filter { it.type == "INCOME" }.sumOf { it.amountCents },
            categories = catMap,
            categoryList = categories,
            byCategory = expenses.groupBy { it.categoryId }
                .map { (catId, list) ->
                    // Neto: los ingresos de una categoría restan de su
                    // gasto (una devolución de Viajes baja el gasto en Viajes).
                    val spent = list.filter { it.countsInTotals() }.sumOf { it.amountCents }
                    val refunded = list.filter { it.type == "INCOME" }.sumOf { it.amountCents }
                    val cat = catMap[catId]
                    CategoryTotal(
                        categoryId = catId,
                        name = cat?.name ?: "Sin categoría",
                        colorHex = cat?.colorHex ?: "#9E9E9E",
                        icon = cat?.icon ?: "category",
                        totalCents = spent - refunded,
                        count = list.count { it.type == "INCOME" || it.countsInTotals() },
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
            weeklyTotals = MonthStats.weeklyTotals(expensesOnly, offset),
            weeklyLabels = MonthStats.weeklyLabels(offset),
            recurring = RecurringDetector.detect(allExpenses.filter { it.countsInTotals() }),
            monthlyTotals = MonthStats.monthlyTotals(allExpenses.filter { it.countsInTotals() }, 6),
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
                own.filter { it.countsInTotals() }.sumOf { it.amountCents } -
                    own.filter { it.type == "INCOME" }.sumOf { it.amountCents }
            },
            activeTripCount = run {
                val t = trips.firstOrNull {
                    System.currentTimeMillis() in it.startDate..it.endDate
                }
                allExpenses.count { it.tripId == t?.id && it.countsInTotals() }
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
        db.installmentDao().deletePendingForPlan(id)
    }

    fun updateExpense(expense: ExpenseEntity, chargeDay: Int? = null) = viewModelScope.launch {
        // El diálogo trabaja con una copia que puede no tener aún el plan:
        // se conserva el de la BD para no reabrirlo (duplicaba plazos).
        val current = db.expenseDao().getById(expense.id)
        var merged = expense.copy(
            installmentPlanId = expense.installmentPlanId ?: current?.installmentPlanId
        )
        // Si la fecha nueva ya no cae dentro de su viaje, se desvincula;
        // y si dejó de ser elegible sin marca manual, también — salvo el
        // enlace legado cuya selección el usuario no tocó (se conserva).
        // Ingresos y plazos nunca se mantienen, ni con marca manual.
        if (merged.tripId != null) {
            // Valida el viaje ELEGIDO por ID (existencia + cobertura de
            // fecha); activeAt devuelve un solo viaje y con solapados
            // borraría una selección válida.
            val covering = TripLinker.selectedTripCovering(
                db, merged.tripId!!, merged.timestamp
            )
            val unchangedSelection = merged.tripId == current?.tripId &&
                merged.tripManual == (current?.tripManual ?: false)
            val keep = TripLinker.keepLink(
                merged, covering, unchangedSelection,
                TripLinker.recurringMerchants(db)
            )
            if (!keep) merged = merged.copy(tripId = null, tripManual = false)
        } else {
            merged = merged.copy(tripManual = false)
        }
        expenseRepository.update(merged)
        // Si este gasto es el origen del plan, los plazos pendientes
        // heredan el nombre/importe nuevos (antes quedaban congelados).
        if (merged.installmentPlanId == merged.id) {
            db.installmentDao().syncPendingForPlan(
                merged.id, merged.merchant, merged.categoryId,
                merged.amountCents, merged.currency
            )
        }
        InstallmentPlans.openPlan(db, merged, chargeDay)
    }

    fun confirmInstallment(item: InstallmentEntity) = viewModelScope.launch {
        InstallmentPlans.confirm(db, item)
        SpentIAWidget.updateAll(context)
    }

    fun snoozeInstallment(item: InstallmentEntity, days: Int) = viewModelScope.launch {
        InstallmentPlans.snooze(db, item, days)
    }

    fun cancelInstallment(item: InstallmentEntity) = viewModelScope.launch {
        InstallmentPlans.cancel(db, item)
    }

    /** Gasto nuevo: abre plan si se marcó plazo, si no busca su plazo pendiente. */
    private suspend fun addAndLink(expense: ExpenseEntity, chargeDay: Int? = null) {
        // Aplica la regla de enlace en la escritura, no solo en la UI:
        // ingresos/plazos nunca se enlazan; PayPal/recurrente solo con
        // marca manual expresa.
        var clean = TripLinker.normalizeNewLink(
            expense, TripLinker.recurringMerchants(db)
        )
        // El viaje elegido debe existir y cubrir la fecha del gasto: la
        // selección del diálogo puede quedar obsoleta si la fecha se
        // movió después de elegir viaje.
        if (clean.tripId != null &&
            TripLinker.selectedTripCovering(
                db, clean.tripId!!, clean.timestamp
            ) == null
        ) {
            clean = clean.copy(tripId = null, tripManual = false)
        }
        val saved = clean.copy(id = expenseRepository.add(clean))
        if (saved.installmentNo != null) InstallmentPlans.openPlan(db, saved, chargeDay)
        else InstallmentPlans.linkIfMatches(db, saved)
        SpentIAWidget.updateAll(context)
    }

    /**
     * Exporta a CSV exactamente lo que se ve ahora mismo
     * (mes seleccionado + filtros activos).
     */
    fun exportCsv(): String {
        val state = uiState.value
        return CsvExporter.buildCsv(state.expenses, state.categories)
    }

    /**
     * Analiza un ticket escaneado. PUERTA DE CONSENTIMIENTO: sin la
     * aceptación expresa del usuario la llamada al analizador nunca se
     * realiza — ninguna ruta (cámara, galería, compartir) pasa de aquí
     * sin consentimiento.
     */
    suspend fun analyzeTicket(imageBase64: String, mimeType: String): Result<TicketAnalysis> {
        if (!settings.ticketScanConsent.value) {
            return Result.failure(TicketScanNotConsented())
        }
        return ticketAnalyzer(imageBase64, mimeType, categoryRepository.getAll())
    }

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
        tripId: Long? = null,
        tripManual: Boolean = false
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
                tripId = if (installmentNo == null) tripId else null,
                tripManual = tripManual && installmentNo == null
            ), chargeDay
        )
    }

    fun addExpense(expense: ExpenseEntity, chargeDay: Int? = null) = viewModelScope.launch {
        addAndLink(expense, chargeDay)
    }

}
