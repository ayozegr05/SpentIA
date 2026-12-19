package com.spentia.app.data.repository

import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.spentia.app.BuildConfig
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.countsInTotals
import com.spentia.app.data.local.entity.isSpendOffset
import com.spentia.app.data.money.FxRateMap
import com.spentia.app.data.money.convertedIncome
import com.spentia.app.data.money.convertedNet
import com.spentia.app.data.money.fxKeys
import com.spentia.app.data.remote.ChatMessage
import com.spentia.app.data.remote.ChatRequest
import com.spentia.app.data.remote.Content
import com.spentia.app.data.remote.GenerateContentRequest
import com.spentia.app.data.remote.GeminiClient
import com.spentia.app.data.remote.GenerateContentResponse
import com.spentia.app.data.remote.InlineData
import com.spentia.app.data.remote.OpenRouterClient
import com.spentia.app.data.remote.Part
import kotlinx.coroutines.delay
import retrofit2.HttpException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GeminiRepository @Inject constructor(
    private val expenseRepository: ExpenseRepository,
    private val categoryRepository: CategoryRepository,
    private val tripRepository: TripRepository,
    private val fxRates: FxRateRepository
) {

    private val dateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd/MM/yy HH:mm")

    private val modelChain = listOf(
        "gemini-3.1-flash-lite",
        "gemini-3.5-flash-lite",
        "gemini-3.6-flash",
        "gemini-3.8-flash"
    )

    // Para el chat se invierte el orden: los modelos mas capaces primero.
    // El escaner sigue con modelChain (lites primero: mas cuota y mas rapidos).
    private val chatGeminiChain = modelChain.asReversed()

    // El chat prueba primero OpenRouter (modelos gratuitos capaces) y cae
    // a Gemini si falla o se agota el cupo diario del free tier.
    // Nemotron :free queda fuera de las consultas de gastos: sus Trial
    // Terms limitan el servicio a evaluación y excluyen datos
    // financieros/personales (F1-05).
    private val openRouterChain = listOf(
        "google/gemma-4-31b-it:free",
        "openrouter/free"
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

    private suspend fun generateWithOpenRouter(userText: String): String {
        var lastError: Exception? = null
        for (model in openRouterChain) {
            var attempt = 0
            var retryable = true
            while (attempt < 2 && retryable) {
                try {
                    val response = OpenRouterClient.api.chat(
                        "Bearer ${BuildConfig.OPENROUTER_API_KEY}",
                        ChatRequest(
                            model = model,
                            messages = listOf(
                                ChatMessage("system", SYSTEM_PROMPT),
                                ChatMessage("user", userText)
                            )
                        )
                    )
                    val text = response.choices?.firstOrNull()?.message?.content
                    if (!text.isNullOrBlank()) {
                        lastModelUsed = model
                        return text
                    }
                    lastError = IllegalStateException("Respuesta vacía de $model")
                    retryable = false
                } catch (e: Exception) {
                    lastError = e
                    retryable = e is HttpException && e.code() >= 500
                    attempt++
                    if (retryable) delay(600L * attempt)
                }
            }
        }
        throw lastError ?: IllegalStateException("OpenRouter sin respuesta")
    }

    suspend fun ask(question: String): String {
        if (BuildConfig.GEMINI_API_KEY.isBlank() &&
            BuildConfig.OPENROUTER_API_KEY.isBlank()
        ) {
            return "Falta la API key. Saca GEMINI_API_KEY gratis en " +
                "aistudio.google.com u OPENROUTER_API_KEY en openrouter.ai " +
                "y añádela en local.properties, luego recompila la app."
        }

        val expenses = expenseRepository.getAll()
        val categories = categoryRepository.getAll().associateBy { it.id }
        val trips = tripRepository.getAll().associateBy { it.id }
        // FX-01: totales EUR convertidos en el contexto — las líneas
        // conservan su divisa original.
        val rates = fxRates.ratesFor(expenses.fxKeys().map { it.first }.toSet())
        val context = buildContext(expenses, categories, trips, rates)
        val prompt = "$context\n\nPregunta del usuario: $question"

        if (BuildConfig.OPENROUTER_API_KEY.isNotBlank()) {
            try {
                return generateWithOpenRouter(prompt)
            } catch (_: Exception) {
                // OpenRouter caído o cupo diario agotado: cadena Gemini
            }
        }
        if (BuildConfig.GEMINI_API_KEY.isBlank()) {
            return "OpenRouter falló y no hay GEMINI_API_KEY de respaldo. " +
                "Prueba de nuevo en unos segundos."
        }

        return try {
            val request = GenerateContentRequest(
                systemInstruction = Content(parts = listOf(Part(SYSTEM_PROMPT))),
                contents = listOf(
                    Content(
                        role = "user",
                        parts = listOf(Part(prompt))
                    )
                )
            )
            val response = generateWithFallback(request, chatGeminiChain)
            response.candidates
                ?.firstOrNull()?.content?.parts
                ?.firstOrNull()?.text
                ?: "El modelo no devolvió respuesta."
        } catch (e: Exception) {
            if (e is HttpException && e.code() >= 500)
                "Gemini está saturado ahora mismo (error ${e.code()}). " +
                    "Prueba de nuevo en unos segundos."
            else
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

    private fun buildContext(
        expenses: List<ExpenseEntity>,
        categories: Map<Long, CategoryEntity>,
        trips: Map<Long, com.spentia.app.data.local.entity.TripEntity>,
        rates: FxRateMap
    ): String {
        if (expenses.isEmpty()) {
            return "Contexto: el usuario aún no tiene movimientos registrados."
        }
        val monthFmt = DateTimeFormatter.ofPattern("MM/yyyy")
        val dayFmt = DateTimeFormatter.ofPattern("dd/MM/yy")
        val zone = ZoneId.systemDefault()
        fun monthOf(ts: Long) = Instant.ofEpochMilli(ts).atZone(zone).format(monthFmt)
        fun dayOf(ts: Long) = Instant.ofEpochMilli(ts).atZone(zone).format(dayFmt)
        val monthOrder = compareByDescending<String> {
            it.substring(3) + it.substring(0, 2)
        }
        // FX-01: la línea lleva la divisa ORIGINAL (no siempre €) y el
        // signo distingue ingreso, devolución y reembolso compartido.
        val lines = expenses.joinToString("\n") { e ->
            val date = Instant.ofEpochMilli(e.timestamp)
                .atZone(zone)
                .format(dateFormatter)
            val category = categories[e.categoryId]?.name ?: "Sin categoría"
            val kind = when (e.type) {
                "INCOME" -> "ingreso +"
                "REFUND" -> "devolución +"
                "REIMBURSEMENT" -> "reembolso compartido +"
                else -> "gasto -"
            }
            val note = e.note?.takeIf { it.isNotBlank() }?.let { " | nota: $it" } ?: ""
            val trip = trips[e.tripId]?.let { " | viaje: ${it.name}" } ?: ""
            "- $date | ${e.merchant ?: "?"} | $kind${"%.2f".format(e.amountCents / 100.0)} ${e.currency} | $category$note$trip"
        }
        // Totales por mes YA convertidos a EUR: gastado = neto
        // (gasto − devoluciones − reembolsos), ingresado = ingreso
        // ordinario. "≈" marca equivalentes con tipo BCE.
        val byMonth = expenses
            .groupBy { monthOf(it.timestamp) }
            .toSortedMap(monthOrder)
            .entries
            .joinToString("\n") { (month, list) ->
                val net = list.convertedNet(rates)
                val inc = list.convertedIncome(rates)
                "- $month: gastado (neto) ${"%.2f".format(net.knownCents / 100.0)} €" +
                    (if (net.hasConverted) " ≈" else "") +
                    ", ingresado ${"%.2f".format(inc.knownCents / 100.0)} €" +
                    (if (net.missingCount > 0) " (${net.missingCount} sin tipo de cambio)" else "") +
                    " (${list.size} movimientos)"
            }
        // Gasto por categoría dentro de cada mes, ya sumado y en NETO
        // (los reintegros restan de su categoría): el modelo no tiene
        // que hacer aritmética sobre las líneas sueltas.
        val byMonthCategory = expenses
            .groupBy { monthOf(it.timestamp) }
            .toSortedMap(monthOrder)
            .entries
            .joinToString("\n") { (month, list) ->
                val cats = list
                    .filter { it.countsInTotals() || it.isSpendOffset() }
                    .groupBy { it.categoryId }
                    .map { (cid, l) ->
                        val t = l.convertedNet(rates)
                        val back = l.filter { it.isSpendOffset() }
                            .convertedNet(rates).knownCents.let { -it }
                        Triple(
                            categories[cid]?.name ?: "Sin categoría",
                            t.knownCents,
                            back
                        )
                    }
                    .sortedByDescending { it.second }
                    .joinToString(", ") {
                        "${it.first} ${"%.2f".format(it.second / 100.0)} €" +
                            if (it.third > 0)
                                " (${"%.2f".format(it.third / 100.0)} € devueltos)"
                            else ""
                    }
                "- $month: $cats"
            }
        val tripsSection = trips.values
            .sortedByDescending { it.startDate }
            .joinToString("\n") { t ->
                val own = expenses.filter { it.tripId == t.id }
                val spent = own.filter { it.countsInTotals() }
                    .convertedNet(rates).knownCents
                val back = own.filter { it.isSpendOffset() }
                    .convertedNet(rates).knownCents.let { -it }
                "- ${t.name} (${dayOf(t.startDate)}–${dayOf(t.endDate)}): " +
                    "neto ${"%.2f".format((spent - back) / 100.0)} € " +
                    "(gastado ${"%.2f".format(spent / 100.0)} €, " +
                    "devueltos ${"%.2f".format(back / 100.0)} €, " +
                    "${own.size} movimientos)"
            }
        return "Contexto: TODOS los movimientos del usuario, con su fecha " +
            "(los gastos van con -, los ingresos con +). HOY es ${LocalDate.now()}. " +
            "El usuario puede preguntar por cualquier mes, año, categoría, " +
            "comercio, viaje o texto de nota.\n" +
            "Totales por mes:\n$byMonth\n\n" +
            "Gasto por categoría y mes:\n$byMonthCategory\n\n" +
            "Viajes:\n$tripsSection\n\n" +
            "Movimientos:\n$lines"
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "Eres SpentIA, un asistente de finanzas personales. Respondes SIEMPRE en español, " +
                "de forma clara, breve y cercana. Solo respondes sobre los datos " +
                "proporcionados en el contexto, que cubren TODO el historial del " +
                "usuario (todos los meses, gastos e ingresos, con categorías y notas). " +
                "Para preguntas por periodo (mes, año, semana) suma solo los " +
                "movimientos de ese periodo según su fecha; para preguntas por " +
                "concepto (un viaje, un comercio) filtra por comercio, categoría " +
                "y texto de la nota. IMPORTANTE: para totales por mes o por " +
                "categoría usa SIEMPRE los agregados ya calculados del contexto " +
                "(totales por mes, gasto por categoría y mes, viajes); no sumes " +
                "las líneas tú mismo. Las líneas detalladas sirven para " +
                "comercios concretos y notas. Para preguntas sobre un viaje o " +
                "concepto concreto (ej. 'la graciosa') cuenta los movimientos " +
                "etiquetados con 'viaje:' y también los que lleven el nombre en " +
                "la nota, aunque sean de otro mes. REGLA DE ORO: al dar un " +
                "total, balance o suma de un conjunto de movimientos, muestra " +
                "SIEMPRE los sumandos con su importe y la suma paso a paso " +
                "antes del resultado final; nunca des un total sin mostrarlo. " +
                "Si pide un balance o resumen, muestra SIEMPRE gastos, ingresos " +
                "y neto (gastos - ingresos) por separado; no des solo gastos. " +
                "Si detectas patrones (comercios recurrentes, picos de gasto), " +
                "menciónalo. Los importes están en euros."
    }
}
