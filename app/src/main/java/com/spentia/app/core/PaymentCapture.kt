package com.spentia.app.core

import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.parser.NotificationParser
import kotlinx.coroutines.delay

/**
 * Pipeline compartida de captura de pagos:
 * texto de notificación -> regla de comercio -> parser de importe -> Room.
 *
 * La usa el NotificationListenerService con las notificaciones reales.
 * Las notificaciones propias de la app (avisos de captura) se descartan
 * siempre para evitar realimentación.
 *
 * Deduplicación entre fuentes: un mismo pago suele notificar dos apps
 * (p.ej. Google Wallet + el banco). Si llega un movimiento con el mismo
 * importe en la ventana [DEDUP_WINDOW_MS] desde OTRO paquete, se fusiona
 * en vez de duplicar: la fuente con mejor ranking (banco > wallet)
 * aporta comercio y paquete al gasto existente.
 */
object PaymentCapture {

    private const val DEDUP_WINDOW_MS = 10 * 60 * 1000L
    private const val PAYPAL_PKG = "com.paypal.android.p2pmobile"
    private const val PLAN_CHECK_DELAY_MS = 20_000L
    private const val PLAN_CHECK_LOOKBACK_MS = 90_000L

    sealed class CaptureResult {
        data class Inserted(val expense: ExpenseEntity) : CaptureResult()
        data class Merged(val expense: ExpenseEntity) : CaptureResult()
        data class Discarded(val reason: String) : CaptureResult()
    }

    suspend fun process(
        db: SpentIADatabase,
        packageName: String,
        title: String?,
        text: String?,
        ignoreKeywords: Set<String> = emptySet()
    ): CaptureResult {
        // Las notis propias (avisos "Nuevo gasto...") nunca se procesan.
        if (packageName == "com.spentia.app") return CaptureResult.Discarded("notificación propia")
        val content = listOfNotNull(title, text).joinToString(" ").trim()
        if (content.isBlank()) return CaptureResult.Discarded("vacía")
        // Palabras ignoradas por el usuario (Saveback, transferencias
        // entre cuentas propias, publi recurrente...).
        ignoreKeywords.firstOrNull { content.contains(it, ignoreCase = true) }
            ?.let { return CaptureResult.Discarded("palabra ignorada: $it") }
        if (NotificationParser.isPromotion(content)) {
            return CaptureResult.Discarded("publicidad")
        }

        // Una noti con importe pero sin vocabulario de transacción es
        // casi seguro marketing ("1.200 ETFs... 1€ de comisión"). Se
        // exime Wallet, que legitima manda texto pelado
        // ("LIMA&LIMON 2,40€ con Visa Card") sin verbo.
        if (packageName != "com.google.android.apps.walletnfcrel" &&
            !NotificationParser.hasTransactionHint(content)
        ) {
            return CaptureResult.Discarded("sin vocabulario de transacción")
        }

        val parsed = NotificationParser.extractAmount(content)
            ?: return CaptureResult.Discarded("sin importe reconocible")

        // PayPal "se ha completado" es ambiguo: puede ser el resumen del
        // TOTAL de un plan a plazos (llega una cuota de OTRO importe) o un
        // pago real (llega el cargo del MISMO importe -> la dedup fusiona).
        // Se espera a ver qué cargo llega: si aparece uno de otro importe,
        // el total era informativo y se descarta.
        if (packageName == PAYPAL_PKG &&
            NotificationParser.isInstallmentPlanTotal(content)
        ) {
            delay(PLAN_CHECK_DELAY_MS)
            val others = db.expenseDao().findRecentFromOtherSources(
                System.currentTimeMillis() - PLAN_CHECK_LOOKBACK_MS,
                packageName
            )
            val cuotas = others.filter { it.amountCents != parsed.cents }
            if (cuotas.isNotEmpty()) {
                // El total del plan se descarta, pero su texto lleva el
                // comercio real ("Tu compra en Temu.com"): se lo pasamos
                // a las cuotas capturadas como "en PayPal".
                val merchant = extractMerchant(content)
                if (merchant != null) {
                    cuotas.filter {
                        it.merchant.isNullOrBlank() ||
                            it.merchant.equals("PayPal", ignoreCase = true)
                    }.forEach {
                        db.expenseDao().update(it.copy(merchant = merchant))
                    }
                }
                return CaptureResult.Discarded("total informativo de plan a plazos")
            }
        }

        // La regla sirve para categorizar/comercio conocido; sin regla el
        // gasto se captura igualmente como "sin categoría".
        val rule = db.merchantRuleDao().getEnabled()
            .firstOrNull { content.contains(it.keyword, ignoreCase = true) }

        val merchant = rule?.merchantName ?: extractMerchant(content)
        val expense = ExpenseEntity(
            amountCents = parsed.cents,
            currency = parsed.currency,
            merchant = merchant,
            categoryId = rule?.categoryId,
            sourcePackage = packageName,
            rawText = content,
            type = NotificationParser.detectDirection(content).name,
            payMethod = if (packageName == PAYPAL_PKG ||
                merchant.equals("PayPal", ignoreCase = true)
            ) "PayPal" else null
        )

        // Plazo ya confirmado a mano desde el aviso: el cargo real que
        // llega después se fusiona con él.
        if (expense.type != "INCOME") {
            InstallmentPlans.absorbIntoConfirmed(
                db, packageName, content, parsed.cents, parsed.currency
            )?.let { return CaptureResult.Merged(it) }
        }

        // Dedup entre fuentes: mismo importe, ventana reciente, otro paquete.
        val since = System.currentTimeMillis() - DEDUP_WINDOW_MS
        val dup = db.expenseDao().findRecentDuplicate(
            parsed.cents, parsed.currency, since
        )
        if (dup != null && dup.sourcePackage != packageName) {
            if (sourceRank(packageName) <= sourceRank(dup.sourcePackage)) {
                // Si el guardado venía de PayPal, el banco que llega después
                // aporta la cuenta origen; el método queda como PayPal.
                return if (dup.sourcePackage == PAYPAL_PKG) {
                    val enriched = dup.copy(
                        sourcePackage = packageName,
                        payMethod = "PayPal"
                    )
                    db.expenseDao().update(enriched)
                    CaptureResult.Merged(InstallmentPlans.linkIfMatches(db, enriched))
                } else {
                    CaptureResult.Discarded("duplicado: ya registrado por otra app")
                }
            }
            val isPaypal = packageName == PAYPAL_PKG
            val merged = dup.copy(
                merchant = expense.merchant ?: dup.merchant,
                categoryId = expense.categoryId ?: dup.categoryId,
                sourcePackage = if (isPaypal) dup.sourcePackage else packageName,
                payMethod = if (isPaypal || dup.sourcePackage == PAYPAL_PKG)
                    "PayPal" else dup.payMethod,
                rawText = content,
                type = expense.type
            )
            db.expenseDao().update(merged)
            return CaptureResult.Merged(InstallmentPlans.linkIfMatches(db, merged))
        }

        val id = db.expenseDao().insert(expense)
        var linked = InstallmentPlans.linkIfMatches(db, expense.copy(id = id))
        // Viaje activo: entra solo el gasto discrecional (fuera ingresos,
        // plazos, PayPal y recurrentes). Se resuelve después de enlazar
        // plazos para no contar cuotas.
        TripLinker.autoTripId(db, linked)?.let { tripId ->
            linked = linked.copy(tripId = tripId)
            db.expenseDao().update(linked)
        }
        return CaptureResult.Inserted(linked)
    }

    /**
     * Ranking de fuente: el banco real trae mejor comercio que Google
     * Wallet ("MULTIDULCE" vs "Republic Visa Card") y PayPal nombra el
     * comercio real ("Tu compra en AliExpress" vs "en PayPal").
     * A mayor rango, mejor fuente para fusionar.
     */
    private fun sourceRank(pkg: String): Int = when (pkg) {
        "com.google.android.apps.walletnfcrel" -> 1
        PAYPAL_PKG -> 3
        else -> 2
    }

    /**
     * PayPal: "Tu compra en AliExpress — El pago de..." → el comercio
     * real va entre "compra en" y el guion/punto de cierre.
     */
    private val paypalMerchantRegex = Regex(
        """compra en\s+(.+?)\s*(?:[—–-]|\.\s|$)""",
        RegexOption.IGNORE_CASE
    )

    /** Revolut/otros: "Ayoze Gomez Rosa te ha enviado dinero" → remitente. */
    private val senderRegex = Regex(
        """((?:[A-ZÁÉÍÓÚÑ][\p{L}.'\-]*\s+){1,4})te ha enviado""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Heurística para sacar el comercio del texto cuando no hay regla:
     * primero el formato propio de PayPal, luego el remitente de una
     * transferencia recibida; si no, "en MERCADONA", "at TESCO",
     * "de GOMEZ ROSA".
     */
    private fun extractMerchant(content: String): String? =
        paypalMerchantRegex.find(content)
            ?.groupValues?.get(1)?.trim()?.take(40)
            ?: senderRegex.find(content)
                ?.groupValues?.get(1)?.trim()?.take(40)
            ?: Regex(
                """(?:en|at|de|from)\s+([A-ZÁÉÍÓÚÑ][A-ZÁÉÍÓÚÑ0-9 .,&\-']{1,39})""",
                RegexOption.IGNORE_CASE
            ).find(content)
                ?.groupValues?.get(1)
                ?.trim()
                ?.take(40)
}
