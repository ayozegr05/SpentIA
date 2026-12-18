package com.spentia.app.data.assistant

import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.isSpendOffset
import com.spentia.app.data.local.entity.TripEntity
import com.spentia.app.data.money.AmountConverter
import com.spentia.app.data.money.FxDates
import com.spentia.app.data.money.FxRateMap
import com.spentia.app.data.money.fxKeys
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
            val eurEquivalentCents: Long? = null
        ) : AssistantAnswer

        data class Trip(
            val name: String,
            val amounts: Map<String, Money>,
            val count: Int,
            val eurEquivalentCents: Long? = null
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

        data class Ambiguous(val term: String, val candidates: List<String>) : AssistantAnswer
        data class NotFound(val term: String, val candidates: List<String>) : AssistantAnswer
        object AskYear : AssistantAnswer
        object Unsupported : AssistantAnswer
    }

    internal data class Period(val from: Long, val toExclusive: Long, val label: String)

    suspend fun answer(question: String, today: LocalDate = LocalDate.now()): String =
        render(resolve(question, today))

    internal suspend fun resolve(
        question: String,
        today: LocalDate
    ): AssistantAnswer {
        val expenses = expenseRepository.getAll()
        val trips = tripRepository.getAll()
        // FX-01: tipos de cambio para el equivalente EUR agregado —
        // una sola pasada, las líneas por divisa no se tocan.
        val rates = fxRates.ratesFor(expenses.fxKeys().map { it.first }.toSet())
        val q = normalize(question)

        val year = extractYear(q, today)
        if ("viajes" in q && year != null) {
            return tripYearBalance(expenses, trips, year)
        }
        if ("viajes" in q) {
            return AssistantAnswer.AskYear
        }

        val term = extractTerm(q)

        // A trip named in the question wins over merchants even without
        // the word "viaje" — trip names are explicit user entities.
        val tripMatches = nameMatches(q, trips.map { it.name }, term)
        when {
            tripMatches.size == 1 -> return tripTotal(expenses, trips, tripMatches.first(), rates)
            tripMatches.size > 1 -> return AssistantAnswer.Ambiguous("viaje", tripMatches)
            TRIP_WORD.containsMatchIn(q) -> return AssistantAnswer.Ambiguous(
                "viaje",
                trips.map { it.name }.sorted()
            )
        }

        val merchantNames = expenses.mapNotNull { it.merchant }.distinct()
        val merchantMatches = nameMatches(q, merchantNames, term)
        when {
            merchantMatches.size == 1 ->
                return merchantTotal(
                    expenses, merchantMatches.first(), extractPeriod(q, today), rates
                )
            merchantMatches.size > 1 ->
                return AssistantAnswer.Ambiguous("comercio", merchantMatches)
        }

        if (looksLikeSpendingQuestion(q)) {
            return AssistantAnswer.NotFound(
                question.trim(),
                merchantNames.take(5).sorted()
            )
        }
        return AssistantAnswer.Unsupported
    }

    private fun tripTotal(
        expenses: List<ExpenseEntity>,
        trips: List<TripEntity>,
        tripName: String,
        rates: FxRateMap
    ): AssistantAnswer {
        val trip = trips.first { it.name == tripName }
        // FX-01: gasto + reintegros (devolución/reembolso) ligados al
        // viaje — el ingreso ordinario queda fuera siempre.
        val own = expenses.filter {
            it.tripId == trip.id && (it.countsInTotals() || it.isSpendOffset())
        }
        return AssistantAnswer.Trip(
            name = trip.name,
            amounts = own.splitByCurrency(),
            count = own.size,
            eurEquivalentCents = own.eurEquivalent(rates)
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
        rates: FxRateMap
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
            eurEquivalentCents = own.eurEquivalent(rates)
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
     * Equivalente EUR del neto (gasto − reintegros); null cuando no hay
     * ninguna divisa extranjera — entonces la línea no aporta nada.
     */
    private fun List<ExpenseEntity>.eurEquivalent(rates: FxRateMap): Long? {
        if (none { it.currency != "EUR" }) return null
        var net = 0L
        for (e in this) {
            val w = when {
                e.countsInTotals() -> 1
                e.isSpendOffset() -> -1
                else -> 0
            }
            if (w == 0) continue
            when (val c = AmountConverter.convert(
                e.amountCents, e.currency, FxDates.of(e, zone), rates
            )) {
                is AmountConverter.Converted.Same -> net += w * c.eurCents
                is AmountConverter.Converted.Fixed -> net += w * c.eurCents
                is AmountConverter.Converted.Estimated -> net += w * c.eurCents
                AmountConverter.Converted.Missing -> Unit
            }
        }
        return net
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
        term: String
    ): List<String> {
        val typed = names.filter {
            it.isNotBlank() && normalizedQuestion.contains(normalize(it))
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
            names.filter { normalize(it).contains(term) }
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
     * What's left of the question after dropping question words, time
     * references and stopwords — the term the user is asking about.
     */
    internal fun extractTerm(normalizedQuestion: String): String =
        normalizedQuestion.split(" ")
            .filter { it.isNotBlank() }
            .filter { it !in STOPWORDS }
            .filter { monthOf(it) == null }
            .filter { !YEAR_REGEX.matches(it) }
            .joinToString(" ")
            .trim()

    private fun looksLikeSpendingQuestion(q: String): Boolean =
        listOf("cuanto", "gaste", "gasto", "llevo", "total", "balance", "resumen")
            .any { it in q }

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
    internal fun extractPeriod(q: String, today: LocalDate): Period? {
        val explicitYear = Regex("\\b(19|20)\\d{2}\\b").find(q)?.value?.toInt()
        when {
            "mes pasado" in q -> return monthPeriod(
                YearMonth.from(today.minusMonths(1))
            )
            "este mes" in q -> return monthPeriod(YearMonth.from(today))
            "ano pasado" in q && explicitYear == null ->
                return yearPeriod(today.year - 1)
            "este ano" in q && explicitYear == null ->
                return yearPeriod(today.year)
            explicitYear != null && monthOf(q) == null ->
                return yearPeriod(explicitYear)
        }
        val month = monthOf(q) ?: return null
        val year = explicitYear
            ?: if (month <= today.monthValue) today.year else today.year - 1
        return monthPeriod(YearMonth.of(year, month))
    }

    private fun monthOf(q: String): Int? =
        MONTHS.entries.firstOrNull { (name, _) -> "\\b$name\\b".toRegex().containsMatchIn(q) }?.value

    private fun monthPeriod(ym: YearMonth): Period {
        val from = ym.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val to = ym.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val label = "en " + ym.format(monthYearFmt).lowercase()
        return Period(from, to, label)
    }

    private fun yearPeriod(year: Int): Period =
        Period(
            from = yearStartMillis(year),
            toExclusive = yearStartMillis(year + 1),
            label = "en $year"
        )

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

    /** EUR first, then alphabetical — deterministic ordering. */
    private fun <V> Map<String, V>.sortedCurrencies(): List<Map.Entry<String, V>> =
        entries.sortedBy { if (it.key == "EUR") "" else it.key }

    /**
     * "gastado X, devueltos Y, neto Z" for one currency — refunds are
     * only spelled out when they exist.
     */
    private fun moneyPhrase(currency: String, m: Money): String = buildString {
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
    private fun multiCurrencyLines(amounts: Map<String, Money>): String =
        amounts.sortedCurrencies().joinToString("\n") { (cur, m) ->
            "· $cur: ${moneyPhrase(cur, m)}"
        }

    private fun render(answer: AssistantAnswer): String = when (answer) {
        is AssistantAnswer.Merchant -> {
            val eurHint = answer.eurEquivalentCents
                ?.let { "\n≈ **${formatCents(it)}** en total." } ?: ""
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
            val eurHint = answer.eurEquivalentCents
                ?.let { "\n≈ **${formatCents(it)}** en total." } ?: ""
            if (answer.amounts.isEmpty()) {
                "El viaje **${answer.name}** no tiene gastos asociados todavía."
            } else if (answer.amounts.size == 1) {
                val (cur, m) = answer.amounts.entries.first()
                "**${answer.name}**: gastado **${formatCents(m.spentCents, cur)}** " +
                    "(${answer.count} movimientos)." + eurHint
            } else {
                "**${answer.name}** (${answer.count} movimientos):\n" +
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
                append(" Comercios registrados: ${answer.candidates.joinToString(", ")}.")
            }
        }

        AssistantAnswer.Unsupported ->
            "Todavía no sé responder eso sin consultar más datos. " +
                "Por ahora puedo calcular: cuánto gastaste en un comercio " +
                "(\"¿cuánto gasté en Mercadona?\"), cuánto llevas en un viaje " +
                "y el balance de tus viajes en un año."
    }

    companion object {
        private val TRIP_WORD = Regex("\\bviaje\\b")
        private val YEAR_REGEX = Regex("(19|20)\\d{2}")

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
            "cuentame", "cuentamelo", "dicho", "dime", "vale", "ok"
        )

        private val MONTHS: Map<String, Int> = linkedMapOf(
            "enero" to 1, "febrero" to 2, "marzo" to 3, "abril" to 4,
            "mayo" to 5, "junio" to 6, "julio" to 7, "agosto" to 8,
            "septiembre" to 9, "setiembre" to 9, "octubre" to 10,
            "noviembre" to 11, "diciembre" to 12
        )
    }
}
