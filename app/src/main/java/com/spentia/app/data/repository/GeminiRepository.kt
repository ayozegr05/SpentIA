package com.spentia.app.data.repository

import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.spentia.app.BuildConfig
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.remote.Content
import com.spentia.app.data.remote.GenerateContentRequest
import com.spentia.app.data.remote.GenerateContentResponse
import com.spentia.app.data.remote.GeminiClient
import com.spentia.app.data.remote.InlineData
import com.spentia.app.data.remote.Part
import kotlinx.coroutines.delay
import retrofit2.HttpException
import java.time.LocalDate

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gemini client for ticket-image analysis ONLY. The assistant chat is
 * fully local (LocalAssistant) — this repository never reads Room data
 * and never sends financial records anywhere.
 */
@Singleton
class GeminiRepository @Inject constructor() {

    private val modelChain = listOf(
        "gemini-3.1-flash-lite",
        "gemini-3.5-flash-lite",
        "gemini-3.6-flash",
        "gemini-3.8-flash"
    )

    var lastModelUsed: String? = null
        private set

    private suspend fun generateWithFallback(
        request: GenerateContentRequest,
        models: List<String> = modelChain
    ): GenerateContentResponse {
        var lastError: Exception? = null
        models.forEachIndexed { index, model ->
            // Un 503 es saturación momentánea: se reintenta con espera
            // creciente antes de saltar al siguiente modelo. Los 4xx no
            // mejoran reintentando, así que se salta directo.
            var attempt = 0
            var retryable = true
            while (attempt < 3 && retryable) {

                try {
                    val response = GeminiClient.api.generateContent(
                        "v1beta/models/$model:generateContent",
                        BuildConfig.GEMINI_API_KEY, request
                    )
                    lastModelUsed = model
                    return response
                } catch (e: Exception) {
                    lastError = e
                    retryable = e is HttpException && e.code() >= 500
                    attempt++
                    if (retryable) delay(700L * attempt)
                }
            }
            if (index < models.lastIndex) delay(400L * (index + 1))
        }
        throw lastError ?: IllegalStateException("Todos los modelos fallaron")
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
        // Sin default: con todos los campos con valor por defecto el
        // compilador genera un ctor no-arg que Gson usa — un "EUR"
        // implícito se colaría cuando el modelo omite la moneda.
        val currency: String? = null,
        val date: String? = null,
        val time: String? = null,
        val category: String? = null,
        val payMethod: String? = null,
        val installment: Boolean? = null,
        val direction: String? = null,
        val modelUsed: String? = null
    )
}
