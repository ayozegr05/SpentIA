package com.spentia.app.data.assistant

import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.isSpendOffset
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.AmountConverter
import com.spentia.app.data.money.ConvertedTotals
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.money.FxRateMap
import com.spentia.app.data.money.convertedGross
import com.spentia.app.data.money.convertedIncome
import com.spentia.app.data.money.convertedNet
import com.spentia.app.data.money.convertedOffsets
import com.spentia.app.data.money.fxKeys
import com.spentia.app.data.repository.CategoryRepository
import com.spentia.app.data.repository.ExpenseRepository
import com.spentia.app.data.repository.FxRateRepository
import com.spentia.app.data.repository.TripRepository
import com.spentia.app.ui.util.formatCents
import java.text.Normalizer
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local-first assistant: answers a bounded set of expense questions by
 * computing on-device with Room data. No network, no LLM — questions it
 * cannot classify get a local clarification instead of any history
 * being sent out. New intents extend `AssistantAnswer` and `resolve`.
 */
@Singleton
class LocalAssistant @Inject constructor(
    private val expenseRepository: ExpenseRepository,
    private val tripRepository: TripRepository,
    private val categoryRepository: CategoryRepository,
    private val fxRates: FxRateRepository
) {

    private val zone: ZoneId = ZoneId.systemDefault()
    private val monthYearFmt =
        DateTimeFormatter.ofPattern("MMMM 'de' yyyy", Locale("es", "ES"))

    /** Amounts split by currency — never summed across currencies. */
    data class Money(
        val spentCents: Long = 0,
        val refundedCents: Long = 0
    ) {
        val netCents: Long get() = spentCents - refundedCents
    }

    sealed interface AssistantAnswer {
        data class Merchant(
            val name: String,
            val amounts: Map<String, Money>,
            val count: Int,
            val periodLabel: String,
            val totals: ConvertedTotals,
            /** Term the user actually typed when the name was resolved
             *  by typo tolerance — rendered as a visible correction,
             *  never a silent rewrite. */
            val correctedFrom: String? = null
        ) : AssistantAnswer

        data class Trip(
            val name: String,
            val amounts: Map<String, Money>,
            val count: Int,
            val periodLabel: String?,
            val totals: ConvertedTotals,
            val correctedFrom: String? = null
        ) : AssistantAnswer

        data class TripYearRow(
            val tripName: String,
            val amounts: Map<String, Money>,
            val count: Int
        )

        data class TripYear(
            val year: Int,
            val rows: List<TripYearRow>,
            val spentTotals: Map<String, Long>
        ) : AssistantAnswer

        /** Spending in a user category over a period — EUR totals via
         *  the shared FX-01 contract plus per-currency lines. */
        data class Category(
            val name: String,
            val amounts: Map<String, Money>,
            val totals: ConvertedTotals,
            val count: Int,
            val periodLabel: String,
            val correctedFrom: String? = null
        ) : AssistantAnswer

        /** Ranked spending rows (top categories or merchants). */
        data class RankRow(
            val name: String,
            val totals: ConvertedTotals,
            val count: Int
        )

        data class Ranking(
            val kind: String,
            val rows: List<RankRow>,
            val periodLabel: String,
            val limit: Int,
            /** True when a missing conversion inside the period could
             *  reorder the ranking — the order is not definitive. */
            val partial: Boolean
        ) : AssistantAnswer

        /** Full period breakdown: totals, offsets, count, average,
         *  category and merchant splits. */
        data class Summary(
            val periodLabel: String,
            val net: ConvertedTotals,
            val gross: ConvertedTotals,
            val offsets: ConvertedTotals,
            val expenseCount: Int,
            val movementCount: Int,
            val averageCents: Long?,
            val averagePartial: Boolean,
            val byCategory: List<RankRow>,
            val byMerchant: List<RankRow>
        ) : AssistantAnswer

        /** One side of a period comparison. */
        data class PeriodSide(val label: String, val totals: ConvertedTotals)

        data class Compare(
            val subject: String,
            val first: PeriodSide,
            val second: PeriodSide,
            val diffCents: Long,
            val pctChange: Double?,
            val partial: Boolean
        ) : AssistantAnswer

        /** One category's monthly budget state (dashboard semantics:
         *  net spending vs the category budget). */
        data class BudgetRow(
            val name: String,
            val budgetCents: Long,
            val net: ConvertedTotals
        ) {
            val remainingCents: Long get() = budgetCents - net.knownCents
            val exceeded: Boolean get() = net.knownCents >= budgetCents
            val nearLimit: Boolean get() =
                !exceeded && net.knownCents >= budgetCents * 4 / 5
            val partial: Boolean get() = net.missingCount > 0

            /** BudgetAlerts asymmetric deferral (FX-01): a missing
             *  spend OFFSET can always invalidate a crossing, and
             *  missing spend defers the verdict while the known net
             *  has not certainly crossed the threshold — in both
             *  cases no definitive exceeded/remaining may be claimed. */
            val undetermined: Boolean get() =
                net.missingOffsets > 0 ||
                    (partial && !exceeded && !nearLimit)
        }

        data class Budget(
            val row: BudgetRow,
            val periodLabel: String
        ) : AssistantAnswer

        data class BudgetOverview(
            val rows: List<BudgetRow>,
            val periodLabel: String,
            val onlyExceeded: Boolean,
            val onlyNearLimit: Boolean,
            /** Filtered-out rows whose verdict awaits FX rates. */
            val pendingCount: Int = 0
        ) : AssistantAnswer

        /** The intent is clear but a detail is missing — ask, never
         *  guess a different intent. */
        data class Clarify(val message: String) : AssistantAnswer

        data class Ambiguous(val term: String, val candidates: List<String>) : AssistantAnswer
        data class NotFound(val term: String, val candidates: List<String>) : AssistantAnswer
        object AskYear : AssistantAnswer
        object Unsupported : AssistantAnswer
    }

    internal data class Period(
        val from: Long,
        val toExclusive: Long,
        val label: String,
        /** Set for month periods — enables stepping to the prior month. */
        val yearMonth: YearMonth? = null,
        /** Set for year periods — enables stepping to the prior year. */
        val year: Int? = null
    )

    suspend fun answer(question: String, today: LocalDate = LocalDate.now()): String {
        val resolved = resolve(question, today)
        // Variant selection is deterministic per question text — same
        // question, same phrasing. The canonical render is always the
        // fallback for answer kinds without composed variants.
        val variants = AnswerComposer.variantCount(resolved)
        if (variants > 0) {
            val v = kotlin.math.abs(normalize(question).hashCode()) % variants
            AnswerComposer.compose(resolved, v)?.let { return it }
        }
        return render(resolved)
    }

    internal suspend fun resolve(
        question: String,
        today: LocalDate
    ): AssistantAnswer {
        val expenses = expenseRepository.getAll()
        val trips = tripRepository.getAll()
        val categories = categoryRepository.getAll()
        // FX-01: tipos de cambio para el equivalente EUR agregado —
        // una sola pasada, las líneas por divisa no se tocan.
        val rates = fxRates.ratesFor(expenses.fxKeys().map { it.first }.toSet())
        val q = normalize(question)

        val catNames = categories.map { it.name }
        val tripNames = trips.map { it.name }
        val merchantNames = expenses.mapNotNull { it.merchant }.distinct()
        // Words of real entity names are never typo candidates for
        // intent or month vocabulary — "Rubio" the merchant must not
        // be read as a misspelled "subió".
        val entityTokens = (catNames + tripNames + merchantNames)
            .flatMap { normalize(it).split(" ") }
            .filter { it.isNotBlank() }
            .toSet()

        val term = extractTerm(q, entityTokens, KIND_MARKERS)

        // Every entity kind is matched separately so a collision is a
        // clarification, never a silent pick. Matched names are masked
        // out of the question before period parsing — a month inside a
        // resolved entity name ("la categoría Mayo") is a name, not a
        // date filter. A separately mentioned period still applies.
        val catMatches = nameMatches(q, catNames, term, CATEGORY_MARKERS)
        val tripMatches = nameMatches(q, tripNames, term, TRIP_MARKERS)
        val merchantMatches = nameMatches(q, merchantNames, term, MERCHANT_MARKERS)
        val qPeriods = maskNames(
            q, catMatches + tripMatches + merchantMatches
        )

        val year = extractYear(qPeriods, today)
        if (hasWord(qPeriods, "viajes", entityTokens) && year != null) {
            return tripYearBalance(expenses, trips, year)
        }
        if (hasWord(qPeriods, "viajes", entityTokens)) {
            return AssistantAnswer.AskYear
        }

        val period = extractPeriod(qPeriods, today, entityTokens)
        val periodParse = extractPeriods(qPeriods, today)
        val periods = periodParse.periods
        // A month that could not be bound to a year is never guessed:
        // when years are present in the question, the association must
        // be unambiguous or the user is asked.
        if (periodParse.ambiguousYear &&
            (isCompareIntent(qPeriods, entityTokens) || periods.size >= 2)) {
            return AssistantAnswer.Clarify(
                "No me queda claro de qué año es cada mes — " +
                    "escríbelo junto al mes, por ejemplo " +
                    "\"compara diciembre 2025 y enero 2026\"."
            )
        }
        // "el anterior" without a sibling period is never guessed:
        // neither a month nor a year is silently substituted.
        if (periodParse.ambiguousRelative) {
            return AssistantAnswer.Clarify(
                "¿El anterior con respecto a qué periodo? Escríbelo " +
                    "junto a otro periodo, por ejemplo \"este mes y " +
                    "el anterior\" o \"este año y el anterior\"."
            )
        }

        // Typo-forgiving tier: runs only when the exact path found
        // nothing, so it can never hijack a different real name. Used
        // by the direct entity questions below — budget and compare
        // paths stay on exact matches and keep asking when unsure.
        // Lexicon-named entities stay out of the typo tier: a typo'd
        // month/intent word can't verify its marker, so claiming it
        // would silently turn a period back into a name.
        val catFuzzy = catMatches.ifEmpty {
            fuzzyNames(term, catNames.filter { !isLexiconName(it) })
        }
        val tripFuzzy = tripMatches.ifEmpty {
            fuzzyNames(term, tripNames.filter { !isLexiconName(it) })
        }
        val merchFuzzy = merchantMatches.ifEmpty {
            fuzzyNames(term, merchantNames.filter { !isLexiconName(it) })
        }

        // ---- budget questions ----
        if (isBudgetQuestion(qPeriods, entityTokens)) {
            return budgetAnswer(
                expenses, categories, catMatches, q, period, today, rates
            )
        }

        // ---- comparisons ----
        if (isCompareIntent(qPeriods, entityTokens) || periods.size >= 2) {
            val pair = when {
                periods.size >= 2 -> periods[0] to periods[1]
                periods.size == 1 -> previousPeriod(periods[0])
                    ?.let { it to periods[0] }
                else -> currentMonth(today).let {
                    previousPeriod(it)!! to it
                }
            }?.let { (a, b) ->
                // Baseline first: the delta reads as the change from the
                // earlier period to the later one.
                if (a.from <= b.from) a to b else b to a
            }
            if (pair == null) {
                return AssistantAnswer.Clarify(
                    "Para comparar necesito dos periodos: por ejemplo " +
                        "\"compara noviembre y diciembre\" o \"este mes " +
                        "o el anterior\"."
                )
            }
            // The subject resolves like any other query: a single
            // entity wins, several ask for clarification, and an
            // unmatched named subject is NOT silently turned into a
            // global spending comparison.
            val subjectHits =
                catMatches.size + tripMatches.size + merchantMatches.size
            if (subjectHits > 1) {
                val kinds = listOf(catMatches, tripMatches, merchantMatches)
                    .count { it.isNotEmpty() }
                val candidates = buildList {
                    catMatches.forEach {
                        add(if (kinds > 1) "la categoría $it" else it)
                    }
                    tripMatches.forEach {
                        add(if (kinds > 1) "el viaje $it" else it)
                    }
                    merchantMatches.forEach {
                        add(if (kinds > 1) "el comercio $it" else it)
                    }
                }
                return AssistantAnswer.Ambiguous("entidad", candidates)
            }
            val subject = when {
                catMatches.size == 1 ->
                    categories.first { it.name == catMatches.first() }
                        .let { EntityRef.Category(it.id, it.name) }
                tripMatches.size == 1 ->
                    trips.first { it.name == tripMatches.first() }
                        .let { EntityRef.Trip(it.id, it.name) }
                merchantMatches.size == 1 ->
                    EntityRef.Merchant(merchantMatches.first())
                else -> null
            }
            if (subject == null && term.isNotBlank()) {
                return AssistantAnswer.NotFound(
                    question.trim(),
                    (merchantNames.take(3) + trips.map { it.name }.take(2))
                        .sorted()
                )
            }
            return compareAnswer(expenses, subject, pair.first, pair.second, rates)
        }

        // ---- rankings ----
        if (isCategoryRanking(qPeriods, entityTokens)) {
            return rankingAnswer(
                "categoría", expenses, categories,
                period ?: currentMonth(today), extractLimit(q, 1), rates
            )
        }
        if (isMerchantRanking(qPeriods, entityTokens)) {
            return rankingAnswer(
                "comercio", expenses, categories,
                period ?: currentMonth(today), extractLimit(q, 5), rates
            )
        }

        // ---- explicit entities ----
        // "categoría"/"viaje"/"comercio" in the question restricts the
        // match to that kind; otherwise every kind competes and a
        // cross-kind hit is ambiguous.
        val wantCategory = hasWord(qPeriods, "categoria", entityTokens)
        val wantTrip = hasWord(qPeriods, "viaje", entityTokens)
        val wantMerchant = hasWord(qPeriods, "comercio", entityTokens)
        val catHits = if (wantTrip || wantMerchant) emptyList() else catFuzzy
        val tripHits =
            if (wantCategory || wantMerchant) emptyList() else tripFuzzy
        val merchHits =
            if (wantCategory || wantTrip) emptyList() else merchFuzzy
        val totalHits = catHits.size + tripHits.size + merchHits.size

        when {
            totalHits > 1 -> {
                val kinds =
                    listOf(catHits, tripHits, merchHits).count { it.isNotEmpty() }
                val candidates = buildList {
                    catHits.forEach {
                        add(if (kinds > 1) "la categoría $it" else it)
                    }
                    tripHits.forEach {
                        add(if (kinds > 1) "el viaje $it" else it)
                    }
                    merchHits.forEach {
                        add(if (kinds > 1) "el comercio $it" else it)
                    }
                }
                return AssistantAnswer.Ambiguous("entidad", candidates)
            }
            catHits.size == 1 -> {
                val cat = categories.first { it.name == catHits.first() }
                return categoryTotal(
                    expenses, cat, period, rates,
                    correctedFrom = if (catMatches.isEmpty()) term else null
                )
            }
            tripHits.size == 1 ->
                return tripTotal(
                    expenses, trips, tripHits.first(), period, rates,
                    correctedFrom = if (tripMatches.isEmpty()) term else null
                )
            merchHits.size == 1 ->
                return merchantTotal(
                    expenses, merchHits.first(), period, rates,
                    correctedFrom = if (merchantMatches.isEmpty()) term else null
                )
            hasWord(qPeriods, "viaje", entityTokens) -> return AssistantAnswer.Ambiguous(
                "viaje",
                trips.map { it.name }.sorted()
            )
        }

        // ---- aggregate questions with no entity ----
        if (looksLikeSpendingQuestion(qPeriods, entityTokens)) {
            if (term.isBlank()) {
                return summaryAnswer(
                    expenses, categories, period ?: currentMonth(today), rates
                )
            }
            return AssistantAnswer.NotFound(
                question.trim(),
                (merchantNames.take(3) + categories.map { it.name }.take(2))
                    .sorted()
            )
        }
        return AssistantAnswer.Unsupported
    }

    private fun tripTotal(
        expenses: List<ExpenseEntity>,
        trips: List<TripEntity>,
        tripName: String,
        period: Period?,
        rates: FxRateMap,
        correctedFrom: String? = null
    ): AssistantAnswer {
        val trip = trips.first { it.name == tripName }
        // FX-01: gasto + reintegros (devolución/reembolso) ligados al
        // viaje — el ingreso ordinario queda fuera siempre.
        val own = expenses.filter {
            it.tripId == trip.id && (it.countsInTotals() || it.isSpendOffset())
        }.let { l -> period?.let { l.inPeriod(it) } ?: l }
        return AssistantAnswer.Trip(
            name = trip.name,
            amounts = own.splitByCurrency(),
            count = own.size,
            periodLabel = period?.label,
            totals = own.convertedNet(rates, zone),
            correctedFrom = correctedFrom
        )
    }

    private fun tripYearBalance(
        expenses: List<ExpenseEntity>,
        trips: List<TripEntity>,
        year: Int
    ): AssistantAnswer {
        val from = yearStartMillis(year)
        val to = yearStartMillis(year + 1)
        val tripsById = trips.associateBy { it.id }
        val rows = expenses
            .filter {
                it.tripId != null &&
                    (it.countsInTotals() || it.isSpendOffset()) &&
                    it.timestamp in from until to
            }
            .groupBy { it.tripId }
            .mapNotNull { (tripId, list) ->
                val name = tripsById[tripId]?.name ?: return@mapNotNull null
                AssistantAnswer.TripYearRow(
                    tripName = name,
                    amounts = list.splitByCurrency(),
                    count = list.size
                )
            }
            // Neutral order: never compare amounts across currencies.
            .sortedBy { it.tripName }
        val spentTotals = mutableMapOf<String, Long>()
        rows.forEach { row ->
            row.amounts.forEach { (currency, money) ->
                spentTotals.merge(currency, money.spentCents, Long::plus)
            }
        }
        return AssistantAnswer.TripYear(
            year = year,
            rows = rows,
            spentTotals = spentTotals
        )
    }

    private fun merchantTotal(
        expenses: List<ExpenseEntity>,
        merchant: String,
        period: Period?,
        rates: FxRateMap,
        correctedFrom: String? = null
    ): AssistantAnswer {
        val own = expenses
            .filter {
                it.merchant == merchant &&
                    (it.countsInTotals() || it.isSpendOffset())
            }
            .let { list ->
                if (period == null) list
                else list.filter { it.timestamp in period.from until period.toExclusive }
            }
        return AssistantAnswer.Merchant(
            name = merchant,
            amounts = own.splitByCurrency(),
            count = own.size,
            periodLabel = period?.label ?: "en todo tu historial",
            totals = own.convertedNet(rates, zone),
            correctedFrom = correctedFrom
        )
    }

    /** Entity being compared — null means overall spending. */
    private sealed interface EntityRef {
        data class Category(val id: Long, val name: String) : EntityRef
        data class Merchant(val name: String) : EntityRef
        data class Trip(val id: Long, val name: String) : EntityRef
    }

    private fun List<ExpenseEntity>.inPeriod(p: Period): List<ExpenseEntity> =
        filter { it.timestamp in p.from until p.toExclusive }

    private fun List<ExpenseEntity>.spendable(): List<ExpenseEntity> =
        filter { it.countsInTotals() || it.isSpendOffset() }

    private fun List<ExpenseEntity>.forSubject(s: EntityRef?): List<ExpenseEntity> =
        when (s) {
            null -> this
            is EntityRef.Category -> filter { it.categoryId == s.id }
            is EntityRef.Merchant -> filter { it.merchant == s.name }
            is EntityRef.Trip -> filter { it.tripId == s.id }
        }

    private fun subjectLabel(s: EntityRef?): String = when (s) {
        null -> "gasto total"
        is EntityRef.Category -> "gasto en ${s.name}"
        is EntityRef.Merchant -> "gasto en ${s.name}"
        is EntityRef.Trip -> "gasto en el viaje ${s.name}"
    }

    // ---- categories ----

    private fun categoryTotal(
        expenses: List<ExpenseEntity>,
        cat: CategoryEntity,
        period: Period?,
        rates: FxRateMap,
        correctedFrom: String? = null
    ): AssistantAnswer {
        val own = expenses
            .filter { it.categoryId == cat.id }
            .spendable()
            .let { l -> period?.let { l.inPeriod(it) } ?: l }
        return AssistantAnswer.Category(
            name = cat.name,
            amounts = own.splitByCurrency(),
            totals = own.convertedNet(rates, zone),
            count = own.size,
            periodLabel = period?.label ?: "en todo tu historial",
            correctedFrom = correctedFrom
        )
    }

    // ---- rankings ----

    private fun isCategoryRanking(q: String, entityTokens: Set<String>): Boolean =
        hasWord(q, "categoria", entityTokens) &&
            ("mas" in q || "top" in q || "mayor" in q)

    private fun isMerchantRanking(q: String, entityTokens: Set<String>): Boolean =
        (hasWord(q, "comercio", entityTokens) || "donde" in q) &&
            ("mas" in q || "top" in q || "mayor" in q)

    private fun extractLimit(q: String, default: Int): Int =
        Regex("\\b(\\d{1,2})\\b").find(q)?.value?.toInt()
            ?.takeIf { it !in 1900..2099 }
            ?: default

    private fun rankingAnswer(
        kind: String,
        expenses: List<ExpenseEntity>,
        categories: List<CategoryEntity>,
        period: Period,
        limit: Int,
        rates: FxRateMap
    ): AssistantAnswer {
        val base = expenses.inPeriod(period).spendable()
        val allRows: List<AssistantAnswer.RankRow> = when (kind) {
            "categoría" -> {
                val catMap = categories.associateBy { it.id }
                base.groupBy { it.categoryId }
                    .map { (id, l) ->
                        AssistantAnswer.RankRow(
                            name = id?.let { catMap[it]?.name } ?: "Sin categoría",
                            totals = l.convertedNet(rates, zone),
                            count = l.size
                        )
                    }
            }
            else -> base.groupBy { it.merchant?.trim() ?: "Desconocido" }
                .map { (name, l) ->
                    AssistantAnswer.RankRow(
                        name = name,
                        totals = l.convertedNet(rates, zone),
                        count = l.size
                    )
                }
        }.sortedByDescending { it.totals.knownCents }
        return AssistantAnswer.Ranking(
            kind = kind,
            rows = allRows.take(limit),
            periodLabel = period.label,
            limit = limit,
            // A missing conversion anywhere in the period can reorder
            // the ranking — the order is reported as non-definitive.
            partial = allRows.any { it.totals.missingCount > 0 }
        )
    }

    // ---- period summaries ----

    private fun summaryAnswer(
        expenses: List<ExpenseEntity>,
        categories: List<CategoryEntity>,
        period: Period,
        rates: FxRateMap
    ): AssistantAnswer {
        val inP = expenses.inPeriod(period)
        val spend = inP.spendable()
        val settled = inP.filter { it.countsInTotals() }
        // Average over the CONVERTIBLE purchases only: mixing missing-
        // rate items into the count would understate the mean.
        val convertibleCount = settled.count { e ->
            AmountConverter.convert(
                e.amountCents, e.currency, FxDates.of(e, zone), rates
            ) !is AmountConverter.Converted.Missing
        }
        val gross = inP.convertedGross(rates, zone)
        val catMap = categories.associateBy { it.id }
        return AssistantAnswer.Summary(
            periodLabel = period.label,
            net = inP.convertedNet(rates, zone),
            gross = gross,
            offsets = inP.convertedOffsets(rates, zone),
            expenseCount = settled.size,
            movementCount = inP.size,
            averageCents =
                if (convertibleCount > 0) gross.knownCents / convertibleCount
                else null,
            averagePartial = gross.missingCount > 0,
            byCategory = spend.groupBy { it.categoryId }
                .map { (id, l) ->
                    AssistantAnswer.RankRow(
                        name = id?.let { catMap[it]?.name } ?: "Sin categoría",
                        totals = l.convertedNet(rates, zone),
                        count = l.size
                    )
                }
                .sortedByDescending { it.totals.knownCents },
            byMerchant = settled.groupBy { it.merchant?.trim() ?: "Desconocido" }
                .map { (name, l) ->
                    AssistantAnswer.RankRow(
                        name = name,
                        totals = l.convertedNet(rates, zone),
                        count = l.size
                    )
                }
                .sortedByDescending { it.totals.knownCents }
        )
    }

    // ---- comparisons ----

    private fun isCompareIntent(q: String, entityTokens: Set<String>): Boolean =
        COMPARE_WORDS.any { hasWord(q, it, entityTokens) }

    internal data class PeriodParse(
        val periods: List<Period>,
        /** A month could not be bound to a year while year tokens
         *  exist in the question — the association needs the user's
         *  clarification instead of a guess. */
        val ambiguousYear: Boolean = false,
        /** "el anterior" had no sibling period to resolve its
         *  granularity against — clarify instead of guessing. */
        val ambiguousRelative: Boolean = false
    )

    /** (end position, month number, bound year?) for every month
     *  mention; the year binds when it directly follows the month
     *  ("enero 2026", "enero de 2026", "enero en 2026"). */
    private fun monthMentions(q: String): List<Triple<Int, Int, Int?>> {
        val years = YEAR_REGEX.findAll(q).toList()
        return MONTHS.flatMap { (name, m) ->
            "\\b$name\\b".toRegex().findAll(q).map { match ->
                val bound = years.firstOrNull { y ->
                    y.range.first > match.range.last &&
                        q.substring(match.range.last + 1, y.range.first)
                            .matches(Regex("\\s*(de|en)?\\s*"))
                }?.value?.toInt()
                Triple(match.range.last, m, bound)
            }
        }
    }

    /** Two periods in mention order for "compara X y Y" / "X o Y".
     *  Each month keeps its own year; a standalone year qualifies the
     *  months around it, and an unbindable month asks for clarity. */
    internal fun extractPeriods(q: String, today: LocalDate): PeriodParse {
        val found = mutableListOf<Pair<Int, Period>>()
        var ambiguous = false
        Regex("\\beste\\s+mes\\b").findAll(q).forEach {
            found += it.range.first to monthPeriod(YearMonth.from(today))
        }
        // "el anterior" defers to the period it pairs with: it is
        // resolved below once every sibling anchor is known — a bare
        // "anterior" would wrongly catch "año anterior" anyway.
        val deferredAnterior = mutableListOf<Int>()
        Regex("\\bmes\\s+(pasado|anterior)\\b").findAll(q).forEach {
            found += it.range.first to
                monthPeriod(YearMonth.from(today).minusMonths(1))
        }
        Regex("\\b(?:el|del)\\s+anterior\\b").findAll(q).forEach {
            deferredAnterior += it.range.first
        }
        Regex("\\beste\\s+ano\\b").findAll(q).forEach {
            found += it.range.first to yearPeriod(today.year)
        }
        Regex("\\bano\\s+pasado\\b|\\bano\\s+anterior\\b").findAll(q).forEach {
            found += it.range.first to yearPeriod(today.year - 1)
        }
        val yearMatches = YEAR_REGEX.findAll(q).toList()
        val months = monthMentions(q)
        val boundYears = months.mapNotNull { it.third }.toSet()
        val leftoverYears = yearMatches.filter {
            it.value.toInt() !in boundYears
        }
        val lastMonth = months.lastOrNull()
        // A trailing qualifier applies to the whole enumeration
        // ("enero y febrero de 2025").
        val trailingYear = months.lastOrNull { it.third != null }?.third
        months.forEach { (end, m, bound) ->
            val y = bound
                // Shared trailing year only qualifies earlier months.
                ?: trailingYear?.takeIf { end < (lastMonth?.first ?: 0) }
                // A standalone year after the month ("enero, 2025") or
                // leading the whole phrase ("en 2025, enero y febrero").
                ?: leftoverYears.firstOrNull { it.range.first > end }
                    ?.value?.toInt()
                ?: leftoverYears.firstOrNull {
                    it.range.last < (months.firstOrNull()?.first ?: 0)
                }?.value?.toInt()
                ?: run {
                    if (yearMatches.isNotEmpty()) ambiguous = true
                    if (m <= today.monthValue) today.year else today.year - 1
                }
            found += end to monthPeriod(YearMonth.of(y, m))
        }
        // A standalone year only counts as a period when the question
        // mentions no month — otherwise it binds to the month.
        if (months.isEmpty()) {
            yearMatches.forEach {
                found += it.range.first to yearPeriod(it.value.toInt())
            }
        }
        // "el anterior" copies the granularity of its closest anchor:
        // a year anchor makes it the previous year ("este año y el
        // anterior"), a month anchor the previous month. Without an
        // anchor there is nothing honest to resolve → clarify.
        var unresolvedRelative = false
        deferredAnterior.forEach { pos ->
            val sibling = found.filter { it.first < pos }
                .maxByOrNull { it.first }?.second
                ?: found.minByOrNull { it.first }?.second
            when {
                sibling?.year != null ->
                    found += pos to yearPeriod(sibling.year - 1)
                sibling?.yearMonth != null ->
                    found += pos to
                        monthPeriod(sibling.yearMonth.minusMonths(1))
                else -> unresolvedRelative = true
            }
        }
        return PeriodParse(
            periods = found
                .distinctBy { it.second.from }
                .sortedBy { it.first }
                .map { it.second }
                .take(2),
            ambiguousYear = ambiguous,
            ambiguousRelative = unresolvedRelative
        )
    }

    private fun previousPeriod(p: Period): Period? =
        p.yearMonth?.let { monthPeriod(it.minusMonths(1)) }
            ?: p.year?.let { yearPeriod(it - 1) }

    private fun compareAnswer(
        expenses: List<ExpenseEntity>,
        subject: EntityRef?,
        a: Period,
        b: Period,
        rates: FxRateMap
    ): AssistantAnswer {
        val ta = expenses.inPeriod(a).forSubject(subject)
            .convertedNet(rates, zone)
        val tb = expenses.inPeriod(b).forSubject(subject)
            .convertedNet(rates, zone)
        val diff = tb.knownCents - ta.knownCents
        // Percent only over a meaningful, fully-resolved baseline.
        val pct = if (ta.knownCents != 0L && ta.complete && tb.complete) {
            diff.toDouble() / ta.knownCents * 100.0
        } else {
            null
        }
        return AssistantAnswer.Compare(
            subject = subjectLabel(subject),
            first = AssistantAnswer.PeriodSide(a.label, ta),
            second = AssistantAnswer.PeriodSide(b.label, tb),
            diffCents = diff,
            pctChange = pct,
            partial = !ta.complete || !tb.complete
        )
    }

    // ---- budgets ----

    private fun isBudgetQuestion(q: String, entityTokens: Set<String>): Boolean =
        hasWord(q, "presupuesto", entityTokens) || hasWord(q, "limite", entityTokens)

    private suspend fun budgetAnswer(
        expenses: List<ExpenseEntity>,
        categories: List<CategoryEntity>,
        catMatches: List<String>,
        q: String,
        period: Period?,
        today: LocalDate,
        rates: FxRateMap
    ): AssistantAnswer {
        // Budget semantics = dashboard: monthly net spending vs the
        // category's budgetCents; the period defaults to this month.
        if (period != null && period.yearMonth == null) {
            // Budgets are MONTHLY — a year (or any non-month span)
            // must never be silently compared against one month.
            return AssistantAnswer.Clarify(
                "Los presupuestos son mensuales — dime un mes concreto" +
                    " (por ejemplo \"presupuesto en diciembre\")" +
                    " y te digo cuánto queda."
            )
        }
        val p = period ?: currentMonth(today)
        val withBudget = categories.filter { (it.budgetCents ?: 0) > 0 }
        if (withBudget.isEmpty()) {
            return AssistantAnswer.Clarify(
                "No tienes ningún presupuesto configurado. " +
                    "Puedes asignar uno en cada categoría."
            )
        }
        fun row(cat: CategoryEntity) = AssistantAnswer.BudgetRow(
            name = cat.name,
            budgetCents = cat.budgetCents!!,
            net = expenses.inPeriod(p)
                .filter { it.categoryId == cat.id }
                .convertedNet(rates, zone)
        )
        val wantsExceeded = "superado" in q || "pasado" in q || "excedido" in q
        val wantsNear = "cerca" in q || "acerc" in q || "limite" in q
        val allRows = withBudget.map(::row).sortedBy { it.name }
        // Filtered views list only CERTAIN verdicts — a row awaiting
        // FX rates is reported as pending, never as a confirmed
        // crossing or a clean remaining amount (BudgetAlerts policy).
        val rows = when {
            wantsExceeded ->
                allRows.filter { it.exceeded && !it.undetermined }
            wantsNear ->
                allRows.filter { it.nearLimit && !it.undetermined }
            else -> allRows
        }
        val pending =
            if (wantsExceeded || wantsNear) {
                allRows.count { it.undetermined }
            } else {
                0
            }
        if (catMatches.size == 1) {
            val cat = categories.first { it.name == catMatches.first() }
            if ((cat.budgetCents ?: 0) <= 0) {
                return AssistantAnswer.Clarify(
                    "La categoría **${cat.name}** no tiene presupuesto asignado."
                )
            }
            return AssistantAnswer.Budget(row(cat), p.label)
        }
        return AssistantAnswer.BudgetOverview(
            rows = rows,
            periodLabel = p.label,
            onlyExceeded = wantsExceeded,
            onlyNearLimit = wantsNear,
            pendingCount = pending
        )
    }

    private fun List<ExpenseEntity>.splitByCurrency(): Map<String, Money> =
        groupBy { it.currency }
            .mapValues { (_, list) ->
                Money(
                    spentCents = list.expenseCents(),
                    refundedCents = list.incomeCents()
                )
            }

    /**
     * Resolves names against the question. A name is "typed" when the
     * question contains it verbatim and a "container" match when the
     * name itself contains the extracted term. The result is a single
     * name to resolve or several candidates for a clarification:
     * - "Amazon Fresh" → {Amazon Fresh} (typed; the generic name is
     *   absorbed)
     * - "Amazon" → {Amazon, Amazon Fresh} (ambiguous, asks which one)
     * - "ferry" → {FerryLine} (partial term match)
     */
    private fun nameMatches(
        normalizedQuestion: String,
        names: List<String>,
        term: String,
        markers: Set<String>
    ): List<String> {
        val tokens = normalizedQuestion.split(" ")
        val typed = names.filter {
            it.isNotBlank() && entityOccurrence(tokens, it, markers)
        }
        // If the user wrote several names verbatim, the longest absorbs
        // the ones contained in it ("amazon fresh" absorbs "amazon");
        // two unrelated names stay ambiguous.
        val typedBest = if (typed.size <= 1) {
            typed
        } else {
            val longest = typed.maxBy { it.length }
            if (typed.all { normalize(longest).contains(normalize(it)) }) {
                listOf(longest)
            } else {
                return typed.sortedByDescending { it.length }
            }
        }
        val container = if (term.isNotBlank()) {
            names.filter {
                normalize(it).contains(term) &&
                    // A lexicon-named entity ("Mayo") needs its marker
                    // here too — the partial-match fallback can't
                    // claim an unmarked month/intent word either.
                    (!isLexiconName(it) || entityOccurrence(tokens, it, markers))
            }
        } else {
            emptyList()
        }
        val resolution = typedBest.ifEmpty { container }.distinct()
        if (resolution.size <= 1) {
            val single = resolution.firstOrNull() ?: return emptyList()
            val all = (typed + container).distinct()
            return if (all.all { normalize(single).contains(normalize(it)) }) {
                listOf(single)
            } else {
                all.sortedByDescending { it.length }
            }
        }
        return resolution.sortedByDescending { it.length }
    }

    /**
     * A name occurs as a delimited token span in the question — never
     * as a substring of another word ("bajo" does not match inside
     * "trabajo"). A single-token name that is itself intent vocabulary
     * ("bajo", "mayo", "gasto") counts only when the question marks
     * the entity kind explicitly ("la categoría Bajo") — an
     * independent intent-word occurrence is not claimed by the entity.
     */
    private fun entityOccurrence(
        tokens: List<String>,
        name: String,
        markers: Set<String>
    ): Boolean {
        val nt = normalize(name).split(" ").filter { it.isNotBlank() }
        if (nt.isEmpty()) return false
        val lexiconName = isLexiconName(name)
        return tokens.windowed(nt.size).mapIndexed { i, w -> i to w }
            .any { (i, w) -> w == nt && (!lexiconName || markedBefore(tokens, i, markers)) }
    }

    /** A single-token entity name that is itself intent or month
     *  vocabulary ("Mayo", "Bajo", "gasto"). */
    private fun isLexiconName(name: String): Boolean =
        normalize(name).split(" ")
            .filter { it.isNotBlank() }
            .singleOrNull() in INTENT_LEXICON

    /** The kind marker precedes the name, allowing only articles and
     *  prepositions between ("la categoría de Bajo"). */
    private fun markedBefore(
        tokens: List<String>,
        pos: Int,
        markers: Set<String>
    ): Boolean {
        val skip = setOf("de", "del", "la", "el", "los", "las", "mi", "mis")
        var i = pos - 1
        while (i >= 0 && tokens[i] in skip) i--
        return i >= 0 && tokens[i] in markers
    }

    /**
     * What's left of the question after dropping question words, time
     * references and stopwords — the term the user is asking about.
     */
    internal fun extractTerm(
        normalizedQuestion: String,
        entityTokens: Set<String> = emptySet(),
        markers: Set<String> = emptySet()
    ): String {
        val tokens = normalizedQuestion.split(" ")
        return tokens.mapIndexedNotNull { i, it ->
            when {
                it.isBlank() || it in STOPWORDS || YEAR_REGEX.matches(it) -> null
                // A real entity name word is kept — unless it is also
                // intent/month vocabulary with no kind marker before
                // its occurrence ("gasté en mayo" reads as the month).
                it in entityTokens &&
                    (it !in INTENT_LEXICON ||
                        markedBefore(tokens, i, markers)) -> it
                monthOf(it) == null -> it
                else -> null
            }
        }.joinToString(" ").trim()
    }

    private fun looksLikeSpendingQuestion(
        q: String,
        entityTokens: Set<String>
    ): Boolean =
        listOf(
            "cuanto", "cuantos", "cuantas", "gaste", "gasto", "gastos",
            "llevo", "total", "balance", "resumen", "resumeme",
            "movimiento", "movimientos", "compra", "compras",
            "media", "promedio", "desglose", "desglosa"
        ).any { hasWord(q, it, entityTokens) }

    internal fun extractYear(q: String, today: LocalDate): Int? {
        Regex("\\b(19|20)\\d{2}\\b").find(q)?.let { return it.value.toInt() }
        if ("ano pasado" in q) return today.year - 1
        if ("este ano" in q) return today.year
        return null
    }

    /**
     * Month without a year resolves to its most recent occurrence:
     * the current year when the month already started this year,
     * otherwise the previous year. Explicit and unit-testable.
     */
    internal fun extractPeriod(
        q: String,
        today: LocalDate,
        entityTokens: Set<String> = emptySet()
    ): Period? {
        val explicitYear = Regex("\\b(19|20)\\d{2}\\b").find(q)?.value?.toInt()
        when {
            "mes pasado" in q || "mes anterior" in q -> return monthPeriod(
                YearMonth.from(today.minusMonths(1))
            )
            "este mes" in q -> return monthPeriod(YearMonth.from(today))
            ("ano pasado" in q || "ano anterior" in q) &&
                explicitYear == null ->
                return yearPeriod(today.year - 1)
            "este ano" in q && explicitYear == null ->
                return yearPeriod(today.year)
            explicitYear != null && monthOf(q, entityTokens) == null ->
                return yearPeriod(explicitYear)
        }
        val month = monthOf(q, entityTokens) ?: return null
        // Prefer the year written next to the month itself, then the
        // question's explicit year, then the most recent occurrence.
        val boundYear = monthMentions(q).firstOrNull()?.third
        val year = boundYear ?: explicitYear
            ?: if (month <= today.monthValue) today.year else today.year - 1
        return monthPeriod(YearMonth.of(year, month))
    }

    private fun monthOf(q: String, entityTokens: Set<String> = emptySet()): Int? {
        MONTHS.entries.firstOrNull { (name, _) ->
            "\\b$name\\b".toRegex().containsMatchIn(q)
        }?.let { return it.value }
        // Typo tier: a token within a single edit of a month name.
        // Lexicon tokens ("mayor") and real entity names never
        // fuzzy-match ("mayo"), and two candidate months resolve to
        // none — never a silent wrong month.
        val fuzzy = q.split(" ")
            .filter {
                it.length >= 5 && it !in INTENT_LEXICON &&
                    it !in entityTokens
            }
            .flatMap { tok ->
                MONTHS.entries.filter { (name, _) ->
                    levenshtein(tok, name, 1) <= 1
                }.map { it.value }
            }
            .distinct()
        return fuzzy.singleOrNull()
    }

    private fun monthPeriod(ym: YearMonth): Period {
        val from = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val to = ym.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val label = "en " + ym.format(monthYearFmt).lowercase()
        return Period(from, to, label, yearMonth = ym)
    }

    private fun yearPeriod(year: Int): Period =
        Period(
            from = yearStartMillis(year),
            toExclusive = yearStartMillis(year + 1),
            label = "en $year",
            year = year
        )

    private fun currentMonth(today: LocalDate): Period =
        monthPeriod(YearMonth.from(today))

    private fun yearStartMillis(year: Int): Long =
        LocalDate.of(year, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()

    private fun List<ExpenseEntity>.expenseCents(): Long =
        filter { it.countsInTotals() }.sumOf { it.amountCents }

    /** Reintegros que rebajan el gasto neto — nunca el ingreso ordinario. */
    private fun List<ExpenseEntity>.incomeCents(): Long =
        filter { it.isSpendOffset() }.sumOf { it.amountCents }

    internal fun normalize(text: String): String =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "")
            .replace(Regex("[^a-z0-9]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * Intent keyword detection with typo forgiveness: a literal word
     * inside a question token (never inside a real entity-name token —
     * "bajo" does not fire within a category "Trabajo" — unless that
     * token is itself intent vocabulary: an entity named "Bajo" does
     * not silence a literally written "bajó"), or one token within a
     * single edit of a word of at least 5 chars. Lexicon tokens and
     * words of real entity names are never fuzzy candidates, so
     * neither "mayor" nor a merchant "Rubio" can be read as a typo of
     * another keyword ("mayo" / "subió").
     */
    private fun hasWord(q: String, word: String, entityTokens: Set<String>): Boolean =
        q.split(" ").any {
            word in it && (it !in entityTokens || it in INTENT_LEXICON)
        } || (word.length >= 5 && q.split(" ").any {
            it.length >= 4 && it !in INTENT_LEXICON &&
                it !in entityTokens && levenshtein(it, word, 1) <= 1
        })

    /**
     * Resolved entity-name spans replaced by spaces (positions kept, so
     * year binding still sees the original layout). Only the FIRST
     * occurrence of each name is masked — a second, independent month
     * mention survives as a period.
     */
    private fun maskNames(q: String, names: List<String>): String {
        var masked = q
        names.map { normalize(it) }
            .filter { it.isNotBlank() }
            .sortedByDescending { it.length }
            .forEach { n ->
                masked = masked.replaceFirst(n, " ".repeat(n.length))
            }
        return masked
    }

    /**
     * Typo-forgiving name match, used only after the exact path finds
     * nothing: term (or one of its tokens) within a small edit distance
     * of a name or one of its words. Several candidates stay several —
     * the caller turns them into a clarification, never a silent pick.
     */
    private fun fuzzyNames(term: String, names: List<String>): List<String> {
        if (term.length < 4) return emptyList()
        val maxDist = if (term.length >= 8) 2 else 1
        val tokens = term.split(" ").filter { it.length >= 4 }
        return names.filter { name ->
            val n = normalize(name)
            levenshtein(term, n, maxDist) <= maxDist ||
                n.split(" ").any { w ->
                    w.length >= 4 && tokens.any { t ->
                        levenshtein(t, w, 1) <= 1
                    }
                }
        }
    }

    /**
     * Canonical phrasing — the source of truth every variant must keep
     * fact-identical to. AnswerComposer alternatives are appended the
     * same correction note when a typo-tolerant name was resolved.
     */
    private fun render(answer: AssistantAnswer): String =
        renderCanonical(answer) + correctionNote(answer)

    private fun renderCanonical(answer: AssistantAnswer): String = when (answer) {
        is AssistantAnswer.Merchant -> {
            val eurHint = totalsLine(answer.totals)
            if (answer.amounts.isEmpty()) {
                "No tienes movimientos en **${answer.name}** ${answer.periodLabel}."
            } else if (answer.amounts.size == 1) {
                val (cur, m) = answer.amounts.entries.first()
                buildString {
                    append("En **${answer.name}** llevas gastados ")
                    append("**${formatCents(m.spentCents, cur)}**")
                    append(" ${answer.periodLabel} (${answer.count} movimientos).")
                    if (m.refundedCents > 0) {
                        append(" Con ${formatCents(m.refundedCents, cur)} devueltos, ")
                        append("el neto son **${formatCents(m.netCents, cur)}**.")
                    }
                    append(eurHint)
                }
            } else {
                "En **${answer.name}** llevas gastados " +
                    "${answer.periodLabel} (${answer.count} movimientos):\n" +
                    multiCurrencyLines(answer.amounts) + eurHint
            }
        }

        is AssistantAnswer.Trip -> {
            val eurHint = totalsLine(answer.totals)
            val whenLabel = answer.periodLabel ?: ""
            if (answer.amounts.isEmpty()) {
                "El viaje **${answer.name}** no tiene gastos asociados" +
                    (if (whenLabel.isEmpty()) " todavía." else " $whenLabel.")
            } else if (answer.amounts.size == 1) {
                val (cur, m) = answer.amounts.entries.first()
                "**${answer.name}**: gastado " +
                    "**${formatCents(m.spentCents, cur)}**$whenLabel " +
                    "(${answer.count} movimientos)." + eurHint
            } else {
                "**${answer.name}**$whenLabel " +
                    "(${answer.count} movimientos):\n" +
                    multiCurrencyLines(answer.amounts) + eurHint
            }
        }

        is AssistantAnswer.TripYear -> {
            if (answer.rows.isEmpty()) {
                "No hay gastos de viajes registrados en ${answer.year}."
            } else {
                val total = answer.spentTotals.sortedCurrencies()
                    .joinToString(" + ") { (cur, spent) -> "**${formatCents(spent, cur)}**" }
                val detail = answer.rows.joinToString("; ") { r ->
                    "${r.tripName}: " + r.amounts.sortedCurrencies()
                        .joinToString(" / ") { (cur, m) ->
                            "gastado ${formatCents(m.spentCents, cur)}"
                        }
                }
                "Viajes en **${answer.year}**: gastado total $total.\n$detail"
            }
        }

        is AssistantAnswer.Category -> {
            val t = answer.totals
            val eurLine = totalsLine(t)
            if (answer.amounts.isEmpty()) {
                "No tienes gastos en la categoría **${answer.name}** ${answer.periodLabel}."
            } else if (answer.amounts.size == 1 && !t.hasConverted) {
                val (cur, m) = answer.amounts.entries.first()
                buildString {
                    append("En **${answer.name}** llevas gastados ")
                    append("**${formatCents(m.spentCents, cur)}**")
                    append(" ${answer.periodLabel} (${answer.count} movimientos).")
                    if (m.refundedCents > 0) {
                        append(" Con ${formatCents(m.refundedCents, cur)} devueltos,")
                        append(" el neto son **${formatCents(m.netCents, cur)}**.")
                    }
                    if (t.missingCount > 0) {
                        append(" Además hay ${t.missingCount} movimiento(s) en otra")
                        append(" divisa sin tipo de cambio — no los puedo sumar.")
                    }
                }
            } else {
                "En **${answer.name}** llevas gastados " +
                    "${answer.periodLabel} (${answer.count} movimientos):\n" +
                    multiCurrencyLines(answer.amounts) + eurLine
            }
        }

        is AssistantAnswer.Ranking -> {
            if (answer.rows.isEmpty()) {
                "No hay movimientos de gasto ${answer.periodLabel}."
            } else {
                buildString {
                    append(
                        if (answer.kind == "categoría") {
                            "Categorías con más gasto ${answer.periodLabel}:\n"
                        } else {
                            "Comercios donde más gastaste ${answer.periodLabel}:\n"
                        }
                    )
                    answer.rows.forEachIndexed { i, r ->
                        append("${i + 1}. **${r.name}** — ")
                        append("**${r.totals.display { formatCents(it) }}** ")
                        append("(${r.count} movimientos)\n")
                    }
                    if (answer.partial) {
                        append("(orden parcial: hay movimientos sin tipo ")
                        append("de cambio — el orden puede cambiar)")
                    }
                }.trimEnd()
            }
        }

        is AssistantAnswer.Summary -> {
            if (answer.expenseCount == 0 && answer.movementCount == 0) {
                "No tienes movimientos ${answer.periodLabel}."
            } else {
                buildString {
                    append("Resumen ${answer.periodLabel}:\n")
                    append("· Neto: **${answer.net.display { formatCents(it) }}**\n")
                    append("· Gasto bruto: ${answer.gross.display { formatCents(it) }}\n")
                    if (answer.offsets.knownCents > 0 || answer.offsets.missingCount > 0) {
                        append(
                            "· Devoluciones y reembolsos: " +
                                "${answer.offsets.display { formatCents(it) }}\n"
                        )
                    }
                    append("· ${answer.expenseCount} gastos")
                    answer.averageCents?.let {
                        append(" · media por gasto: ")
                        append(
                            if (answer.averagePartial) "≈ **${formatCents(it)}**"
                            else "**${formatCents(it)}**"
                        )
                        if (answer.averagePartial) append(" (parcial)")
                    }
                    if (answer.byCategory.isNotEmpty()) {
                        append("\nPor categoría: ")
                        append(
                            answer.byCategory.take(5).joinToString(", ") { r ->
                                "${r.name} ${r.totals.display { formatCents(it) }}"
                            }
                        )
                    }
                    append(".")
                }
            }
        }

        is AssistantAnswer.Compare -> buildString {
            append("Comparando tu ${answer.subject}:\n")
            append("· ${answer.first.label.trimStart()}: ")
            append(answer.first.totals.display { formatCents(it) } + "\n")
            append("· ${answer.second.label.trimStart()}: ")
            append(answer.second.totals.display { formatCents(it) } + "\n")
            val sign = if (answer.diffCents >= 0) "+" else "−"
            if (answer.partial) {
                // Missing FX on either side can move the difference in
                // EITHER direction (a missing refund raises the net) —
                // the known figure is never presented as definitive.
                append("Diferencia conocida: ")
                append("**$sign${formatCents(kotlin.math.abs(answer.diffCents))}**")
            } else {
                append("Diferencia: ")
                append("**$sign${formatCents(kotlin.math.abs(answer.diffCents))}**")
            }
            answer.pctChange?.let {
                append(" (${if (it >= 0) "+" else "−"}${"%.0f".format(kotlin.math.abs(it))}%)")
            }
            if (answer.second.totals.knownCents == 0L &&
                answer.first.totals.knownCents == 0L
            ) {
                if (answer.partial) {
                    append(" — no se puede calcular: hay movimientos")
                    append(" sin tipo de cambio")
                } else {
                    append(" — no hay gasto registrado en ninguno")
                    append(" de los dos periodos")
                }
            } else if (answer.pctChange == null && !answer.partial) {
                append(" — sin base suficiente para el porcentaje")
            }
            if (answer.partial) {
                append("\n(parcial: hay movimientos sin tipo de cambio —")
                append(" la diferencia puede variar en cualquier dirección)")
            }
            append(".")
        }

        is AssistantAnswer.Budget -> {
            val r = answer.row
            buildString {
                append("Presupuesto de **${r.name}** ${answer.periodLabel}: ")
                append("**${formatCents(r.budgetCents)}**. ")
                append("Llevas ${r.net.display { formatCents(it) }}")
                when {
                    r.undetermined -> append(
                        " — pero faltan tipos de cambio: no puedo confirmar" +
                            " cuánto queda ni si ya lo superaste."
                    )
                    // Certain crossing with pending spend: the known
                    // remainder/overspend is only a BOUND, never exact.
                    r.exceeded && r.partial -> append(
                        " — superado al menos por" +
                            " **${formatCents(-r.remainingCents)}** (parcial)."
                    )
                    r.exceeded -> append(
                        " — superado por **${formatCents(-r.remainingCents)}**."
                    )
                    r.nearLimit && r.partial -> append(
                        " — quedan como máximo" +
                            " **${formatCents(r.remainingCents)}**" +
                            " (más del 80% usado, parcial)."
                    )
                    r.nearLimit -> append(
                        " — te quedan **${formatCents(r.remainingCents)}** " +
                            "(más del 80% usado)."
                    )
                    else -> append(
                        " — te quedan **${formatCents(r.remainingCents)}**."
                    )
                }
            }
        }

        is AssistantAnswer.BudgetOverview -> {
            if (answer.rows.isEmpty() && answer.pendingCount == 0) {
                when {
                    answer.onlyExceeded ->
                        "Ningún presupuesto está superado ${answer.periodLabel}."
                    answer.onlyNearLimit ->
                        "Ninguna categoría se acerca a su límite ${answer.periodLabel}."
                    else ->
                        "No tienes presupuestos configurados."
                }
            } else {
                buildString {
                    if (answer.rows.isEmpty()) {
                        append("Ningún presupuesto confirmado ")
                        append("${answer.periodLabel}.\n")
                    } else {
                        append("Presupuestos ${answer.periodLabel}:\n")
                    }
                    answer.rows.forEach { r ->
                        append("· **${r.name}** ${formatCents(r.budgetCents)}: ")
                        append(r.net.display { formatCents(it) })
                        when {
                            r.undetermined ->
                                append(" — sin confirmar (faltan tipos)")
                            r.exceeded && r.partial -> append(
                                " — superado ≥" +
                                    " ${formatCents(-r.remainingCents)} (parcial)"
                            )
                            r.exceeded ->
                                append(" — superado ${formatCents(-r.remainingCents)}")
                            r.nearLimit && r.partial -> append(
                                " — ≥80%, quedan ≤" +
                                    " ${formatCents(r.remainingCents)} (parcial)"
                            )
                            r.nearLimit -> append(" — ≥80%, quedan ${formatCents(r.remainingCents)}")
                            else -> append(" — quedan ${formatCents(r.remainingCents)}")
                        }
                        append("\n")
                    }
                    if (answer.pendingCount > 0) {
                        append("· ${answer.pendingCount} presupuesto(s) ")
                        append("sin confirmar — faltan tipos de cambio.")
                    }
                }.trimEnd()
            }
        }

        is AssistantAnswer.Clarify -> answer.message

        is AssistantAnswer.Ambiguous ->
            if (answer.candidates.isEmpty()) {
                "No tengo ${answer.term}s registrados todavía."
            } else {
                "¿A cuál te refieres: ${answer.candidates.joinToString(" o ")}?"
            }

        AssistantAnswer.AskYear ->
            "¿De qué año quieres el balance de viajes? " +
                "Por ejemplo: \"balance de viajes de 2024\"."

        is AssistantAnswer.NotFound -> buildString {
            append("No encuentro \"${answer.term}\" en tu historial.")
            if (answer.candidates.isNotEmpty()) {
                // La lista mezcla comercios, categorías y viajes —
                // la etiqueta no puede llamarlos solo comercios.
                append(" Sugerencias: ${answer.candidates.joinToString(", ")}.")
            }
        }

        AssistantAnswer.Unsupported ->
            "Todavía no sé responder eso sin consultar más datos. " +
                "Por ahora puedo calcular: cuánto gastaste en un comercio " +
                "o categoría (\"¿cuánto gasté en gasolina este mes?\"), " +
                "cuánto llevas en un viaje, resúmenes de un periodo " +
                "(\"resúmeme mis gastos de noviembre\"), comparaciones " +
                "(\"¿gasté más este mes o el anterior?\"), tus presupuestos " +
                "y el balance de tus viajes en un año."
    }

    companion object {
        private val YEAR_REGEX = Regex("(19|20)\\d{2}")

        /** EUR first, then alphabetical — deterministic ordering. */
        internal fun <V> Map<String, V>.sortedCurrencies(): List<Map.Entry<String, V>> =
            entries.sortedBy { if (it.key == "EUR") "" else it.key }

        /**
         * "gastado X, devueltos Y, neto Z" for one currency — refunds are
         * only spelled out when they exist.
         */
        internal fun moneyPhrase(currency: String, m: Money): String = buildString {
            append("gastado **${formatCents(m.spentCents, currency)}**")
            if (m.refundedCents > 0) {
                append(", devueltos **${formatCents(m.refundedCents, currency)}**")
                append(", neto **${formatCents(m.netCents, currency)}**")
            }
        }

        /**
         * Per-currency breakdown, one line each — never a combined total
         * across currencies.
         */
        internal fun multiCurrencyLines(amounts: Map<String, Money>): String =
            amounts.sortedCurrencies().joinToString("\n") { (cur, m) ->
                "· $cur: ${moneyPhrase(cur, m)}"
            }

        /** EUR-equivalent hint appended when conversion is involved —
         *  empty when every movement is native EUR. */
        internal fun totalsLine(t: ConvertedTotals): String =
            if (!t.hasConverted && t.missingCount == 0) ""
            else "\n≈ **${t.display { formatCents(it) }}** en total" +
                " (referencia BCE)."

        /** Visible typo disclosure — the correction is never silent. */
        internal fun correctionNote(answer: AssistantAnswer): String = when (answer) {
            is AssistantAnswer.Merchant -> note(answer.correctedFrom, answer.name)
            is AssistantAnswer.Category -> note(answer.correctedFrom, answer.name)
            is AssistantAnswer.Trip -> note(answer.correctedFrom, answer.name)
            else -> ""
        }

        private fun note(from: String?, to: String): String =
            if (from.isNullOrBlank()) "" else "\n(«$from» → **$to**)"

        /**
         * Edit distance with early bail-out above [maxDist] — used to
         * forgive typos in keywords, month names and entity names,
         * never to merge two different real names.
         */
        internal fun levenshtein(a: String, b: String, maxDist: Int): Int {
            if (kotlin.math.abs(a.length - b.length) > maxDist) return maxDist + 1
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1) { i }
                var rowMin = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                    if (cur[j] < rowMin) rowMin = cur[j]
                }
                if (rowMin > maxDist) return maxDist + 1
                prev = cur
            }
            return prev[b.length]
        }

        private val STOPWORDS = setOf(
            "cuanto", "cuanta", "cuantos", "cuantas", "gaste", "gasto",
            "gastado", "gastados", "gastamos", "llevo", "lleva", "llevado",
            "llevamos", "en", "el", "la", "los", "las", "de", "del", "al",
            "un", "una", "unos", "unas", "y", "e", "o", "u", "que", "me",
            "se", "lo", "es", "son", "fue", "fueron", "por", "para", "con",
            "sin", "sobre", "este", "esta", "estos", "estas", "ese", "esa",
            "mes", "ano", "anos", "pasado", "pasada", "actual", "viaje",
            "viajes", "comercio", "tienda", "balance", "total", "totales",
            "resumen", "historial", "todo", "toda", "todos", "todas",
            "dame", "dime", "di", "cual", "cuales", "mi", "mis", "tu",
            "tus", "su", "sus", "a", "quiero", "saber", "dinero", "pague",
            "pago", "he", "ha", "hemos", "han", "entre", "durante", "ya",
            "tambien", "como", "mas", "menos", "muy", "hay", "habia",
            "tengo", "tenemos", "neto", "netos", "inverti", "invertido",
            "cuenta", "ver", "muestra", "muestrame", "despues", "antes",
            "hasta", "desde", "cada", "mismo", "misma", "donde", "cuando",
            "favor", "porfavor", "gracias", "hola", "oye", "respondeme",
            "cuentame", "cuentamelo", "dicho", "dime", "vale", "ok",
            // Aggregate-intent vocabulary — never an entity name.
            "gastos", "categoria", "categorias", "presupuesto",
            "presupuestos", "limite", "limites", "movimiento",
            "movimientos", "compra", "compras", "media", "promedio",
            "compara", "comparar", "comparacion", "aumento", "aumentado",
            "bajo", "bajado", "subio", "subido", "variacion",
            "diferencia", "superado", "superados", "top", "ranking",
            "desglose", "devolucion", "devoluciones", "reembolso",
            "reembolsos", "devuelto", "devueltos", "anterior",
            "siguiente", "resumeme", "desglosa"
        )

        private val COMPARE_WORDS = setOf(
            "compara", "comparar", "comparacion", "aumento", "aumentado",
            "bajo", "bajado", "subio", "subido", "variacion",
            "diferencia", "reduje", "reducido", "evolucion"
        )

        private val MONTHS: Map<String, Int> = linkedMapOf(
            "enero" to 1, "febrero" to 2, "marzo" to 3, "abril" to 4,
            "mayo" to 5, "junio" to 6, "julio" to 7, "agosto" to 8,
            "septiembre" to 9, "setiembre" to 9, "octubre" to 10,
            "noviembre" to 11, "diciembre" to 12
        )

        /**
         * Vocabulary that must never be treated as a typo candidate:
         * stopwords, intent words and month names — "mayor" is a ranking
         * keyword, not a misspelled "mayo". Declared last because it
         * reads the sets above at initialization.
         */
        private val INTENT_LEXICON = STOPWORDS + COMPARE_WORDS +
            MONTHS.keys + setOf("mayor")

        /** Kind markers that explicitly claim a lexicon-named entity
         *  ("la categoría Bajo", "el viaje Mayo"). */
        private val CATEGORY_MARKERS = setOf("categoria", "categorias")
        private val TRIP_MARKERS = setOf("viaje", "viajes")
        private val MERCHANT_MARKERS = setOf("comercio", "tienda")
        private val KIND_MARKERS =
            CATEGORY_MARKERS + TRIP_MARKERS + MERCHANT_MARKERS
    }
}
