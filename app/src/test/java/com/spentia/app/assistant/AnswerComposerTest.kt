package com.spentia.app.assistant

import com.spentia.app.data.assistant.AnswerComposer
import com.spentia.app.data.assistant.LocalAssistant.AssistantAnswer
import com.spentia.app.data.assistant.LocalAssistant.Money
import com.spentia.app.data.money.ConvertedTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AnswerComposer variants are alternative phrasings of the SAME typed
 * facts — every fixture here is synthetic and every assertion checks
 * that no amount, name, period or verdict changes between variants.
 */
class AnswerComposerTest {

    private fun totals(
        known: Long,
        converted: Boolean = false,
        missing: Int = 0,
        missingOffsets: Int = 0
    ) = ConvertedTotals(
        knownCents = known,
        hasConverted = converted,
        hasProvisional = false,
        missingCount = missing,
        missingByCurrency = emptyMap(),
        missingOffsets = missingOffsets
    )

    private fun variantsOf(a: AssistantAnswer): List<String> =
        (0 until AnswerComposer.variantCount(a)).map {
            AnswerComposer.compose(a, it)!!
        }

    @Test
    fun `variantes de comercio conservan nombre importes y periodo`() {
        val a = AssistantAnswer.Merchant(
            name = "Mercadona",
            amounts = mapOf("EUR" to Money(spentCents = 4_520, refundedCents = 1_000)),
            count = 3,
            periodLabel = "en diciembre de 2025",
            totals = totals(3_520)
        )
        assertEquals(2, AnswerComposer.variantCount(a))
        for (text in variantsOf(a)) {
            assertTrue(text.contains("**Mercadona**"))
            assertTrue(text.contains("45,20 €"))
            assertTrue(text.contains("10,00 €"))
            assertTrue(text.contains("35,20 €"))
            assertTrue(text.contains("3 movimientos"))
            assertTrue(
                text.lowercase().contains("en diciembre de 2025")
            )
        }
    }

    @Test
    fun `variantes multidivisa conservan cada linea y el aviso BCE`() {
        val a = AssistantAnswer.Merchant(
            name = "Duty Free",
            amounts = mapOf(
                "EUR" to Money(spentCents = 6_000, refundedCents = 0),
                "USD" to Money(spentCents = 4_500, refundedCents = 0)
            ),
            count = 2,
            periodLabel = "en abril de 2025",
            totals = totals(10_000, converted = true)
        )
        for (text in variantsOf(a)) {
            assertTrue(text.contains("· EUR: gastado **60,00 €**"))
            assertTrue(text.contains("· USD: gastado **45,00 $**"))
            assertTrue(text.contains("2 movimientos"))
            assertTrue(text.contains("≈"))
            assertTrue(text.contains("referencia BCE"))
        }
    }

    @Test
    fun `variantes de categoria conservan neto devoluciones y faltantes`() {
        val a = AssistantAnswer.Category(
            name = "Ocio",
            amounts = mapOf("EUR" to Money(spentCents = 2_000, refundedCents = 500)),
            totals = totals(1_500, missing = 1),
            count = 2,
            periodLabel = "en diciembre de 2025"
        )
        for (text in variantsOf(a)) {
            assertTrue(text.contains("**Ocio**"))
            assertTrue(text.contains("20,00 €"))
            assertTrue(text.contains("5,00 €"))
            assertTrue(text.contains("15,00 €"))
            assertTrue(text.contains("sin tipo de cambio"))
        }
    }

    @Test
    fun `variantes de resumen conservan neto bruto media y categorias`() {
        val a = AssistantAnswer.Summary(
            periodLabel = "en diciembre de 2025",
            net = totals(15_000),
            gross = totals(20_000),
            offsets = totals(5_000),
            expenseCount = 4,
            movementCount = 5,
            averageCents = 5_000,
            averagePartial = false,
            byCategory = listOf(
                AssistantAnswer.RankRow("Comida", totals(12_000), 3),
                AssistantAnswer.RankRow("Ocio", totals(8_000), 1)
            ),
            byMerchant = emptyList()
        )
        for (text in variantsOf(a)) {
            assertTrue(text.contains("Neto: **150,00 €**"))
            assertTrue(text.contains("Gasto bruto: 200,00 €"))
            assertTrue(text.contains("Devoluciones y reembolsos: 50,00 €"))
            assertTrue(text.contains("4 gastos"))
            assertTrue(text.contains("media por gasto: **50,00 €**"))
            assertTrue(text.contains("Comida 120,00 €"))
        }
    }

    @Test
    fun `variantes de comparacion conservan la advertencia de parcial`() {
        val a = AssistantAnswer.Compare(
            subject = "gasto total",
            first = AssistantAnswer.PeriodSide("en noviembre de 2025", totals(10_000)),
            second = AssistantAnswer.PeriodSide("en diciembre de 2025", totals(15_000)),
            diffCents = 5_000,
            pctChange = 50.0,
            partial = true
        )
        for (text in variantsOf(a)) {
            assertTrue(text.contains("en noviembre de 2025: 100,00 €"))
            assertTrue(text.contains("en diciembre de 2025: 150,00 €"))
            assertTrue(text.contains("Diferencia conocida: **+50,00 €**"))
            assertTrue(text.contains("+50%"))
            assertTrue(text.contains("cualquier dirección"))
        }
    }

    @Test
    fun `variantes de presupuesto conservan el veredicto exacto`() {
        val a = AssistantAnswer.Budget(
            row = AssistantAnswer.BudgetRow(
                name = "Comida",
                budgetCents = 80_00,
                net = totals(95_00)
            ),
            periodLabel = "en diciembre de 2025"
        )
        for (text in variantsOf(a)) {
            assertTrue(text.contains("**Comida**"))
            assertTrue(text.contains("**80,00 €**"))
            assertTrue(text.contains("95,00 €"))
            assertTrue(text.contains("superado por **15,00 €**"))
        }
    }

    @Test
    fun `variantes de presupuestos conservan filas y pendientes`() {
        val a = AssistantAnswer.BudgetOverview(
            rows = listOf(
                AssistantAnswer.BudgetRow("Comida", 80_00, totals(95_00)),
                AssistantAnswer.BudgetRow("Ocio", 50_00, totals(10_00))
            ),
            periodLabel = "en diciembre de 2025",
            onlyExceeded = false,
            onlyNearLimit = false,
            pendingCount = 2
        )
        for (text in variantsOf(a)) {
            assertTrue(text.contains("**Comida** 80,00 €"))
            assertTrue(text.contains("superado 15,00 €"))
            assertTrue(text.contains("**Ocio** 50,00 €"))
            assertTrue(text.contains("quedan 40,00 €"))
            assertTrue(text.contains("2 presupuesto(s) sin confirmar"))
        }
    }

    @Test
    fun `variantes de ranking conservan orden filas y nota parcial`() {
        val a = AssistantAnswer.Ranking(
            kind = "categoría",
            rows = listOf(
                AssistantAnswer.RankRow("Comida", totals(12_000), 3),
                AssistantAnswer.RankRow("Ocio", totals(8_000), 1)
            ),
            periodLabel = "en diciembre de 2025",
            limit = 5,
            partial = true
        )
        for (text in variantsOf(a)) {
            val iComida = text.indexOf("**Comida**")
            val iOcio = text.indexOf("**Ocio**")
            assertTrue(iComida >= 0 && iOcio > iComida)
            assertTrue(text.contains("120,00 €"))
            assertTrue(text.contains("80,00 €"))
            assertTrue(text.contains("orden parcial"))
        }
    }

    @Test
    fun `variantes de viaje anual conservan totales y detalle`() {
        val a = AssistantAnswer.TripYear(
            year = 2025,
            rows = listOf(
                AssistantAnswer.TripYearRow(
                    tripName = "Londres",
                    amounts = mapOf(
                        "GBP" to Money(spentCents = 5_000, refundedCents = 0),
                        "EUR" to Money(spentCents = 1_500, refundedCents = 0)
                    ),
                    count = 3
                )
            ),
            spentTotals = mapOf("GBP" to 5_000L, "EUR" to 1_500L)
        )
        for (text in variantsOf(a)) {
            assertTrue(text.contains("**2025**"))
            assertTrue(text.contains("15,00 €"))
            assertTrue(text.contains("50,00 £"))
            assertTrue(text.contains("Londres"))
        }
    }

    @Test
    fun `la composicion es determinista y las variantes difieren`() {
        val a = AssistantAnswer.Merchant(
            name = "Mercadona",
            amounts = mapOf("EUR" to Money(spentCents = 4_520, refundedCents = 0)),
            count = 3,
            periodLabel = "en diciembre de 2025",
            totals = totals(4_520)
        )
        val texts = variantsOf(a)
        assertEquals(AnswerComposer.compose(a, 0), AnswerComposer.compose(a, 0))
        assertEquals(AnswerComposer.compose(a, 1), AnswerComposer.compose(a, 1))
        assertNotEquals(texts[0], texts[1])
    }

    @Test
    fun `intents sin variante caen al render canonico`() {
        val clarify = AssistantAnswer.Clarify("¿De qué año hablas?")
        assertEquals(0, AnswerComposer.variantCount(clarify))
        assertNull(AnswerComposer.compose(clarify, 0))
        assertNull(AnswerComposer.compose(AssistantAnswer.Unsupported, 0))
        assertNull(
            AnswerComposer.compose(
                AssistantAnswer.Ambiguous("entidad", listOf("A", "B")), 0
            )
        )
    }

    @Test
    fun `indice de variante fuera de rango devuelve null`() {
        val a = AssistantAnswer.Trip(
            name = "Londres",
            amounts = emptyMap(),
            count = 0,
            periodLabel = null,
            totals = totals(0)
        )
        assertNull(AnswerComposer.compose(a, 2))
        assertNull(AnswerComposer.compose(a, -1))
    }

    @Test
    fun `la correccion de errata acompana a cualquier variante`() {
        val a = AssistantAnswer.Merchant(
            name = "Mercadona",
            amounts = mapOf("EUR" to Money(spentCents = 4_520, refundedCents = 0)),
            count = 3,
            periodLabel = "en diciembre de 2025",
            totals = totals(4_520),
            correctedFrom = "mercadna"
        )
        for (text in variantsOf(a)) {
            assertTrue(text.contains("«mercadna»"))
            assertTrue(text.contains("**Mercadona**"))
        }
    }
}
