package com.spentia.app.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.invalidationTrackerFlow
import android.content.Context
import com.spentia.app.data.local.SpentIADatabase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import com.spentia.app.core.BudgetAlerts
import com.spentia.app.core.DedupReview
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
import com.spentia.app.data.local.entity.isSpendOffset
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.AmountConverter
import com.spentia.app.data.money.ConvertedTotals
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.money.convertedIncome
import com.spentia.app.data.money.convertedNet
import com.spentia.app.data.money.fxKeys
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.CsvExporter
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.SettingsRepository
import com.spentia.app.tickets.CloudTicketExtractor
import com.spentia.app.tickets.LocalTicketExtractor
import com.spentia.app.tickets.TicketExtraction
import com.spentia.app.widget.SpentIAWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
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
    val budgetCents: Long?,
    val totals: ConvertedTotals = ConvertedTotals(
        totalCents, false, false, 0, emptyMap(), 0
    )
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
    /** El delta es estimado cuando algún lado contiene equivalente BCE. */
    val deltaEstimated: Boolean = false,
    val monthTotals: ConvertedTotals = ConvertedTotals.EMPTY,
    val incomeTotals: ConvertedTotals = ConvertedTotals.EMPTY,
    val yearTotals: ConvertedTotals = ConvertedTotals.EMPTY,
    /** expenseId → equivalente EUR (solo filas convertidas). */
    val equivalents: Map<Long, Long> = emptyMap(),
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
    private val settings: SettingsRepository,
    private val fxRates: FxRateRepository
) : ViewModel() {

    /** Consentimiento del escáner de tickets (observable para la UI). */
    val ticketScanConsent: StateFlow<Boolean> = settings.ticketScanConsent

    fun setTicketScanConsent(granted: Boolean) =
        settings.setTicketScanConsent(granted)

    // ---------- DEDUP-04d: banner de revisión pendiente ----------

    /** Sugerencias de duplicado pendientes como IDENTIDAD de parejas
     *  (ids de gasto normalizados menor..mayor): las recalcula el
     *  motor ante cualquier cambio en gastos, uniones dedup o vetos —
     *  nunca un estado persistido que pueda quedar obsoleto. */
    private val reconPairs: StateFlow<Set<Pair<Long, Long>>> = combine(
        expenseRepository.observeAll(),
        db.invalidationTrackerFlow(
            "dedup_links", "dedup_vetoes", emitInitialState = true
        )
    ) { _, _ ->
        DedupReview.suggest(db).map {
            minOf(it.canonicalId, it.absorbedId) to
                maxOf(it.canonicalId, it.absorbedId)
        }.toSet()
    }.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet()
    )

    val reconPendingCount: StateFlow<Int> = reconPairs
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Parejas descartadas por el usuario esta sesión (en memoria —
     *  jamás persistidas ni tocan las decisiones del usuario).
     *  Resolver una pareja NO reactiva el banner; una pareja nueva
     *  sí lo reactiva aunque el total coincida con el descartado. */
    private val reconDismissed =
        MutableStateFlow<Set<Pair<Long, Long>>>(emptySet())

    val showReconBanner: StateFlow<Boolean> = combine(
        reconPairs, reconDismissed
    ) { pairs, dismissed -> pairs.any { it !in dismissed } }
        .stateIn(
            viewModelScope, SharingStarted.WhileSubscribed(5_000), false
        )

    fun dismissReconBanner() {
        reconDismissed.value = reconPairs.value
    }

    /**
     * Costuras de test: la ruta local lee con ML Kit + parser
     * determinista en el dispositivo; la nube llama a Gemini. Los
     * tests sustituyen cada función por un fake para contar llamadas
     * sin OCR, red ni credenciales.
     */
    private val localExtraction by lazy { LocalTicketExtractor.mlKit() }

    var localTicketExtractor: suspend (
        base64: String, mimeType: String, categories: List<CategoryEntity>
    ) -> Result<TicketExtraction> =
        { b, m, c -> localExtraction.extract(b, m, c.map { it.name }) }

    var cloudTicketExtractor: suspend (
        base64: String, mimeType: String, categories: List<CategoryEntity>
    ) -> Result<TicketExtraction> =
        { b, m, c -> CloudTicketExtractor(geminiRepository).extract(b, m, c) }

    private val monthOffset = MutableStateFlow(0L)
    private val filters = MutableStateFlow(ExpenseFilters())

    private val extras = combine(
        db.installmentDao().observePending(),
        db.tripDao().observeAll(),
        fxRates.changes
    ) { pending, trips, tick -> Triple(pending, trips, tick) }

    val uiState: StateFlow<DashboardUiState> = combine(
        expenseRepository.observeAll(),
        categoryRepository.observeAll(),
        monthOffset,
        filters,
        extras
    ) { allExpenses, categories, offset, f, (pendingInstallments, trips, _) ->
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

        // FX-01: una pasada para todas las fechas de referencia — la
        // red solo actúa sobre fechas sin caché, nunca por movimiento.
        val rates = fxRates.ratesFor(allExpenses.fxKeys().map { it.first }.toSet())
        fun eur(e: ExpenseEntity): Long? = when (
            val c = AmountConverter.convert(e.amountCents, e.currency, FxDates.of(e), rates)
        ) {
            is AmountConverter.Converted.Same -> c.eurCents
            is AmountConverter.Converted.Fixed -> c.eurCents
            is AmountConverter.Converted.Estimated -> c.eurCents
            AmountConverter.Converted.Missing -> null
        }

        val monthNet = expenses.convertedNet(rates)
        val prevTotals = prevExpenses.convertedNet(rates)
        val incomeTotals = expenses.convertedIncome(rates)
        val prevTotal = prevTotals.knownCents
        val total = monthNet.knownCents
        // El delta solo se muestra con ambos lados completos; con
        // equivalentes BCE lleva marca de estimado.
        val delta = if (monthNet.complete && prevTotals.complete)
            MonthStats.deltaPercent(total, prevTotal) else null
        val deltaEstimated = monthNet.hasConverted || prevTotals.hasConverted
        val yearNet = thisYear.convertedNet(rates)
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
            // FX-01: las cotas de importe comparan en EUR; un movimiento
            // sin tipo de cambio no puede cumplir una cota → excluido.
            .filter {
                val v = eur(it)
                (f.minCents == null || (v != null && v >= f.minCents)) &&
                    (f.maxCents == null || (v != null && v <= f.maxCents))
            }

        DashboardUiState(
            monthOffset = offset,
            monthLabel = monthLabel,
            totalCents = total,
            prevMonthTotalCents = prevTotal,
            deltaPercent = delta,
            deltaEstimated = deltaEstimated,
            monthTotals = monthNet,
            incomeTotals = incomeTotals,
            equivalents = filtered
                .filter { it.currency != "EUR" }
                .mapNotNull { e -> eur(e)?.let { e.id to it } }
                .toMap(),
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
            incomeCents = incomeTotals.knownCents,
            yearTotals = yearNet,
            yearSpentCents = yearNet.knownCents,
            yearIncomeCents = thisYear.convertedIncome(rates).knownCents,
            categories = catMap,
            categoryList = categories,
            byCategory = expenses
                .filter { it.countsInTotals() || it.isSpendOffset() }
                .groupBy { it.categoryId }
                .map { (catId, list) ->
                    // FX-01: el neto de categoría = gasto − devoluciones
                    // y reembolsos asignados. El ingreso ordinario NUNCA
                    // rebaja una categoría.
                    val t = list.convertedNet(rates)
                    val cat = catMap[catId]
                    CategoryTotal(
                        categoryId = catId,
                        name = cat?.name ?: "Sin categoría",
                        colorHex = cat?.colorHex ?: "#9E9E9E",
                        icon = cat?.icon ?: "category",
                        totalCents = t.knownCents,
                        count = list.size,
                        budgetCents = cat?.budgetCents,
                        totals = t
                    )
                }
                .filter { it.totalCents != 0L || it.totals.missingCount > 0 }
                .sortedByDescending { it.totalCents },
            byMerchant = expensesOnly
                .groupBy { (it.merchant?.trim() ?: "Desconocido").lowercase() }
                .map { (_, list) ->
                    // Color de la categoría donde más se gasta en ese comercio.
                    val mainCat = list.groupBy { it.categoryId }
                        .maxByOrNull { (_, l) -> l.sumOf { eur(it) ?: 0L } }?.key
                    MerchantTotal(
                        merchant = list.first().merchant?.trim() ?: "Desconocido",
                        totalCents = list.sumOf { eur(it) ?: 0L },
                        count = list.size,
                        colorHex = catMap[mainCat]?.colorHex ?: "#9E9E9E"
                    )
                }
                .sortedByDescending { it.totalCents },
            weeklyTotals = MonthStats.weeklyTotals(expensesOnly, offset, eurValue = ::eur),
            weeklyLabels = MonthStats.weeklyLabels(offset),
            recurring = RecurringDetector.detect(allExpenses.filter { it.countsInTotals() }),
            monthlyTotals = MonthStats.monthlyTotals(
                allExpenses.filter { it.countsInTotals() }, 6, eurValue = ::eur
            ),
            insights = PatternAnalyzer.analyze(
                // Insights evalúan el neto (gasto − reintegros) como
                // BudgetAlerts y los totales de categoría.
                expenses.filter { it.countsInTotals() || it.isSpendOffset() },
                allExpenses.filter {
                    it.timestamp in prevFrom..prevTo &&
                        (it.countsInTotals() || it.isSpendOffset())
                },
                catMap,
                monthLabel,
                eurValue = ::eur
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
                // El viaje netea gasto − reembolsos asignados a él; el
                // ingreso ordinario del viaje no rebaja el contador.
                allExpenses.filter { it.tripId == t?.id }
                    .convertedNet(rates).knownCents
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
        val removed = db.expenseDao().getById(id)
        expenseRepository.deleteById(id)
        // Si ese gasto abrió un plan, sus plazos pendientes se van con él.
        db.installmentDao().deletePendingForPlan(id)
        // Un borrado también mueve la base neta de su categoría.
        reevaluateBudgets(removed)
    }

    /**
     * Reevalúa cada grupo (categoría, mes) afectado por cambios
     * manuales (FX-01 audit r2): borrado de un offset, reclasificación
     * a INCOME, cambio de categoría o de mes — y solo de tipos que
     * computan en el neto (INCOME nunca mueve la base).
     */
    private suspend fun reevaluateBudgets(vararg items: ExpenseEntity?) {
        val groups = mutableMapOf<String, Pair<Long, Long>>()
        for (e in items) {
            // Gastos elegibles + offsets liquidados (REFUND/
            // REIMBURSEMENT) mueven el neto; INCOME y retenciones
            // PENDING/RELEASED jamás (FX-01 audit r3).
            if (e == null || !(e.countsInTotals() || e.isSpendOffset())) continue
            val cat = e.categoryId ?: continue
            val cal = Calendar.getInstance()
                .apply { timeInMillis = e.timestamp }
            val key = "$cat/${cal.get(Calendar.YEAR)}/${cal.get(Calendar.MONTH)}"
            groups.putIfAbsent(key, cat to e.timestamp)
        }
        groups.values.forEach { (cat, ts) ->
            BudgetAlerts.checkCategory(
                context, db, settings, fxRates, cat, ts
            )
        }
    }

    fun updateExpense(
        original: ExpenseEntity,
        expense: ExpenseEntity,
        chargeDay: Int? = null
    ) = viewModelScope.launch {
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
        // El snapshot de apertura distingue lo que el usuario cambió
        // de lo que el ciclo de vida movió mientras tanto (FX-01 r1).
        expenseRepository.update(merged, original = original)
        val storedAfter = db.expenseDao().getById(merged.id)
        reevaluateBudgets(current, storedAfter)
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
        // Alta manual también dispara la política presupuestaria
        // (FX-01 audit r1/r2): EXPENSE/REFUND/REIMBURSEMENT mueven el
        // neto.
        reevaluateBudgets(saved)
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
     * Analiza un ticket escaneado. LOCAL-FIRST: la extracción siempre
     * ocurre en el dispositivo (ML Kit + parser determinista) salvo que
     * el usuario pida expresamente la nube para ESE análisis
     * ([preferCloud]) Y el consentimiento esté concedido. El
     * consentimiento persistido por sí solo nunca enruta una imagen a
     * Gemini — pedir la nube sin él cae a la ruta local, así que ningún
     * dato sale del teléfono sin permiso.
     */
    suspend fun analyzeTicket(
        imageBase64: String,
        mimeType: String,
        preferCloud: Boolean = false
    ): Result<TicketExtraction> {
        val categories = categoryRepository.getAll()
        return if (preferCloud && settings.ticketScanConsent.value) {
            cloudTicketExtractor(imageBase64, mimeType, categories)
        } else {
            localTicketExtractor(imageBase64, mimeType, categories)
        }
    }

    /**
     * True si ya existe un gasto igual: mismo comercio, importe,
     * MONEDA y día. La divisa es parte de la identidad comparada —
     * nunca se convierte para casar (FX-01).
     */
    suspend fun isDuplicateExpense(
        merchant: String,
        amountCents: Long,
        timestamp: Long,
        currency: String = "EUR"
    ): Boolean {
        val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val dayStart = cal.timeInMillis
        return expenseRepository.getAll().any {
            it.amountCents == amountCents &&
                it.currency == currency &&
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
