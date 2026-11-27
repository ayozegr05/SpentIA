package com.spentia.app.data.repository

import com.spentia.app.BuildConfig
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.remote.Content
import com.spentia.app.data.remote.GenerateContentRequest
import com.spentia.app.data.remote.GeminiClient
import com.spentia.app.data.remote.Part
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class GeminiRepository(
    private val expenseRepository: ExpenseRepository,
    private val categoryRepository: CategoryRepository
) {

    private val dateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd/MM HH:mm")

    suspend fun ask(question: String): String {
        if (BuildConfig.GEMINI_API_KEY.isBlank()) {
            return "Falta la GEMINI_API_KEY. Sácala gratis en aistudio.google.com " +
                "y añádela en local.properties, luego recompila la app."
        }

        val expenses = expenseRepository.getCurrentMonth()
        val categories = categoryRepository.getAll().associateBy { it.id }
        val context = buildContext(expenses, categories)

        return try {
            val request = GenerateContentRequest(
                systemInstruction = Content(parts = listOf(Part(SYSTEM_PROMPT))),
                contents = listOf(
                    Content(
                        role = "user",
                        parts = listOf(Part("$context\n\nPregunta del usuario: $question"))
                    )
                )
            )
            val response = GeminiClient.api.generateContent(BuildConfig.GEMINI_API_KEY, request)
            response.candidates
                ?.firstOrNull()?.content?.parts
                ?.firstOrNull()?.text
                ?: "El modelo no devolvió respuesta."
        } catch (e: Exception) {
            "Error al consultar Gemini: ${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private fun buildContext(
        expenses: List<ExpenseEntity>,
        categories: Map<Long, CategoryEntity>
    ): String {
        if (expenses.isEmpty()) {
            return "Contexto: el usuario aún no tiene gastos registrados este mes."
        }
        val totalCents = expenses.sumOf { it.amountCents }
        val lines = expenses.joinToString("\n") { e ->
            val date = Instant.ofEpochMilli(e.timestamp)
                .atZone(ZoneId.systemDefault())
                .format(dateFormatter)
            val category = categories[e.categoryId]?.name ?: "Sin categoría"
            "- $date | ${e.merchant ?: "?"} | ${"%.2f".format(e.amountCents / 100.0)} € | $category"
        }
        return "Contexto: gastos del mes actual (total: ${"%.2f".format(totalCents / 100.0)} €)\n$lines"
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "Eres SpentIA, un asistente de finanzas personales. Respondes SIEMPRE en español, " +
                "de forma clara, breve y cercana. Solo respondes sobre los datos de gasto " +
                "proporcionados en el contexto. Si detectas patrones (horarios, comercios " +
                "recurrentes, picos de gasto), menciónalo. Los importes están en euros."
    }
}
