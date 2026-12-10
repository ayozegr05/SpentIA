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
}
