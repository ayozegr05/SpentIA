package com.spentia.app.data.repository

import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.spentia.app.BuildConfig
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.remote.Content
import com.spentia.app.data.remote.GenerateContentRequest
import com.spentia.app.data.remote.GeminiClient
import com.spentia.app.data.remote.GenerateContentResponse
import com.spentia.app.data.remote.InlineData
import com.spentia.app.data.remote.Part
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class GeminiRepository(
    private val expenseRepository: ExpenseRepository,
    private val categoryRepository: CategoryRepository
) {

    private val dateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd/MM HH:mm")

    private val modelChain = listOf(
        "gemini-3.1-flash-lite",
        "gemini-3.5-flash-lite",
        "gemini-3.6-flash",
        "gemini-3.8-flash"
    )

    var lastModelUsed: String? = null
        private set

    private suspend fun generateWithFallback(
        request: GenerateContentRequest
    ): GenerateContentResponse {
        var lastError: Exception? = null
        modelChain.forEachIndexed { index, model ->
            try {
                val response = GeminiClient.api.generateContent(
                    "v1beta/models/$model:generateContent",
                    BuildConfig.GEMINI_API_KEY, request
                )
                lastModelUsed = model
                return response
            } catch (e: Exception) {
                lastError = e
                if (index < modelChain.lastIndex) delay(400L * (index + 1))
            }
        }
        throw lastError ?: IllegalStateException("Todos los modelos fallaron")
    }

    suspend fun ask(question: String): String {
        if (BuildConfig.GEMINI_API_KEY.isBlank()) {
            return "Falta la GEMINI_API_KEY. Sácala gratis en aistudio.google.com " +
                "y añádela en local.properties, luego recompila la app."
        }

        val expenses = expenseRepository.getCurrentMonth()
            .filter { it.type != "INCOME" }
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
            val response = generateWithFallback(request)
            response.candidates
                ?.firstOrNull()?.content?.parts
                ?.firstOrNull()?.text
                ?: "El modelo no devolvió respuesta."
        } catch (e: Exception) {
            "Error al consultar Gemini: ${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    /**
     * Analiza un ticket escaneado con Gemini Vision y devuelve los datos
     * estructurados del ticket (comercio, total, moneda, fecha, categoría
     * sugerida entre las categorías del usuario).
     */
    suspend fun analyzeTicket(
        imageBase64: String,
        mimeType: String,
        categories: List<CategoryEntity>
    ): Result<TicketAnalysis> {
        if (BuildConfig.GEMINI_API_KEY.isBlank()) {
            return Result.failure(
                IllegalStateException("Falta la GEMINI_API_KEY en local.properties")
            )
        }

        val categoryNames = categories.joinToString(", ") { it.name }
        val prompt =
            "Analiza esta imagen de un ticket de compra y responde SOLO con un JSON " +
                "válido, sin markdown ni texto extra, con esta estructura exacta: " +
                "{\"merchant\": \"nombre del comercio (si es un ingreso, " +
                "el nombre de quien envía el dinero)\", \"total\": número decimal con " +
                "el importe TOTAL pagado, \"currency\": \"EUR|USD|GBP\", " +
                "\"date\": \"YYYY-MM-DD o null\", \"time\": \"HH:MM en 24h o null\", " +
                "\"category\": \"una de estas: " +
                "$categoryNames o null\", " +
                "\"payMethod\": \"paypal si la imagen es un pago o captura de " +
                "PayPal (logo PayPal, 'Paga con PayPal', 'PayPal Checkout'), " +
                "bizum si la imagen es un envío o cobro de Bizum (palabra " +
                "'Bizum', importe con teléfono), en otro caso null\", " +
                "\"direction\": \"INCOME si el dinero ENTRA al usuario " +
                "('Has recibido', 'Te han enviado', 'Remitente', 'Ingreso', " +
                "'Abono', 'Devolución', 'Reembolso'), EXPENSE si sale (compra, " +
                "pago, envío, ticket)\", " +
                "\"installment\": true si la imagen muestra " +
                "un pago a plazos ('Paga en 3 plazos', 'Pay in 3', 'cuotas', " +
                "'installment'), en otro caso false}. Si un campo no es legible, " +
                "usa null. " +
                "Para date: es la fecha de COMPRA/emisión del ticket (suele estar " +
                "junto al total o a la hora). IGNORA fechas de caducidad de la " +
                "tarjeta, promociones o programas de fidelidad. Si el ticket no " +
                "muestra el año impreso, usa el año ${LocalDate.now().year} " +
                "(el actual); nunca inventes un año distinto. HOY es " +
                "${LocalDate.now()}: si la imagen dice \"Hoy\" usa esa fecha, " +
                "si dice \"Ayer\" usa el día anterior, y si muestra solo día y " +
                "mes, usa ese día y mes. Nunca devuelvas una fecha posterior a " +
                "hoy. Si no hay fecha clara de compra, usa null, no inventes."

        return try {
            val request = GenerateContentRequest(
                contents = listOf(
                    Content(
                        role = "user",
                        parts = listOf(
                            Part(inlineData = InlineData(mimeType, imageBase64)),
                            Part(text = prompt)
                        )
                    )
                )
            )
            val response = generateWithFallback(request)
            val text = response.candidates
                ?.firstOrNull()?.content?.parts
                ?.firstOrNull { it.text != null }?.text
                ?: return Result.failure(IllegalStateException("El modelo no devolvió respuesta"))

            val analysis = parseTicketJson(text)
                ?: return Result.failure(IllegalStateException("No se pudo interpretar el ticket"))
            Result.success(analysis.copy(modelUsed = lastModelUsed))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseTicketJson(raw: String): TicketAnalysis? {
        val cleaned = raw.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        return try {
            Gson().fromJson(cleaned, TicketAnalysis::class.java)
        } catch (e: JsonSyntaxException) {
            null
        }
    }

    data class TicketAnalysis(
        val merchant: String? = null,
        val total: Double? = null,
        val currency: String? = "EUR",
        val date: String? = null,
        val time: String? = null,
        val category: String? = null,
        val payMethod: String? = null,
        val installment: Boolean? = null,
        val direction: String? = null,
        val modelUsed: String? = null
    )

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
