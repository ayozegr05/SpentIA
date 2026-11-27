package com.spentia.app.data.repository

import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Genera CSV con separador ";" (formato Excel en español, decimales con coma).
 */
object CsvExporter {

    private const val SEPARATOR = ";"
    private val dateFormatter =
        DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm", Locale("es", "ES"))

    fun buildCsv(
        expenses: List<ExpenseEntity>,
        categories: Map<Long, CategoryEntity>
    ): String {
        val sb = StringBuilder()
        sb.appendLine(
            listOf("Fecha", "Comercio", "Categoría", "Importe", "Moneda", "Origen", "Nota")
                .joinToString(SEPARATOR)
        )
        expenses.forEach { e ->
            val date = Instant.ofEpochMilli(e.timestamp)
                .atZone(ZoneId.systemDefault())
                .format(dateFormatter)
            val category = e.categoryId?.let { categories[it]?.name } ?: "Sin categoría"
            val amount = String.format(Locale("es", "ES"), "%.2f", e.amountCents / 100.0)
            sb.appendLine(
                listOf(
                    date,
                    e.merchant ?: "",
                    category,
                    amount,
                    e.currency,
                    e.sourcePackage,
                    e.note ?: ""
                ).joinToString(SEPARATOR) { escape(it) }
            )
        }
        return sb.toString()
    }

    private fun escape(field: String): String =
        if (field.contains(SEPARATOR) || field.contains('"') || field.contains('\n')) {
            "\"${field.replace("\"", "\"\"")}\""
        } else {
            field
        }
}
