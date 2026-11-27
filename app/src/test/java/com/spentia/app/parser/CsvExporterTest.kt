package com.spentia.app.parser

import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.repository.CsvExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvExporterTest {

    @Test
    fun `csv genera cabecera y filas`() {
        val expenses = listOf(
            ExpenseEntity(
                amountCents = 240,
                merchant = "Repsol",
                categoryId = 1L,
                sourcePackage = "com.traderepublic.app",
                rawText = null,
                note = null
            )
        )
        val categories = mapOf(
            1L to CategoryEntity(1L, "Gasolina", "local_gas_station", "#EF6C00")
        )

        val csv = CsvExporter.buildCsv(expenses, categories)
        val lines = csv.lines().filter { it.isNotBlank() }

        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("Fecha;Comercio"))
        assertTrue(lines[1].contains("Repsol"))
        assertTrue(lines[1].contains("Gasolina"))
        assertTrue(lines[1].contains("2,40"))
    }

    @Test
    fun `csv escapa campos con separador`() {
        val expenses = listOf(
            ExpenseEntity(
                amountCents = 100,
                merchant = "Test",
                categoryId = null,
                sourcePackage = "pkg",
                rawText = null,
                note = "nota;con separador"
            )
        )

        val csv = CsvExporter.buildCsv(expenses, emptyMap())
        assertTrue(csv.contains("\"nota;con separador\""))
    }
}
