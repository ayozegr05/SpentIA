package com.spentia.app.data.assistant

import com.spentia.app.data.assistant.LocalAssistant.AssistantAnswer
import com.spentia.app.data.assistant.LocalAssistant.Companion.correctionNote
import com.spentia.app.data.assistant.LocalAssistant.Companion.multiCurrencyLines
import com.spentia.app.data.assistant.LocalAssistant.Companion.sortedCurrencies
import com.spentia.app.data.assistant.LocalAssistant.Companion.totalsLine
import com.spentia.app.ui.util.formatCents
import kotlin.math.abs

/**
 * Deterministic alternative phrasings for [AssistantAnswer]. Every
 * variant is built from the same typed facts the canonical render
 * uses — amounts, currencies, periods, names, counts and FX hints are
 * identical; only the framing changes. No network, no model, no state:
 * the same (answer, variant) pair always returns the same text.
 *
 * The canonical `LocalAssistant.render` remains the source of truth and
 * the fallback — compose() returns null for kinds it does not cover.
 */
object AnswerComposer {

    /** Alternative phrasings available per answer kind. */
    fun variantCount(answer: AssistantAnswer): Int = when (answer) {
        is AssistantAnswer.Merchant,
        is AssistantAnswer.Category,
        is AssistantAnswer.Trip,
        is AssistantAnswer.TripYear,
        is AssistantAnswer.Ranking,
        is AssistantAnswer.Summary,
        is AssistantAnswer.Compare,
        is AssistantAnswer.Budget,
        is AssistantAnswer.BudgetOverview -> 2
        else -> 0
    }

    /**
     * Variant [variant] of [answer], or null when the index is out of
     * range or the kind has no composed variant — the caller falls back
     * to the canonical render. The returned text already carries the
     * typo-correction note when the name was resolved fuzzily.
     */
    fun compose(answer: AssistantAnswer, variant: Int): String? {
        if (variant !in 0 until variantCount(answer)) return null
        val body = when (answer) {
            is AssistantAnswer.Merchant -> merchant(answer, variant)
            is AssistantAnswer.Category -> category(answer, variant)
            is AssistantAnswer.Trip -> trip(answer, variant)
            is AssistantAnswer.TripYear -> tripYear(answer, variant)
            is AssistantAnswer.Ranking -> ranking(answer, variant)
            is AssistantAnswer.Summary -> summary(answer, variant)
            is AssistantAnswer.Compare -> compare(answer, variant)
            is AssistantAnswer.Budget -> budget(answer, variant)
            is AssistantAnswer.BudgetOverview -> budgetOverview(answer, variant)
            else -> return null
        }
        return body + correctionNote(answer)
    }

    // ---- single-subject totals ----

    private fun merchant(a: AssistantAnswer.Merchant, v: Int): String {
        if (a.amounts.isEmpty()) {
            return when (v) {
                0 -> "No tienes movimientos en **${a.name}** ${a.periodLabel}."
                else -> "No registré movimientos en **${a.name}** ${a.periodLabel}."
            }
        }
        val eurHint = totalsLine(a.totals)
        if (a.amounts.size == 1) {
            val (cur, m) = a.amounts.entries.first()
            return when (v) {
                0 -> "**${a.name}** ${a.periodLabel}: " +
                    "**${formatCents(m.spentCents, cur)}** gastados" +
                    " en ${a.count} movimientos." +
                    if (m.refundedCents > 0)
                        " Con ${formatCents(m.refundedCents, cur)} devueltos," +
                            " el neto son **${formatCents(m.netCents, cur)}**." +
                            eurHint
                    else eurHint
                else -> "${a.periodLabel.replaceFirstChar { it.uppercase() }} gastaste " +
                    "**${formatCents(m.spentCents, cur)}** en **${a.name}**" +
                    " (${a.count} movimientos)." +
                    if (m.refundedCents > 0)
                        " Tras ${formatCents(m.refundedCents, cur)} devueltos," +
                            " neto: **${formatCents(m.netCents, cur)}**." + eurHint
                    else eurHint
            }
        }
        return when (v) {
            0 -> "Tu gasto en **${a.name}** ${a.periodLabel}" +
                " (${a.count} movimientos):\n" +
                multiCurrencyLines(a.amounts) + eurHint
            else -> "**${a.name}** ${a.periodLabel} —" +
                " ${a.count} movimientos por divisa:\n" +
                multiCurrencyLines(a.amounts) + eurHint
        }
    }

    private fun category(a: AssistantAnswer.Category, v: Int): String {
        if (a.amounts.isEmpty()) {
            return when (v) {
                0 -> "No tienes gastos en la categoría **${a.name}** ${a.periodLabel}."
                else -> "La categoría **${a.name}** no registra gastos ${a.periodLabel}."
            }
        }
        val t = a.totals
        val eurLine = totalsLine(t)
        if (a.amounts.size == 1 && !t.hasConverted) {
            val (cur, m) = a.amounts.entries.first()
            val lead = when (v) {
                0 -> "En la categoría **${a.name}** gastaste " +
                    "**${formatCents(m.spentCents, cur)}** ${a.periodLabel}" +
                    " (${a.count} movimientos)."
                else -> "**${a.name}** ${a.periodLabel}: " +
                    "**${formatCents(m.spentCents, cur)}** en total" +
                    " (${a.count} movimientos)."
            }
            return buildString {
                append(lead)
                if (m.refundedCents > 0) {
                    append(" Con ${formatCents(m.refundedCents, cur)} devueltos,")
                    append(" el neto son **${formatCents(m.netCents, cur)}**.")
                }
                if (t.missingCount > 0) {
                    append(" Además hay ${t.missingCount} movimiento(s) en otra")
                    append(" divisa sin tipo de cambio — no los puedo sumar.")
                }
            }
        }
        return when (v) {
            0 -> "Gasto en la categoría **${a.name}** ${a.periodLabel}" +
                " (${a.count} movimientos):\n" +
                multiCurrencyLines(a.amounts) + eurLine
            else -> "**${a.name}** ${a.periodLabel} —" +
                " ${a.count} movimientos por divisa:\n" +
                multiCurrencyLines(a.amounts) + eurLine
        }
    }

    private fun trip(a: AssistantAnswer.Trip, v: Int): String {
        val whenLabel = a.periodLabel ?: ""
        if (a.amounts.isEmpty()) {
            return when (v) {
                0 -> "El viaje **${a.name}** no tiene gastos asociados" +
                    (if (whenLabel.isEmpty()) " todavía." else " $whenLabel.")
                else -> "**${a.name}** aún no tiene gastos" +
                    (if (whenLabel.isEmpty()) "." else " $whenLabel.")
            }
        }
        val eurHint = totalsLine(a.totals)
        if (a.amounts.size == 1) {
            val (cur, m) = a.amounts.entries.first()
            return when (v) {
                0 -> "Gasto de **${a.name}**$whenLabel: " +
                    "**${formatCents(m.spentCents, cur)}**" +
                    " (${a.count} movimientos)." + eurHint
                else -> "En **${a.name}**$whenLabel llevas " +
                    "**${formatCents(m.spentCents, cur)}**" +
                    " en ${a.count} movimientos." + eurHint
            }
        }
        return when (v) {
            0 -> "Gasto del viaje **${a.name}**$whenLabel" +
                " (${a.count} movimientos):\n" +
                multiCurrencyLines(a.amounts) + eurHint
            else -> "**${a.name}**$whenLabel —" +
                " ${a.count} movimientos por divisa:\n" +
                multiCurrencyLines(a.amounts) + eurHint
        }
    }

    // ---- aggregates ----

    private fun tripYear(a: AssistantAnswer.TripYear, v: Int): String =
        if (a.rows.isEmpty()) {
            when (v) {
                0 -> "No hay gastos de viajes registrados en ${a.year}."
                else -> "En ${a.year} no registré gastos de viajes."
            }
        } else {
            val total = a.spentTotals.sortedCurrencies()
                .joinToString(" + ") { (cur, spent) -> "**${formatCents(spent, cur)}**" }
            val detail = a.rows.joinToString("; ") { r ->
                "${r.tripName}: " + r.amounts.sortedCurrencies()
                    .joinToString(" / ") { (cur, m) ->
                        "gastado ${formatCents(m.spentCents, cur)}"
                    }
            }
            when (v) {
                0 -> "Balance de viajes en **${a.year}**: total gastado $total.\n$detail"
                else -> "Tus viajes de **${a.year}** suman $total.\n$detail"
            }
        }

    private fun rankingBody(a: AssistantAnswer.Ranking): String = buildString {
        a.rows.forEachIndexed { i, r ->
            append("${i + 1}. **${r.name}** — ")
            append("**${r.totals.display { formatCents(it) }}** ")
            append("(${r.count} movimientos)\n")
        }
        if (a.partial) {
            append("(orden parcial: hay movimientos sin tipo ")
            append("de cambio — el orden puede cambiar)")
        }
    }.trimEnd()

    private fun ranking(a: AssistantAnswer.Ranking, v: Int): String =
        if (a.rows.isEmpty()) {
            when (v) {
                0 -> "No hay movimientos de gasto ${a.periodLabel}."
                else -> "No registré gastos ${a.periodLabel}."
            }
        } else {
            val header = if (a.kind == "categoría") {
                when (v) {
                    0 -> "Top categorías por gasto ${a.periodLabel}:"
                    else -> "Categorías donde más gastaste ${a.periodLabel}:"
                }
            } else {
                when (v) {
                    0 -> "Ranking de comercios ${a.periodLabel}:"
                    else -> "Tus comercios principales ${a.periodLabel}:"
                }
            }
            "$header\n${rankingBody(a)}"
        }

    private fun summaryBody(a: AssistantAnswer.Summary): String = buildString {
        append("· Neto: **${a.net.display { formatCents(it) }}**\n")
        append("· Gasto bruto: ${a.gross.display { formatCents(it) }}\n")
        if (a.offsets.knownCents > 0 || a.offsets.missingCount > 0) {
            append(
                "· Devoluciones y reembolsos: " +
                    "${a.offsets.display { formatCents(it) }}\n"
            )
        }
        append("· ${a.expenseCount} gastos")
        a.averageCents?.let {
            append(" · media por gasto: ")
            append(
                if (a.averagePartial) "≈ **${formatCents(it)}**"
                else "**${formatCents(it)}**"
            )
            if (a.averagePartial) append(" (parcial)")
        }
        if (a.byCategory.isNotEmpty()) {
            append("\nPor categoría: ")
            append(
                a.byCategory.take(5).joinToString(", ") { r ->
                    "${r.name} ${r.totals.display { formatCents(it) }}"
                }
            )
        }
        append(".")
    }

    private fun summary(a: AssistantAnswer.Summary, v: Int): String =
        if (a.expenseCount == 0 && a.movementCount == 0) {
            when (v) {
                0 -> "No tienes movimientos ${a.periodLabel}."
                else -> "Sin movimientos ${a.periodLabel}."
            }
        } else {
            val header = when (v) {
                0 -> "Así va ${a.periodLabel}:"
                else -> "Balance ${a.periodLabel}:"
            }
            "$header\n${summaryBody(a)}"
        }

    private fun compareBody(a: AssistantAnswer.Compare): String = buildString {
        append("· ${a.first.label.trimStart()}: ")
        append(a.first.totals.display { formatCents(it) } + "\n")
        append("· ${a.second.label.trimStart()}: ")
        append(a.second.totals.display { formatCents(it) } + "\n")
        val sign = if (a.diffCents >= 0) "+" else "−"
        if (a.partial) {
            // Missing FX on either side can move the difference in
            // EITHER direction (a missing refund raises the net) —
            // the known figure is never presented as definitive.
            append("Diferencia conocida: ")
            append("**$sign${formatCents(abs(a.diffCents))}**")
        } else {
            append("Diferencia: ")
            append("**$sign${formatCents(abs(a.diffCents))}**")
        }
        a.pctChange?.let {
            append(" (${if (it >= 0) "+" else "−"}${"%.0f".format(abs(it))}%)")
        }
        if (a.second.totals.knownCents == 0L &&
            a.first.totals.knownCents == 0L
        ) {
            if (a.partial) {
                append(" — no se puede calcular: hay movimientos")
                append(" sin tipo de cambio")
            } else {
                append(" — no hay gasto registrado en ninguno")
                append(" de los dos periodos")
            }
        } else if (a.pctChange == null && !a.partial) {
            append(" — sin base suficiente para el porcentaje")
        }
        if (a.partial) {
            append("\n(parcial: hay movimientos sin tipo de cambio —")
            append(" la diferencia puede variar en cualquier dirección)")
        }
        append(".")
    }

    private fun compare(a: AssistantAnswer.Compare, v: Int): String {
        val header = when (v) {
            0 -> "Tu ${a.subject}, comparado:"
            else -> "Así evoluciona tu ${a.subject}:"
        }
        return "$header\n${compareBody(a)}"
    }

    // ---- budgets ----

    private fun budgetVerdict(r: AssistantAnswer.BudgetRow): String = when {
        r.undetermined ->
            " — pero faltan tipos de cambio: no puedo confirmar" +
                " cuánto queda ni si ya lo superaste."
        // Certain crossing with pending spend: the known
        // remainder/overspend is only a BOUND, never exact.
        r.exceeded && r.partial ->
            " — superado al menos por" +
                " **${formatCents(-r.remainingCents)}** (parcial)."
        r.exceeded ->
            " — superado por **${formatCents(-r.remainingCents)}**."
        r.nearLimit && r.partial ->
            " — quedan como máximo" +
                " **${formatCents(r.remainingCents)}**" +
                " (más del 80% usado, parcial)."
        r.nearLimit ->
            " — te quedan **${formatCents(r.remainingCents)}** " +
                "(más del 80% usado)."
        else -> " — te quedan **${formatCents(r.remainingCents)}**."
    }

    private fun budget(a: AssistantAnswer.Budget, v: Int): String {
        val r = a.row
        return when (v) {
            0 -> "Presupuesto de **${r.name}** ${a.periodLabel}: " +
                "**${formatCents(r.budgetCents)}**. " +
                "Llevas ${r.net.display { formatCents(it) }}" +
                budgetVerdict(r)
            else -> "**${r.name}** ${a.periodLabel} —" +
                " presupuesto **${formatCents(r.budgetCents)}**," +
                " gastado ${r.net.display { formatCents(it) }}" +
                budgetVerdict(r)
        }
    }

    private fun budgetOverviewBody(a: AssistantAnswer.BudgetOverview): String =
        buildString {
            a.rows.forEach { r ->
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
            if (a.pendingCount > 0) {
                append("· ${a.pendingCount} presupuesto(s) ")
                append("sin confirmar — faltan tipos de cambio.")
            }
        }.trimEnd()

    private fun budgetOverview(a: AssistantAnswer.BudgetOverview, v: Int): String =
        if (a.rows.isEmpty() && a.pendingCount == 0) {
            when (a.onlyExceeded) {
                true -> when (v) {
                    0 -> "Ningún presupuesto está superado ${a.periodLabel}."
                    else -> "Todo en orden ${a.periodLabel}: ningún presupuesto superado."
                }
                else -> when {
                    a.onlyNearLimit -> when (v) {
                        0 -> "Ninguna categoría se acerca a su límite ${a.periodLabel}."
                        else -> "${a.periodLabel.replaceFirstChar { it.uppercase() }}" +
                            " ninguna categoría roza su límite."
                    }
                    else -> when (v) {
                        0 -> "No tienes presupuestos configurados."
                        else -> "Aún no has configurado presupuestos."
                    }
                }
            }
        } else {
            val header = if (a.rows.isEmpty()) {
                when (v) {
                    0 -> "Ningún presupuesto confirmado ${a.periodLabel}."
                    else -> "Sin presupuestos confirmados ${a.periodLabel}."
                }
            } else {
                when (v) {
                    0 -> "Estado de presupuestos ${a.periodLabel}:"
                    else -> "Así van tus presupuestos ${a.periodLabel}:"
                }
            }
            "$header\n${budgetOverviewBody(a)}"
        }
}
