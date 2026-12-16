package com.spentia.app.core

import androidx.room.withTransaction
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CaptureOutcome
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.parser.NotificationParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.text.Normalizer

/**
 * Pipeline compartida de captura de pagos:
 * texto de notificación -> regla de comercio -> parser de importe -> Room.
 *
 * La usa el NotificationListenerService con las notificaciones reales.
 * Las notificaciones propias de la app (avisos de captura) se descartan
 * siempre para evitar realimentación.
 *
 * Identidad a dos niveles (DEDUP-01a):
 *
 * - Identidad de EVENTO (tabla capture_events): una entrega ya
 *   procesada (paquete + clave SBN + postTime + hash idénticos) no
 *   vuelve a mutar nada — sobrevive a reenvíos del sistema y reinicios
 *   del proceso. Una repost con postTime distinto NO es replay: si no
 *   puede distinguirse de una compra legítima, se conserva el
 *   movimiento. La clave SBN o el hash por separado NUNCA prueban una
 *   transacción.
 *
 * - Identidad de TRANSACCIÓN (política source-aware): las fuentes
 *   tienen rol — bancos (instituciones financieras independientes),
 *   intermediarios (Wallet, PayPal) y canales (Gmail). Un cargo solo
 *   puede fusionar banco<->intermediario/canal, nunca banco<->banco.
 *   Importe + moneda + dirección + ventana solo generan CANDIDATOS; la
 *   fusión exige corroboración contextual y un único candidato
 *   plausible. Sin identidad suficiente el movimiento se inserta por
 *   separado — nunca se descarta silenciosamente.
 *
 * Atomicidad: la decisión de dedup y la mutación financiera ocurren
 * dentro de una transacción Room, serializada por [captureMutex]. No
 * hay esperas externas dentro de la sección crítica.
 */
object PaymentCapture {

    private const val DEDUP_WINDOW_MS = 10 * 60 * 1000L
    private const val PAYPAL_PKG = "com.paypal.android.p2pmobile"
    const val GMAIL_PKG = "com.google.android.gm"
    private const val WALLET_PKG = "com.google.android.apps.walletnfcrel"
    private const val DAY_MS = 86_400_000L
    private const val EVENT_RETENTION_MS = 30 * DAY_MS

    /**
     * Gmail solo cuenta si el remitente (título de la noti) es PayPal:
     * los cargos de "Paga en 3 plazos" se avisan por correo días antes
     * de que el banco los notifique.
     */
    fun isPaypalMail(packageName: String, title: String?): Boolean =
        packageName == GMAIL_PKG && title?.contains("paypal", ignoreCase = true) == true

    /**
     * Serializa la sección decidir+mutar de [process]. Es local al
     * proceso: otros escritores (edición manual, restore, recordatorios)
     * no la comparten — cada captura sigue siendo atómica porque la
     * lectura+decisión+escritura van en una única transacción Room.
     */
    private val captureMutex = Mutex()

    sealed class CaptureResult {
        data class Inserted(val expense: ExpenseEntity) : CaptureResult()
        data class Merged(val expense: ExpenseEntity) : CaptureResult()
        data class Discarded(val reason: String) : CaptureResult()

        /** El evento (paquete + clave + postTime + contenido) ya fue procesado. */
        data object Replayed : CaptureResult()
    }

    suspend fun process(
        db: SpentIADatabase,
        packageName: String,
        title: String?,
        text: String?,
        ignoreKeywords: Set<String> = emptySet(),
        sbnKey: String? = null,
        postTime: Long? = null
    ): CaptureResult {
        // Las notis propias (avisos "Nuevo gasto...") nunca se procesan.
        if (packageName == "com.spentia.app") return CaptureResult.Discarded("notificación propia")
        val content = listOfNotNull(title, text).joinToString(" ").trim()
        if (content.isBlank()) return CaptureResult.Discarded("vacía")
        if (packageName == GMAIL_PKG && !isPaypalMail(packageName, title)) {
            return CaptureResult.Discarded("correo que no es de PayPal")
        }
        val paypalLike = packageName == PAYPAL_PKG || packageName == GMAIL_PKG

        // Comprobaciones que pueden descartar sin tocar BD — si descartan,
        // el descarte se registra igualmente como evento procesado.
        var parsed: NotificationParser.ParsedAmount? = null
        val early: CaptureResult.Discarded? = run {
            // Palabras ignoradas por el usuario (Saveback, transferencias
            // entre cuentas propias, publi recurrente...).
            ignoreKeywords.firstOrNull { content.contains(it, ignoreCase = true) }
                ?.let { return@run CaptureResult.Discarded("palabra ignorada: $it") }
            if (NotificationParser.isPromotion(content)) {
                return@run CaptureResult.Discarded("publicidad")
            }

            // Una noti con importe pero sin vocabulario de transacción es
            // casi seguro marketing ("1.200 ETFs... 1€ de comisión"). Se
            // exime Wallet, que legitima manda texto pelado
            // ("LIMA&LIMON 2,40€ con Visa Card") sin verbo.
            if (packageName != WALLET_PKG &&
                !NotificationParser.hasTransactionHint(content)
            ) {
                return@run CaptureResult.Discarded("sin vocabulario de transacción")
            }

            val analysis = NotificationParser.analyzeAmount(content)
            parsed = analysis.amount ?: return@run CaptureResult.Discarded(
                when (analysis.rejection) {
                    NotificationParser.Rejection.AMBIGUOUS ->
                        "importe ambiguo (varios valores)"
                    NotificationParser.Rejection.INVALID_TOKEN ->
                        "importe no válido o fuera de rango"
                    else -> "sin importe reconocible"
                }
            )

            // PayPal (app o correo): recordatorios de cuota futura no son
            // gastos; los totales de plan ambiguos no crean ni mutan nada
            // sin corroboración — ya no hay espera de 20 s ni descarte por
            // cargos ajenos cercanos (D9/D12).
            when (if (paypalLike) NotificationParser.classifyPaypalMessage(content)
                else NotificationParser.PaypalClass.OTHER) {
                NotificationParser.PaypalClass.UPCOMING ->
                    return@run CaptureResult.Discarded("recordatorio de pago próximo")
                NotificationParser.PaypalClass.PLAN_TOTAL_AMBIGUOUS ->
                    return@run CaptureResult.Discarded(
                        "plan total ambiguo: sin corroboración"
                    )
                else -> Unit
            }
            null
        }

        val hash = contentHash(content)
        val eventTime = postTime ?: System.currentTimeMillis()
        return captureMutex.withLock {
            db.withTransaction {
                // Retención antes de la búsqueda: un evento expirado no
                // puede colapsar una entrega nueva.
                db.captureEventDao().deleteBefore(
                    System.currentTimeMillis() - EVENT_RETENTION_MS
                )
                // Identidad de evento: misma entrega (clave + postTime +
                // contenido) -> ya procesada. Se revisa TODA la historia
                // retenida de la clave, no solo la última revisión: una
                // republicación con postTime nuevo es evento nuevo.
                if (sbnKey != null) {
                    val replayed = db.captureEventDao()
                        .findByKey(packageName, sbnKey)
                        .any { it.postTime == eventTime && it.contentHash == hash }
                    if (replayed) return@withTransaction CaptureResult.Replayed
                }

                // Descarte temprano (sin gasto): se registra como evento
                // procesado para correlación, igual que el resto.
                if (early != null) {
                    db.captureEventDao().insert(
                        CaptureEventEntity(
                            sourcePackage = packageName,
                            sbnKey = sbnKey,
                            postTime = eventTime,
                            contentHash = hash,
                            outcome = CaptureOutcome.DISCARDED,
                            reason = early.reason,
                            expenseId = null
                        )
                    )
                    return@withTransaction early
                }

                val (result, note) = decideAndRecord(
                    db, packageName, content, parsed!!, paypalLike
                )

                db.captureEventDao().insert(
                    CaptureEventEntity(
                        sourcePackage = packageName,
                        sbnKey = sbnKey,
                        postTime = eventTime,
                        contentHash = hash,
                        outcome = when (result) {
                            is CaptureResult.Inserted -> CaptureOutcome.INSERTED
                            is CaptureResult.Merged -> CaptureOutcome.MERGED
                            is CaptureResult.Discarded -> CaptureOutcome.DISCARDED
                            CaptureResult.Replayed -> CaptureOutcome.DISCARDED
                        },
                        reason = note ?: (result as? CaptureResult.Discarded)?.reason,
                        expenseId = when (result) {
                            is CaptureResult.Inserted -> result.expense.id
                            is CaptureResult.Merged -> result.expense.id
                            else -> null
                        }
                    )
                )
                result
            }
        }
    }

    /**
     * Decide y muta dentro de la transacción: absorb de plazo
     * confirmado, provisional Gmail, dedup entre fuentes e inserción.
     * Devuelve el resultado y una nota diagnóstica opcional para el
     * registro del evento.
     */
    private suspend fun decideAndRecord(
        db: SpentIADatabase,
        packageName: String,
        content: String,
        parsed: NotificationParser.ParsedAmount,
        paypalLike: Boolean
    ): Pair<CaptureResult, String?> {
        val rule = db.merchantRuleDao().getEnabled()
            .firstOrNull { content.contains(it.keyword, ignoreCase = true) }

        // PayPal: solo formatos reconocidos aportan comercio — el
        // fallback de conectores genéricos ("en proceso" -> "proceso")
        // no puede inventar un comercio para esta fuente.
        val merchant = rule?.merchantName ?: when (packageName) {
            GMAIL_PKG, PAYPAL_PKG -> paypalMerchantOf(content) ?: "PayPal"
            else -> extractMerchant(content)
        }
        val expense = ExpenseEntity(
            amountCents = parsed.cents,
            currency = parsed.currency,
            merchant = merchant,
            categoryId = rule?.categoryId,
            sourcePackage = packageName,
            rawText = content,
            type = NotificationParser.detectDirection(content).name,
            payMethod = if (paypalLike ||
                merchant.equals("PayPal", ignoreCase = true)
            ) "PayPal" else null,
            seenSources = packageName
        )

        // Plazo ya confirmado a mano desde el aviso: el cargo real que
        // llega después se fusiona con él.
        if (expense.type != ExpenseType.INCOME) {
            InstallmentPlans.absorbIntoConfirmed(
                db, packageName, content, parsed.cents, parsed.currency
            )?.let {
                return CaptureResult.Merged(
                    it.copy(seenSources = appendSource(it, packageName))
                        .also { merged -> db.expenseDao().update(merged) }
                ) to null
            }
            absorbProvisional(db, packageName, content, expense)
                ?.let { return it to null }
        }

        // Dedup entre fuentes. Candidatos: mismo importe + moneda +
        // dirección en la ventana, de una fuente con rol compatible que
        // todavía no está representada en el movimiento.
        val since = System.currentTimeMillis() - DEDUP_WINDOW_MS
        val sameAmount = db.expenseDao().findRecentCandidates(
            parsed.cents, parsed.currency, since
        ).filter { it.sourcePackage != packageName }
        val plausible = sameAmount.filter {
            directionOf(it) == expense.type &&
                packageName !in seenSourcesOf(it) &&
                mergeEligible(roleOf(packageName), roleOf(it.sourcePackage)) &&
                !issuerConflict(packageName, content, it) &&
                // Un segundo banco no puede fusionar con un movimiento
                // que ya representa a OTRO banco (los bancos son
                // instituciones independientes — no solo sourcePackage).
                !(roleOf(packageName) == Role.BANK && seenSourcesOf(it)
                    .any { s -> roleOf(s) == Role.BANK && s != packageName })
        }
        val corroborated = plausible.filter {
            corroboratedFor(
                packageName, roleOf(packageName), content, expense.merchant, it
            )
        }
        val note = when {
            corroborated.size > 1 -> "candidatos múltiples: movimiento conservado"
            corroborated.isEmpty() && sameAmount.any {
                directionOf(it) == expense.type
            } -> "posible duplicado sin corroboración"
            else -> null
        }
        val dup = corroborated.singleOrNull() ?: run {
            // Sin identidad suficiente: movimiento independiente, nunca
            // descarte silencioso ni elección arbitraria del candidato.
            val id = db.expenseDao().insert(expense)
            var linked = InstallmentPlans.linkIfMatches(db, expense.copy(id = id))
            // Viaje activo: entra solo el gasto discrecional (fuera
            // ingresos, plazos, PayPal y recurrentes).
            TripLinker.autoTripId(db, linked)?.let { tripId ->
                linked = linked.copy(tripId = tripId)
                db.expenseDao().update(linked)
            }
            return CaptureResult.Inserted(linked) to note
        }

        val isPaypal = paypalLike || dup.payMethod == "PayPal" ||
            dup.sourcePackage in setOf(PAYPAL_PKG, GMAIL_PKG)
        // La mejor fuente aporta paquete y texto; los campos ya
        // cubiertos (comercio, categoría — incluso editados a mano)
        // no se pisan. La procedencia de fuentes se acumula.
        val better = sourceRank(packageName) > sourceRank(dup.sourcePackage)
        val merged = dup.copy(
            merchant = dup.merchant?.takeIf { it.isNotBlank() }
                ?: expense.merchant,
            categoryId = dup.categoryId ?: expense.categoryId,
            sourcePackage = if (better) packageName else dup.sourcePackage,
            payMethod = if (isPaypal) "PayPal" else dup.payMethod,
            rawText = if (better) content else dup.rawText,
            seenSources = appendSource(dup, packageName)
        )
        if (merged != dup) db.expenseDao().update(merged)
        return CaptureResult.Merged(InstallmentPlans.linkIfMatches(db, merged)) to null
    }

    /**
     * Gmail es provisional: el correo de PayPal llega días antes que el
     * cargo del banco, más allá de la ventana normal de dedup.
     * - Banco tras correo: el cargo sustituye al provisional SOLO si el
     *   propio cargo evidencia el canal PayPal, hay un único provisional
     *   compatible Y el provisional aporta un comercio que el cargo
     *   corrobora — canal + importe + ventana no son identidad (D10).
     *   Sin corroboración se conservan movimientos separados.
     * - Correo tras banco: descartado solo si hay UN cargo ajeno
     *   corroborado (canal PayPal + comercio del correo) que aún no
     *   consumió un correo — un correo sin evidencia de comercio o con
     *   otro comercio es un pago independiente, nunca un duplicado.
     */
    private suspend fun absorbProvisional(
        db: SpentIADatabase,
        packageName: String,
        content: String,
        expense: ExpenseEntity
    ): CaptureResult? {
        val now = System.currentTimeMillis()
        val since = now - PROVISIONAL_WINDOW_MS
        fun ExpenseEntity.sameCharge() = type != ExpenseType.INCOME &&
            kotlin.math.abs(amountCents - expense.amountCents) <= 1 &&
            currency == expense.currency
        if (packageName == GMAIL_PKG) {
            // "El banco ya lo registró" exige una fila BANCARIA real:
            // la app de PayPal tampoco es el banco — su confirmación
            // previa no consume el correo de un pago independiente.
            // Evidencia de comercio: si el correo nombra un comercio,
            // solo un cargo que también lo evidencia cuenta como registro
            // — "PayPal" es el canal, no la transacción.
            val mailIds = paypalEvidenceTokens(content)
            val registered = db.expenseDao().findRecentFromOtherSources(since, GMAIL_PKG)
                .filter {
                    it.sameCharge() && it.paypalEvidence() &&
                        roleOf(it.sourcePackage) == Role.BANK &&
                        GMAIL_PKG !in seenSourcesOf(it) &&
                        mailIds.isNotEmpty() && mailIds.any { id ->
                            id in paypalEvidenceTokens(it.rawText)
                        }
                }
            // Solo un único cargo PayPal corroborado prueba que el banco
            // ya registró ESTE pago; con varios plausibles no se elige.
            val consumed = registered.singleOrNull() ?: return null
            // El consumo se registra atómicamente en la fila: un segundo
            // correo independiente del mismo importe no puede volver a
            // apoyarse en este cargo ya reconciliado.
            db.expenseDao().update(
                consumed.copy(seenSources = appendSource(consumed, GMAIL_PKG))
            )
            return CaptureResult.Discarded("duplicado: el banco ya lo registró")
        }
        // La transacción entrante debe evidenciar el canal PayPal por sí
        // misma: mismo importe+moneda+fecha a 10 días NO es identidad.
        val paypalEvidence = packageName == PAYPAL_PKG ||
            content.contains("paypal", ignoreCase = true)
        if (!paypalEvidence) return null
        val provisionals = db.expenseDao().getBySourceSince(GMAIL_PKG, since)
            .filter { it.sameCharge() && packageName !in seenSourcesOf(it) }
        // Un único provisional plausible o ninguno: con varios candidatos
        // no se absorbe nunca el equivocado (movimiento separado).
        val provisional = provisionals.singleOrNull() ?: return null
        // El provisional DEBE aportar evidencia de comercio delimitada
        // en su propio payload y el cargo corroborarla igual: el merchant
        // almacenado no cuenta, y canal + importe + cercanía nunca
        // prueban la transacción.
        val provIds = paypalEvidenceTokens(provisional.rawText)
        if (provIds.isEmpty() ||
            provIds.none { it in paypalEvidenceTokens(content) }
        ) return null
        // La app de PayPal tampoco es el banco: el gasto sigue provisional
        // hasta que llegue el cargo real.
        val merged = provisional.copy(
            sourcePackage = if (packageName == PAYPAL_PKG) GMAIL_PKG else packageName,
            rawText = content,
            amountCents = expense.amountCents,
            categoryId = provisional.categoryId ?: expense.categoryId,
            payMethod = "PayPal",
            seenSources = appendSource(provisional, packageName)
        )
        db.expenseDao().update(merged)
        return CaptureResult.Merged(InstallmentPlans.linkIfMatches(db, merged))
    }

    private const val PROVISIONAL_WINDOW_MS = 10 * DAY_MS

    // ---------- Política source-aware ----------

    /** Rol de la fuente: institución financiera vs intermediario/canal. */
    private enum class Role { BANK, WALLET, PAYPAL, GMAIL }

    private fun roleOf(pkg: String): Role = when (pkg) {
        GMAIL_PKG -> Role.GMAIL
        PAYPAL_PKG -> Role.PAYPAL
        WALLET_PKG -> Role.WALLET
        else -> Role.BANK
    }

    /**
     * Parejas que pueden representar UNA transacción: banco<->
     * intermediario o intermediario<->canal. Dos bancos distintos son
     * cuentas distintas: TR + Revolut jamás fusionan.
     */
    private fun mergeEligible(newRole: Role, oldRole: Role): Boolean = when {
        newRole == oldRole -> false
        setOf(newRole, oldRole) in setOf(
            setOf(Role.BANK, Role.WALLET),
            setOf(Role.BANK, Role.PAYPAL),
            setOf(Role.BANK, Role.GMAIL),
            setOf(Role.PAYPAL, Role.GMAIL)
        ) -> true
        else -> false
    }

    /**
     * Corroboración contextual por pareja: el comercio extraído
     * compartido siempre vale; para canal PayPal se exige que el lado
     * BANCO evidencie PayPal en su propio texto (el provisional nunca
     * corrobora un cargo ajeno).
     */
    private fun corroboratedFor(
        packageName: String,
        newRole: Role,
        content: String,
        newMerchant: String?,
        existing: ExpenseEntity
    ): Boolean {
        val oldRole = roleOf(existing.sourcePackage)
        // Toda ruta que toca PayPal/Gmail exige evidencia de comercio de
        // campos delimitados del payload original: el merchant guardado
        // (extraído, editado o legacy), tokens en mayúsculas sueltos y
        // palabras de plantilla NUNCA son identidad de transacción.
        if (newRole == Role.PAYPAL || newRole == Role.GMAIL ||
            oldRole == Role.PAYPAL || oldRole == Role.GMAIL
        ) return paypalCorroborated(content, existing)
        // Wallet solo prueba identidad cuando la tarjeta subyacente
        // es identificable y coincide con el banco del cargo
        // ("con Trade Republic Visa Card"); sin emisor no hay fusión.
        return merchantCorroborated(content, newMerchant, existing) &&
            issuerMatch(packageName, content, existing)
    }

    /**
     * Corroboración estricta para rutas PayPal: ambas partes deben
     * aportar el mismo comercio extraído de un campo delimitado del
     * payload ("compra en X —", "pago de N a X", "de X con PayPal").
     * Sin evidencia compatible en los dos lados no hay reconciliación.
     */
    private fun paypalCorroborated(
        content: String,
        existing: ExpenseEntity
    ): Boolean {
        val newIds = paypalEvidenceTokens(content)
        if (newIds.isEmpty()) return false
        val oldIds = paypalEvidenceTokens(existing.rawText)
        return newIds.any { it in oldIds }
    }

    /**
     * Emisor identificable en ambas partes y coincidente: "con Trade
     * Republic Visa Card" (Wallet) vs cargo de Trade Republic. Sin
     * evidencia en alguna parte no hay match — el movimiento se conserva.
     */
    private fun issuerMatch(
        packageName: String,
        content: String,
        existing: ExpenseEntity
    ): Boolean {
        val newIssuer = issuerOf(content) ?: issuerOfPackage(packageName)
        val oldIssuer = issuerOf(existing.rawText) ?: issuerOfPackage(existing.sourcePackage)
        return newIssuer != null && newIssuer == oldIssuer
    }

    private fun ExpenseEntity.paypalEvidence() = payMethod == "PayPal" ||
        installmentPlanId != null ||
        rawText?.contains("paypal", ignoreCase = true) == true

    // ---------- Emisor de tarjeta ----------

    /**
     * Emisores conocidos -> nombre canónico. Solo se detecta evidencia
     * explícita en el texto ("con Trade Republic Visa Card").
     */
    private val issuerAliases = listOf(
        "trade republic" to "traderepublic",
        "revolut" to "revolut",
        "n26" to "n26",
        "openbank" to "openbank",
        "caixabank" to "caixa", "caixa" to "caixa",
        "bbva" to "bbva",
        "santander" to "santander",
        "ing" to "ing",
        "wise" to "wise",
        "vivid" to "vivid",
        "bnext" to "bnext",
        "paypal" to "paypal"
    ).map { (alias, canonical) ->
        Regex("""\b${Regex.escape(alias)}\b""", RegexOption.IGNORE_CASE) to canonical
    }

    private fun issuerOf(content: String?): String? =
        content?.let { c ->
            issuerAliases.firstOrNull { (re, _) -> re.containsMatchIn(c) }?.second
        }

    /** Emisor por paquete cuando la fuente ES la institución. */
    private fun issuerOfPackage(pkg: String): String? = when (pkg) {
        "de.traderepublic.app" -> "traderepublic"
        "com.revolut.revolut" -> "revolut"
        "de.number26.android" -> "n26"
        "es.openbank.mobile" -> "openbank"
        "es.lacaixa.mobile.android.newwapicon" -> "caixa"
        "com.bbva.bbvacontigo" -> "bbva"
        "es.bancosantander.apps" -> "santander"
        "www.ingdirect.nativeframe" -> "ing"
        "com.transferwise.android" -> "wise"
        "com.vivid.money" -> "vivid"
        "com.bnext.app" -> "bnext"
        else -> null
    }

    /**
     * Conflicto de emisor: ambas partes nombran emisores distintos.
     * Sin evidencia no hay conflicto — pero la corroboración sigue
     * siendo necesaria aparte.
     */
    private fun issuerConflict(
        packageName: String,
        content: String,
        existing: ExpenseEntity
    ): Boolean {
        val newIssuer = issuerOf(content) ?: issuerOfPackage(packageName)
        val oldIssuer = issuerOf(existing.rawText) ?: issuerOfPackage(existing.sourcePackage)
        return newIssuer != null && oldIssuer != null && newIssuer != oldIssuer
    }

    // ---------- Procedencia de fuentes ----------

    /** Fuentes ya representadas por el movimiento (csv; NULL = sourcePackage). */
    private fun seenSourcesOf(e: ExpenseEntity): Set<String> =
        (e.seenSources ?: e.sourcePackage).split(",").toSet()

    /**
     * Añade la fuente entrante preservando la procedencia efectiva: en
     * filas legacy (seenSources NULL) el sourcePackage original cuenta.
     */
    private fun appendSource(e: ExpenseEntity, pkg: String): String =
        seenSourcesOf(e).plus(pkg)
            .filter { it.isNotBlank() }
            .sorted()
            .joinToString(",")

    // ---------- Corroboración de comercio ----------

    /**
     * Tokens que nunca aportan identidad (D5 + auditoría ronda final):
     * vocabulario genérico de pago Y vocabulario de plantilla de las
     * notificaciones ("paga", "plazos", "procesando", "completado"...).
     * Dos correos PayPal de cuotas distintas comparten casi toda su
     * redacción — esas palabras no son el comercio.
     */
    private val genericTokens = setOf(
        // Marcas de tarjeta / canal / intermediario
        "visa", "card", "tarjeta", "mastercard", "paypal", "google",
        "apple", "bizum", "tienda",
        // Monedas
        "eur", "euro", "euros", "usd", "gbp", "dollar", "dollars",
        "libra", "libras",
        // Verbos y plantilla de transacción (ES)
        "compra", "pago", "paga", "plazo", "plazos", "plan",
        "procesando", "procesado", "procesar", "completado",
        "realizado", "enviado", "enviaste", "recibido", "cargo",
        "cargos", "cargado", "cargara", "adeudo", "proximo", "proxima",
        "correspondiente", "siguiente", "camino", "cuenta", "saldo",
        "vencimiento", "disponible", "comprar", "pagar", "has", "tu",
        "tus", "con", "por", "para", "los", "las", "del", "una",
        "total", "descuento", "gratis", "oferta", "movimiento",
        // Verbos y plantilla de transacción (EN)
        "payment", "purchase", "completed", "processing", "processed",
        "pending", "installment", "installments", "sent", "received",
        "transaction", "you", "your", "the", "and", "for", "with"
    )

    private fun normalize(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "")

    /**
     * Tokens significativos: letra, 3+ caracteres, fuera de la lista
     * genérica. Los números ("240" de "2,40 €") no corroboran.
     */
    private fun significantTokens(s: String?): Set<String> =
        s?.let { normalize(it) }
            ?.split(Regex("[^\\p{L}0-9]+"))
            ?.filter { t -> t.length >= 3 && t.any(Char::isLetter) && t !in genericTokens }
            ?.toSet()
            ?: emptySet()

    /**
     * Tokens tipo-comercio del texto tal cual: palabras en MAYÚSCULAS
     * ("MERCADONA", "LIMA&LIMON" -> lima+limon). Las minúsculas y las
     * capitales de inicio de frase ("Has", "You") no cuentan.
     */
    private fun merchantishTokens(s: String?): Set<String> =
        s?.split(Regex("[^\\p{L}0-9]+"))
            ?.filter { t -> t.length >= 3 && t.all { !it.isLetter() || it.isUpperCase() } }
            ?.map { normalize(it) }
            ?.filter { t -> t.any(Char::isLetter) && t !in genericTokens }
            ?.toSet()
            ?: emptySet()

    /**
     * Comercio del correo de PayPal: formato reconocido
     * "un pago de <importe> <moneda> a|en <comercio>" — el comercio va
     * delimitado por la cláusula de importe al final. "está en proceso"
     * o "en camino" no encajan: no aportan evidencia (formato no
     * soportado -> movimiento separado, nunca se adivina).
     */
    private val paypalMailMerchantRegex = Regex(
        """(?:pago|compra)\s+de\s+[\d.,]+""" +
            """(?:\s*(?:€|eur(?:os)?|usd|\$|gbp|£)){0,2}""" +
            """\s+(?:a|en|at|to)\s+([\p{L}][\p{L}.&\-' ]{1,40})\.?\s*$""",
        RegexOption.IGNORE_CASE
    )

    /** Comercio según los formatos PayPal reconocidos, si lo hay. */
    private fun paypalMerchantOf(content: String): String? =
        paypalMerchantRegex.find(content)?.groupValues?.get(1)?.trim()?.take(40)
            ?: paypalMailMerchantRegex.find(content)?.groupValues?.get(1)
                ?.trim()?.take(40)

    /**
     * Comercio delimitado en un cargo PayPal del banco:
     * "Cargo de N EUR de MERCADONA con PayPal" — el cierre "con PayPal"
     * hace el campo inequívoco. "de PayPal en proceso" no aporta nada.
     */
    private val paypalChargeMerchantRegex = Regex(
        """\b(?:de|en|in)\s+([\p{L}][\p{L}.&\-' ]{1,40}?)\s+con\s+paypal\b""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Evidencia de transacción para rutas PayPal: SOLO campos
     * delimitados reconocidos del payload original —
     * "compra en X —" (app), "pago de <importe> a X" (correo) y
     * "de X con PayPal" (cargo). El merchant almacenado, mayúsculas
     * sueltas y palabras de plantilla/estado no son evidencia.
     */
    private fun paypalEvidenceTokens(text: String?): Set<String> =
        text?.let {
            listOfNotNull(
                paypalMerchantRegex.find(it)?.groupValues?.get(1),
                paypalMailMerchantRegex.find(it)?.groupValues?.get(1),
                paypalChargeMerchantRegex.find(it)?.groupValues?.get(1)
            ).flatMap { g -> significantTokens(g) }.toSet()
        } ?: emptySet()

    /**
     * Evidencia de comercio de formatos reconocidos para el matcher
     * general (banco/intermediario): "compra en X —" y
     * "pago de <importe> a X". Palabras tras conectores genéricos
     * ("en proceso", "en curso", "en camino") no son comercio — la
     * normalización es insensible a mayúsculas ("temu" = "TEMU").
     */
    private fun formatMerchantTokens(text: String?): Set<String> =
        text?.let {
            listOfNotNull(
                paypalMerchantRegex.find(it)?.groupValues?.get(1),
                paypalMailMerchantRegex.find(it)?.groupValues?.get(1)
            ).flatMap { g -> significantTokens(g) }.toSet()
        } ?: emptySet()

    /**
     * Identidad comparable de un lado (matcher general banco/Wallet):
     * comercio extraído, tokens en mayúsculas y comercio de formatos
     * reconocidos — nunca vocabulario de plantilla de notificación ni
     * palabras de estado. Las rutas PayPal usan [paypalEvidenceTokens].
     */
    private fun identityTokens(merchant: String?, text: String?): Set<String> =
        significantTokens(merchant) + merchantishTokens(text) +
            formatMerchantTokens(text)

    /**
     * Corroboración: un identificador de comercio de un lado aparece en
     * el material del otro. Palabras del cuerpo ("has", "paid", "eur")
     * nunca corroboran — el comercio es la única evidencia comparable.
     */
    private fun merchantCorroborated(
        content: String,
        newMerchant: String?,
        existing: ExpenseEntity
    ): Boolean {
        val newIds = identityTokens(newMerchant, content)
        val oldIds = identityTokens(existing.merchant, existing.rawText)
        val newPool = significantTokens(content) + newIds
        val oldPool = significantTokens(
            listOfNotNull(existing.merchant, existing.rawText).joinToString(" ")
        ) + oldIds
        return newIds.any { it in oldPool } || oldIds.any { it in newPool }
    }

    /** type puede ser NULL en filas antiguas: equivale a EXPENSE. */
    private fun directionOf(e: ExpenseEntity): String =
        e.type ?: ExpenseType.EXPENSE

    /**
     * Ranking de fuente: el banco real trae mejor comercio que Google
     * Wallet ("MULTIDULCE" vs "Republic Visa Card") y PayPal nombra el
     * comercio real ("Tu compra en AliExpress" vs "en PayPal").
     * A mayor rango, mejor fuente para fusionar.
     */
    private fun sourceRank(pkg: String): Int = when (pkg) {
        GMAIL_PKG -> 0
        WALLET_PKG -> 1
        PAYPAL_PKG -> 3
        else -> 2
    }

    /** SHA-256 del contenido -> Long (identidad de evento, no de gasto). */
    private fun contentHash(content: String): Long {
        val digest = MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
        var h = 0L
        for (i in 0 until 8) h = (h shl 8) or (digest[i].toLong() and 0xFF)
        return h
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
