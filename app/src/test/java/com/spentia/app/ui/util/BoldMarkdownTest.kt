package com.spentia.app.ui.util

import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoldMarkdownTest {

    private fun boldRanges(text: String): List<Pair<Int, Int>> =
        boldMarkdown(text).spanStyles
            .filter { it.item.fontWeight == FontWeight.Bold }
            .map { it.start to it.end }

    @Test
    fun `texto sin formato queda intacto`() {
        val result = boldMarkdown("Gastaste 12,50 en marzo")
        assertEquals("Gastaste 12,50 en marzo", result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test
    fun `doble asterisco produce negrita y desaparece`() {
        val result = boldMarkdown("Total: **998,21 €** este mes")
        assertEquals("Total: 998,21 € este mes", result.text)
        assertEquals(listOf(7 to 15), boldRanges("Total: **998,21 €** este mes"))
    }

    @Test
    fun `varios fragmentos en negrita`() {
        val result = boldMarkdown("**14 movimientos** en **La Graciosa**")
        assertEquals("14 movimientos en La Graciosa", result.text)
        assertEquals(listOf(0 to 14, 18 to 29), boldRanges("**14 movimientos** en **La Graciosa**"))
    }

    @Test
    fun `asteriscos sin cerrar se muestran literales`() {
        val result = boldMarkdown("precio **sin cierre")
        assertEquals("precio **sin cierre", result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test
    fun `asteriscos sueltos entre fragmentos se conservan`() {
        val result = boldMarkdown("**a** y ** b")
        assertEquals("a y ** b", result.text)
    }
}
