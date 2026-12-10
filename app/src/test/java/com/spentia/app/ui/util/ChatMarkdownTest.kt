package com.spentia.app.ui.util

import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMarkdownTest {

    private fun boldRanges(text: String): List<Pair<Int, Int>> =
        chatMarkdown(text).spanStyles
            .filter { it.item.fontWeight == FontWeight.Bold }
            .map { it.start to it.end }

    private fun italicRanges(text: String): List<Pair<Int, Int>> =
        chatMarkdown(text).spanStyles
            .filter { it.item.fontStyle == FontStyle.Italic }
            .map { it.start to it.end }

    @Test
    fun `texto sin formato queda intacto`() {
        val result = chatMarkdown("Gastaste 12,50 en marzo")
        assertEquals("Gastaste 12,50 en marzo", result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test
    fun `doble asterisco produce negrita y desaparece`() {
        val result = chatMarkdown("Total: **998,21 €** este mes")
        assertEquals("Total: 998,21 € este mes", result.text)
        assertEquals(listOf(7 to 15), boldRanges("Total: **998,21 €** este mes"))
    }

    @Test
    fun `varios fragmentos en negrita`() {
        val result = chatMarkdown("**14 movimientos** en **La Graciosa**")
        assertEquals("14 movimientos en La Graciosa", result.text)
        assertEquals(listOf(0 to 14, 18 to 29), boldRanges("**14 movimientos** en **La Graciosa**"))
    }

    @Test
    fun `asterisco simple produce cursiva y desaparece`() {
        val result = chatMarkdown("concepto: *prueba* ayer")
        assertEquals("concepto: prueba ayer", result.text)
        assertEquals(listOf(10 to 16), italicRanges("concepto: *prueba* ayer"))
        assertTrue(boldRanges("concepto: *prueba* ayer").isEmpty())
    }

    @Test
    fun `negrita y cursiva en el mismo texto`() {
        val text = "Total **998,21 €** en *Crossfit*"
        val result = chatMarkdown(text)
        assertEquals("Total 998,21 € en Crossfit", result.text)
        assertEquals(listOf(6 to 14), boldRanges(text))
        assertEquals(listOf(18 to 26), italicRanges(text))
    }

    @Test
    fun `asteriscos sin cerrar se muestran literales`() {
        val doble = chatMarkdown("precio **sin cierre")
        assertEquals("precio **sin cierre", doble.text)
        assertTrue(doble.spanStyles.isEmpty())

        val simple = chatMarkdown("precio *sin cierre")
        assertEquals("precio *sin cierre", simple.text)
        assertTrue(simple.spanStyles.isEmpty())
    }

    @Test
    fun `asteriscos sueltos entre fragmentos se conservan`() {
        val result = chatMarkdown("**a** y ** b")
        assertEquals("a y ** b", result.text)
    }
}
