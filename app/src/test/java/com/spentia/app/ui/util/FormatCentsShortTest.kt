package com.spentia.app.ui.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FormatCentsShortTest {

    @Test
    fun `importe pequeno conserva decimales`() {
        assertEquals("7,20 €", formatCentsShort(720))
    }

    @Test
    fun `importe mediano conserva decimales`() {
        assertEquals("145,02 €", formatCentsShort(14_502))
    }

    @Test
    fun `importe grande pierde decimales y agrupa miles`() {
        // Caso real que rompia la etiqueta: 2.371,27 €
        assertEquals("2.371 €", formatCentsShort(237_127))
    }

    @Test
    fun `el separador antes del simbolo es no-rompible`() {
        val label = formatCentsShort(237_127)
        assertFalse(label.contains(' '))
        assertEquals(' ', label[5])
    }

    @Test
    fun `otra moneda usa su simbolo`() {
        assertEquals("50,00 $", formatCentsShort(5_000, "USD"))
    }

    @Test
    fun `moneda desconocida se muestra como codigo no como euro`() {
        // CHF nunca debe fingir el símbolo €
        assertEquals("12,34 CHF", formatCents(1_234, "CHF"))
        assertEquals("1.234 CHF", formatCentsShort(123_400, "CHF"))
        assertEquals("7,20 JPY", formatCents(720, "JPY"))
    }

    @Test
    fun `formatCentsEditable es exacto sin Double`() {
        assertEquals("1234,56", formatCentsEditable(123_456))
        assertEquals("7,50", formatCentsEditable(750))
        assertEquals("0,05", formatCentsEditable(5))
        assertEquals("0,00", formatCentsEditable(0))
        // Valor que Double ya no representa exacto en decimal
        assertEquals("90071992547,41", formatCentsEditable(9_007_199_254_741L))
    }

    @Test
    fun `roundtrip editable conserva centimos exactos`() {
        // Reabrir y guardar sin tocar no altera el valor almacenado
        val cents = 123_456L
        val parsed = com.spentia.app.data.money.MoneyParser
            .parseTransactionAmount(formatCentsEditable(cents))
        assertEquals(
            com.spentia.app.data.money.MoneyParser.Result.Valid(cents), parsed
        )
    }

}
