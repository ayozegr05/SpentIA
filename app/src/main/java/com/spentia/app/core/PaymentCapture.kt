package com.spentia.app.core

import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CaptureOutcome
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.local.entity.MerchantAliasEntity
import com.spentia.app.data.local.entity.ReconLinkEntity
import com.spentia.app.data.parser.NotificationParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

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
 *   intermediarios (Wallet, PayPal) y canales (Gmail). La única fusión
 *   automática es banco<->Wallet con emisor de tarjeta corroborado;
 *   nunca banco<->banco. Importe + moneda + dirección + ventana solo
 *   generan CANDIDATOS; la fusión exige corroboración contextual.
 *   Con varios candidatos corroborados equivalentes el emparejamiento
 *   es determinista (el más antiguo no vinculado) — nunca una elección
 *   arbitraria ni un descarte silencioso (DEDUP-03).
 *
 *   La ventana de búsqueda es de 24 h entre timestamps de entrega
 *   (postTime), no de procesamiento: absorbe los retrasos habituales
 *   de Google Wallet (observados 14–42 min) y cruza medianoche. La
 *   consulta acota por el índice de timestamp; 24 h de movimientos son
 *   un conjunto pequeño — el coste es el mismo filtrado posterior por
 *   importe/moneda, despreciable frente a la transacción Room.
 *
 *   LIMITACIÓN INTENCIONADA: la reconciliación cruzada PayPal/Gmail
 *   (app de PayPal, correo de confirmación, provisional y cargo del
 *   banco) está desactivada hasta DEDUP-01c — sin evidencia fiable en
 *   todos los formatos reales, el owner prefiere posibles duplicados
 *   antes que perder gastos legítimos. La captura, la clasificación
 *   upcoming/performed/plan-total y la protección de replay siguen
 *   activas para todas las fuentes.
 *
 * Atomicidad: la decisión de dedup y la mutación financiera ocurren
 * dentro de una transacción Room, serializada por [captureMutex]. No
 * hay esperas externas dentro de la sección crítica.
 */
object PaymentCapture {

    internal const val DEDUP_WINDOW_MS = 24 * 60 * 60 * 1000L
    internal const val PAYPAL_PKG = "com.paypal.android.p2pmobile"
    const val GMAIL_PKG = "com.google.android.gm"
    internal const val WALLET_PKG = "com.google.android.apps.walletnfcrel"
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
    // Serialises the capture pipeline; RECON-01c undo ops take the
    // same lock so a link reversal can never race a live absorption.
    internal val captureMutex = Mutex()

    sealed class CaptureResult {
        data class Inserted(val expense: ExpenseEntity) : CaptureResult()
        data class Merged(val expense: ExpenseEntity) : CaptureResult()
        data class Discarded(val reason: String) : CaptureResult()

        /** Retención liquidada: el importe definitivo actualizó la fila. */
        data class Adjusted(val expense: ExpenseEntity) : CaptureResult()

        /** Retención liberada: la fila se conserva excluida de sumas. */
        data class Released(val expense: ExpenseEntity) : CaptureResult()

        /** El evento (paquete + clave + postTime + contenido) ya fue procesado. */
        data object Replayed : CaptureResult()
    }

    /**
     * GMAIL-01c coexistence probes (§4.5/§4.5.1) — wired by the app
     * (PaymentNotificationListener) against the real connection prefs;
     * unit tests set them per case. Defaults are the never-connected
     * behaviour: notification capture exactly as before.
     */
    internal var gmailApiConnectedProbe: () -> Boolean = { false }
    internal var gmailAutoCaptureConsentedProbe: () -> Boolean = { false }
    internal var gmailApiEraProbe: () -> Boolean = { false }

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
            // Una forma de devolución COMPLETADA también es evidencia
            // transaccional y supera la puerta (FX-01): "Te hemos
            // devuelto 30,00 €" no lleva vocabulario genérico.
            if (packageName != WALLET_PKG &&
                !NotificationParser.hasTransactionHint(content) &&
                !NotificationParser.hasCompletedRefundEvidence(content)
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

                // GMAIL-01c coexistence (§4.5/§4.5.1) — AFTER the event
                // replay check (a re-delivered notification stays a
                // replay in every mode) and BEFORE any classification:
                //  - API ACTIVE: the API channel owns the mail — the
                //    notification registers as an event but produces
                //    no movement, no proposal, no review item, in any
                //    arrival order.
                //  - TRANSITION (API disconnected, mail_identities
                //    exist, no explicit consent): EVERY Gmail
                //    notification falls in mandatory review — with or
                //    without overlap candidates, and never lifted by
                //    time. Nothing is inserted; the event is the
                //    durable record. Bank/PayPal capture is untouched.
                if (packageName == GMAIL_PKG) {
                    val policyReason = when {
                        gmailApiConnectedProbe() -> "gmail_api_active"
                        !gmailAutoCaptureConsentedProbe() &&
                            (db.mailDao().identityCount() > 0 ||
                                gmailApiEraProbe()) ->
                            "transition_review"
                        else -> null
                    }
                    if (policyReason != null) {
                        val overlaps = if (policyReason == "transition_review") {
                            parsed?.let {
                                MailReconciliation.countOverlapCandidates(
                                    db, it.cents, it.currency, eventTime
                                )
                            } ?: 0
                        } else 0
                        val overlapNote = if (overlaps > 0) {
                            " ($overlaps overlap candidates)"
                        } else ""
                        db.captureEventDao().insert(
                            CaptureEventEntity(
                                sourcePackage = packageName,
                                sbnKey = sbnKey,
                                postTime = eventTime,
                                contentHash = hash,
                                outcome = CaptureOutcome.DISCARDED,
                                reason = policyReason,
                                expenseId = null
                            )
                        )
                        // §4.5.1 audit: the prunable event log cannot
                        // be the ONLY record of a payment pending
                        // review — the durable inbox carries the
                        // minimal evidence for a later explicit
                        // confirmation (same payment vs distinct).
                        // Idempotent by (sbnKey, postTime,
                        // contentHash): an exact redelivery never
                        // duplicates the item; a NEW postTime is a
                        // potentially distinct payment and is
                        // preserved separately.
                        if (policyReason == "transition_review") {
                            db.mailDao().insertReviewItem(
                                com.spentia.app.data.local.entity
                                    .NotifReviewItemEntity(
                                    sbnKey = sbnKey,
                                    postTime = eventTime,
                                    contentHash = hash,
                                    amountCents = parsed?.cents,
                                    currency = parsed?.currency,
                                    merchant = paypalMerchantOf(content),
                                    rawText = content,
                                    overlapCount = overlaps,
                                    messageClass = com.spentia.app.data.parser
                                        .NotificationParser
                                        .classifyPaypalMessage(content).name,
                                    status = com.spentia.app.data.local.entity
                                        .NotifReviewItemEntity.PENDING,
                                    createdAt = System.currentTimeMillis()
                                )
                            )
                        }
                        return@withTransaction CaptureResult.Discarded(
                            policyReason + overlapNote
                        )
                    }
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
                    db, packageName, title, text, content,
                    parsed!!, paypalLike, eventTime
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
                            is CaptureResult.Adjusted -> CaptureOutcome.ADJUSTED
                            is CaptureResult.Released -> CaptureOutcome.RELEASED
                            is CaptureResult.Discarded -> CaptureOutcome.DISCARDED
                            CaptureResult.Replayed -> CaptureOutcome.DISCARDED
                        },
                        reason = note ?: (result as? CaptureResult.Discarded)?.reason,
                        expenseId = when (result) {
                            is CaptureResult.Inserted -> result.expense.id
                            is CaptureResult.Merged -> result.expense.id
                            is CaptureResult.Adjusted -> result.expense.id
                            is CaptureResult.Released -> result.expense.id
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
        title: String?,
        text: String?,
        content: String,
        parsed: NotificationParser.ParsedAmount,
        paypalLike: Boolean,
        eventTime: Long
    ): Pair<CaptureResult, String?> {
        // Ciclo de vida bancario (DEDUP-01b): solo fuentes bancarias y
        // formatos reconocidos. RELEASE nunca crea ni muta por si solo;
        // ADJUSTMENT solo actualiza una retención única compatible. La
        // cronología es la de publicación real (postTime), no la de
        // procesamiento: un mensaje publicado ANTES de la retención no
        // puede asociarse a ella (auditoría ronda 3).
        var adjustNote: String? = null
        if (roleOf(packageName) == Role.BANK) {
            when (NotificationParser.classifyBankMessage(content)) {
                NotificationParser.BankMessageClass.RELEASE ->
                    return applyRelease(db, packageName, parsed, eventTime)
                NotificationParser.BankMessageClass.ADJUSTMENT -> {
                    val (adjusted, reason) = tryApplyAdjustment(
                        db, packageName, parsed, eventTime
                    )
                    if (adjusted != null) {
                        return CaptureResult.Adjusted(adjusted) to null
                    }
                    adjustNote = reason
                }
                NotificationParser.BankMessageClass.PURCHASE -> Unit
            }
        }

        // Clasificación del movimiento (FX-01): una solicitud o anuncio
        // futuro de devolución jamás crea movimiento.
        val movement = when (val mc = NotificationParser.detectMovementClass(content)) {
            NotificationParser.MovementClass.PendingRefund ->
                return CaptureResult.Discarded(
                    "devolución solicitada o anunciada, aún no acreditada"
                ) to null
            is NotificationParser.MovementClass.Classified -> mc
        }

        val rule = db.merchantRuleDao().getEnabled()
            .firstOrNull { content.contains(it.keyword, ignoreCase = true) }
        // Bizum contextual: la categoría sugerida se resuelve por nombre
        // contra las categorías reales del usuario (una renombrada o
        // borrada simplemente no sugiere).
        val suggestedCategoryId = movement.suggestedCategory?.let { name ->
            db.categoryDao().getAll().firstOrNull {
                it.name.equals(name, ignoreCase = true)
            }?.id
        }

        // PayPal: solo formatos reconocidos aportan comercio — el
        // fallback de conectores genéricos ("en proceso" -> "proceso")
        // no puede inventar un comercio para esta fuente.
        val merchant = rule?.merchantName ?: when (packageName) {
            GMAIL_PKG, PAYPAL_PKG -> paypalMerchantOf(content) ?: "PayPal"
            WALLET_PKG -> walletMerchantOf(title, text, content)
            else -> extractMerchant(content)
        }
        val expense = ExpenseEntity(
            amountCents = parsed.cents,
            currency = parsed.currency,
            merchant = merchant,
            categoryId = rule?.categoryId ?: suggestedCategoryId,
            sourcePackage = packageName,
            rawText = content,
            timestamp = eventTime,
            note = adjustNote,
            type = movement.type,
            payMethod = if (paypalLike ||
                merchant.equals("PayPal", ignoreCase = true)
            ) "PayPal" else null,
            seenSources = packageName,
            // FX-01: fecha de referencia congelada una vez, de la zona
            // del dispositivo en el momento de la captura.
            fxDate = com.spentia.app.data.money.FxDates.fxDateOf(eventTime),
            // RECON-01a: emisor acreditado por la notificación real —
            // solo el token canónico extraído del formato de tarjeta
            // Wallet ("con Trade Republic Visa Card"); una mera
            // mención al emisor (incluso un comercio llamado "Trade
            // Republic") NO acredita nada → null.
            issuerEvidence = cardIssuerEvidence(packageName, content)
        )

        // Plazo ya confirmado a mano desde el aviso: el cargo real del
        // banco que llega después se fusiona con él. Las fuentes
        // PayPal/Gmail NO absorben: su reconciliación automática está
        // desactivada hasta DEDUP-01c — cada notificación genera su
        // propio movimiento (posible duplicado > gasto perdido).
        // Una notificación que ES una retención probable (patrón
        // registrado: TR + Plenergy + 150 EUR) nunca entra en las rutas
        // de cuotas — ni absorbe una cuota confirmada ni se fusiona con
        // movimientos vinculados a un plan (DEDUP-01b, auditoría §4).
        val probableHold = HoldPatterns.matchesDeep(expense) != null
        if (expense.type == ExpenseType.EXPENSE && !paypalLike && !probableHold) {
            InstallmentPlans.absorbIntoConfirmed(
                db, packageName, content, parsed.cents, parsed.currency
            )?.let {
                return CaptureResult.Merged(
                    it.copy(seenSources = appendSource(it, packageName))
                        .also { merged -> db.expenseDao().update(merged) }
                ) to null
            }
        }

        // Dedup entre fuentes. Candidatos: mismo importe + moneda +
        // dirección en la ventana, de una fuente con rol compatible que
        // todavía no está representada en el movimiento. La ventana se
        // mide entre timestamps de entrega (postTime del evento frente
        // a postTime del candidato), no contra el reloj de procesamiento
        // — una entrega tardía no desplaza la ventana (DEDUP-03).
        // Ambos límites son absolutos: |ΔpostTime| <= 24 h también cuando
        // se procesa antes un evento con postTime posterior (reordenación).
        val since = eventTime - DEDUP_WINDOW_MS
        val sameAmount = db.expenseDao().findRecentCandidates(
            parsed.cents, parsed.currency, since, eventTime + DEDUP_WINDOW_MS
            // RECON-01b: imported CSV rows are never dedup material —
            // they reconcile only through the recon channel below,
            // which applies the STRONG/veto policy and keeps the
            // link bookkeeping a dedup merge could not record.
        ).filter {
            it.sourcePackage != packageName &&
                it.sourcePackage != TrCsvImport.SOURCE_PACKAGE
        }
        val plausible = sameAmount.filter {
            directionOf(it) == expense.type &&
                packageName !in seenSourcesOf(it) &&
                // Una retención ya liberada (RELEASED) nunca absorbe
                // emparejamientos: es una fila muerta. Sin ese filtro un
                // Wallet tardío se consumiría en la retención cancelada y
                // la compra nueva quedaría sin pareja — u oculta del
                // gasto definitivo (auditoría #4). PENDING sigue siendo
                // elegible: el aviso de Wallet del propio cargo retenido
                // sí corresponde a ese movimiento vivo.
                it.chargeState != ChargeState.RELEASED &&
                mergeEligible(roleOf(packageName), roleOf(it.sourcePackage)) &&
                !issuerConflict(packageName, content, it) &&
                // Un segundo banco no puede fusionar con un movimiento
                // que ya representa a OTRO banco (los bancos son
                // instituciones independientes — no solo sourcePackage).
                !(roleOf(packageName) == Role.BANK && seenSourcesOf(it)
                    .any { s -> roleOf(s) == Role.BANK && s != packageName }) &&
                // La retención probable no se fusiona con movimientos
                // vinculados a un plan de plazos — el cargo es una
                // preautorización independiente, no la cuota.
                !(probableHold && it.installmentPlanId != null)
        }
        // DEDUP-04b: alias comerciales confirmados por el usuario —
        // pueden corroborar una pareja que el léxico no alcanza.
        val merchantAliases = db.dedupDao().allAliases()
        val corroborated = plausible.filter {
            corroboratedFor(
                packageName, content, expense.merchant, it, merchantAliases
            )
        }
        // Elegibilidad por comercio (auditorías #1/#2): la corroboración
        // parcial admite candidatos con tokens comunes, pero dos nombres
        // con información EXPLÍCITAMENTE distinta no se fusionan —
        // "SUPERMERCADO NORTE" y "SUPERMERCADO SUR" se contradicen (cada
        // uno tiene tokens que el otro no tiene). Una abreviatura sigue
        // siendo compatible: "MERCADONA" vs "MERCADONA NORTE" (subconjunto).
        // La comparación usa la identidad de comercio de cada lado
        // (comercio extraído + tokens en mayúsculas/formatos del texto),
        // así un comercio editado a mano por el usuario no contradice la
        // evidencia de su propia notificación.
        val newIds = identityTokens(expense.merchant, content)
        // DEDUP-04b: un alias confirmado hace la pareja identitariamente
        // compatible — la corroboración de comercio queda acreditada
        // por la correspondencia explícita del usuario, no por léxico.
        fun aliasBacked(cand: ExpenseEntity) = aliasCorroborated(
            merchantAliases, packageName, expense.merchant, cand
        )
        val eligible = corroborated.filter { cand ->
            val old = identityTokens(cand.merchant, cand.rawText)
            (newIds - old).isEmpty() || (old - newIds).isEmpty() ||
                aliasBacked(cand)
        }
        // Sin coincidencia exacta, la abreviatura solo fusiona si los
        // elegibles son equivalentes ENTRE SÍ: "MERCADONA" es compatible
        // con NORTE y con SUR, pero si ambos son candidatos se contradicen
        // mutuamente — emparejar sería arbitrario, así que el movimiento
        // se conserva y la ambigüedad queda registrada (auditoría #3).
        // Con coincidencia exacta basta la preferencia de identidad.
        // Los candidatos por alias no entran en la contradicción
        // léxica: su identidad ya está autorizada por el usuario.
        val exactPool = if (newIds.isEmpty()) emptyList() else
            eligible.filter {
                identityTokens(it.merchant, it.rawText) == newIds
            }
        val aliasBackedSet = eligible.filter { aliasBacked(it) }.toSet()
        val candidateIds = (eligible - aliasBackedSet)
            .map { identityTokens(it.merchant, it.rawText) }
        val mutuallyContradictory = candidateIds.any { a ->
            candidateIds.any { b -> (a - b).isNotEmpty() && (b - a).isNotEmpty() }
        }
        val pool = when {
            exactPool.isNotEmpty() -> exactPool
            mutuallyContradictory -> eligible.filter { it in aliasBackedSet }
            else -> eligible
        }
        val note = when {
            pool.isNotEmpty() && eligible.size > 1 ->
                "emparejamiento determinista entre ${eligible.size} candidatos"
            pool.isEmpty() && eligible.isNotEmpty() ->
                "emparejamiento ambiguo: comercios contradictorios"
            eligible.isEmpty() && corroborated.isNotEmpty() ->
                "comercio contradictorio: movimiento conservado"
            pool.isEmpty() && sameAmount.any {
                it.chargeState == ChargeState.RELEASED &&
                    directionOf(it) == expense.type
            } -> "posible coincidencia con retención cancelada"
            pool.isEmpty() && sameAmount.any {
                directionOf(it) == expense.type
            } -> "posible duplicado sin corroboración"
            else -> null
        }
        // Emparejamiento uno a uno determinista (DEDUP-03): con varios
        // candidatos elegibles equivalentes — compras gemelas
        // indistinguibles — se elige siempre el más antiguo no vinculado
        // (id como desempate estable). seenSources garantiza que cada
        // evento queda emparejado una sola vez: TR+TR+W+W idénticos
        // producen exactamente 2 gastos.
        val dup = pool.minWithOrNull(
            compareBy({ it.timestamp }, { it.id })
        ) ?: run {
            // RECON-01b: CSV → notification. A notification with no
            // dedup partner can still belong to a Trade Republic CSV
            // row already imported — the posted statement is
            // canonical. With STRONG evidence the event is absorbed
            // into that row (first event creates the single
            // 'capture' link, later ones corroborate it) instead of
            // creating a second movement. PENDING holds, ambiguous
            // candidate sets and unaccredited provenance keep the
            // movements separate — registered in the event note,
            // never silently.
            val (recon, reconNote) =
                if (!probableHold &&
                    expense.type == ExpenseType.EXPENSE &&
                    roleOf(packageName).let {
                        it == Role.BANK || it == Role.WALLET
                    }
                ) {
                    reconcileCsvStatement(
                        db, packageName, content, expense, eventTime
                    )
                } else null to null
            recon?.let { return it to (reconNote ?: note) }
            val finalNote = reconNote ?: note
            // Sin identidad suficiente: movimiento independiente, nunca
            // descarte silencioso ni elección arbitraria del candidato.
            // Patrón de retención reconocido (p.ej. Plenergy 150 € TR):
            // probable preautorización — visible pero excluida del
            // gasto definitivo hasta su liquidación (DEDUP-01b).
            val marked = expense.copy(
                chargeState =
                    if (expense.type == ExpenseType.EXPENSE &&
                        expense.installmentPlanId == null &&
                        HoldPatterns.matchesDeep(expense) != null
                    ) ChargeState.PENDING else null
            )
            val id = db.expenseDao().insert(marked)
            var linked = InstallmentPlans.linkIfMatches(db, marked.copy(id = id))
            // Viaje activo: entra solo el gasto discrecional (fuera
            // ingresos, plazos, PayPal y recurrentes).
            TripLinker.autoTripId(db, linked)?.let { tripId ->
                linked = linked.copy(tripId = tripId)
                db.expenseDao().update(linked)
            }
            // GMAIL-01c §4.2.1: a new movement matching an open plan
            // proposal's first installment only PROPOSES the anchor
            // (candidateExpenseId) — never links, never marks PAID.
            MailReconciliation.detectAnchorCandidates(db, linked)
            return CaptureResult.Inserted(linked) to finalNote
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
            seenSources = appendSource(dup, packageName),
            // RECON-01a: la evidencia de emisor observada por la nueva
            // notificación completa la fila — nunca se pisa una ya
            // registrada ni se fabrica si el evento no la acredita.
            issuerEvidence = dup.issuerEvidence
                ?: cardIssuerEvidence(packageName, content)
        )
        // La evidencia del banco que llega después (p.ej. el cargo TR de
        // Plenergy fusionado con la compra de Wallet) puede convertir el
        // movimiento en retención identificada. Una fila ya liberada o
        // editada a mano no se remarca.
        val marked = if (merged.chargeState == null && !merged.userEdited &&
            merged.installmentPlanId == null &&
            merged.type == ExpenseType.EXPENSE &&
            HoldPatterns.matchesDeep(merged) != null
        ) merged.copy(chargeState = ChargeState.PENDING) else merged
        if (marked != dup) db.expenseDao().update(marked)
        return CaptureResult.Merged(InstallmentPlans.linkIfMatches(db, marked)) to note
    }

    // ---------- RECON-01b: CSV → notification reconciliation ----------

    /**
     * Reverse-direction recon (approved design): when the Trade
     * Republic CSV was imported first, its rows are canonical
     * expenses — they already own `externalId=txid` and
     * `sourcePackage=traderepublic-csv`. A notification matching one
     * under the same STRONG policy as the import side is absorbed:
     * the FIRST corresponding event creates the single
     * `linkKind='capture'` link and later matching events from
     * sources NOT yet represented corroborate it (seenSources +
     * sourcesAdded + captureEvents). A second event from a source
     * the row already contains is a different purchase (or an
     * indistinguishable repost — kept by conservative policy):
     * multiplicity is preserved, never a second link.
     *
     * Provenance is resolved INSTITUTION-FIRST, identical to the
     * import side: the notification's issuer — bank package or
     * validated Wallet card clause — must equal the statement's
     * reference issuer `traderepublic`. A different accredited
     * issuer vetoes; an absent one leaves the event DUBIOUS. In
     * every non-link case the notification follows its normal path
     * and keeps its own movement.
     *
     * Runs entirely inside the caller's Room transaction under
     * [captureMutex]: candidate read, bilateral check, link write
     * and enrichment are atomic — a competing import or capture
     * serialises on the same locks.
     *
     * Returns (result, note): a non-null result means the event was
     * absorbed; the note records what happened (link/corroboration)
     * or why it stayed separate (ambiguity) — both registry points
     * are the capture event itself.
     */
    private suspend fun reconcileCsvStatement(
        db: SpentIADatabase,
        packageName: String,
        content: String,
        expense: ExpenseEntity,
        eventTime: Long
    ): Pair<CaptureResult?, String?> {
        // Institution-first: a recognised bank package decides; only
        // Wallet may accredit its card through the validated clause.
        // An unrecognised package is a bank-like unknown → veto, and
        // a different accredited issuer (BBVA card…) vetoes too.
        val issuer = issuerOfPackage(packageName)
            ?: cardIssuerEvidence(packageName, content)
        if (issuer != TrCsvImport.ISSUER_TR) return null to null

        // Same STRONG side as the import: identical amount+currency,
        // SAME calendar day, complete merchant identity, EXPENSE
        // rows without charge state, durable vetoes honoured.
        val zone = ZoneId.systemDefault()
        val day = expense.fxDate?.let {
            runCatching { LocalDate.parse(it) }.getOrNull()
        } ?: Instant.ofEpochMilli(eventTime).atZone(zone).toLocalDate()
        val from = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val to = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        val vetoes = db.reconDao().vetoedPairs()
            .map { it.transactionId to it.expenseId }.toSet()
        val newTokens = TrCsvImport.tokens(expense.merchant) +
            TrCsvImport.tokens(content)
        val candidates = db.expenseDao().getBetween(from, to).filter { e ->
            e.sourcePackage == TrCsvImport.SOURCE_PACKAGE &&
                e.externalId != null &&
                // Multiplicity (same rule as dedup): a source already
                // represented in the canonical row has delivered its
                // event — a second one from the SAME package is a
                // different purchase (or an indistinguishable repost,
                // which the conservative policy keeps) and must never
                // re-consume the row. Only a NEW source may absorb.
                packageName !in seenSourcesOf(e) &&
                e.amountCents == expense.amountCents &&
                e.currency == expense.currency &&
                (e.type == null || e.type == ExpenseType.EXPENSE) &&
                e.chargeState == null &&
                TrCsvImport.expenseDay(e) == day &&
                (e.externalId to e.id) !in vetoes &&
                run {
                    // Complete merchant identity on BOTH sides — the
                    // same rule as the import's strongPair.
                    val old = TrCsvImport.tokens(e.merchant) +
                        TrCsvImport.tokens(e.rawText)
                    newTokens.isNotEmpty() && old.isNotEmpty() &&
                        ((newTokens - old).isEmpty() ||
                            (old - newTokens).isEmpty())
                }
        }
        val canon = candidates.singleOrNull()
            ?: return null to if (candidates.size > 1) {
                // Ambiguous (twins / unbalanced set): keep the
                // movements — the event note registers the review
                // situation, no arbitrary choice is ever made.
                "recon: ${candidates.size} filas CSV compatibles — " +
                    "movimiento conservado"
            } else null
        return absorbIntoCsv(
            db, canon, packageName, content, expense, eventTime, issuer
        ) to "recon: notificación absorbida por la fila CSV " +
            "${canon.externalId}"
    }

    /**
     * Absorb one accredited event into the canonical CSV expense:
     * provenance (`seenSources`), accredited issuer evidence (only
     * filling NULL — nothing the user or a previous event wrote is
     * overwritten) and the single link's bookkeeping. No rawText is
     * fabricated and no user edit is touched — the notification's
     * real data is preserved inside the link's `captureEvents` for a
     * future undo (01c), because `capture_events` never stores text.
     */
    private suspend fun absorbIntoCsv(
        db: SpentIADatabase,
        canon: ExpenseEntity,
        packageName: String,
        content: String,
        expense: ExpenseEntity,
        eventTime: Long,
        issuer: String
    ): CaptureResult {
        val gson = Gson()
        val event = ReconCaptureEvent(
            pkg = packageName, postTime = eventTime,
            amountCents = expense.amountCents, currency = expense.currency,
            merchant = expense.merchant, rawText = content,
            fxDate = expense.fxDate
        )
        val added = mutableMapOf<String, FieldAdded>()
        val issuerEvidence = canon.issuerEvidence
            ?: cardIssuerEvidence(packageName, content)
        if (canon.issuerEvidence == null && issuerEvidence != null) {
            added["issuerEvidence"] = FieldAdded(null, issuerEvidence)
        }
        val updated = canon.copy(
            seenSources = (seenSourcesOf(canon) + packageName)
                .sorted().joinToString(","),
            issuerEvidence = issuerEvidence
        )
        if (updated != canon) db.expenseDao().update(updated)

        val txId = canon.externalId
        if (txId != null) {
            val link = db.reconDao().linkForExpense(canon.id)
            if (link == null) {
                // First corresponding event → THE link (1 CSV ↔ 1
                // expense, UNIQUE both ways).
                db.reconDao().insertLink(
                    ReconLinkEntity(
                        transactionId = txId,
                        expenseId = canon.id,
                        linkKind = TrCsvImport.LINK_KIND_CAPTURE,
                        matchTier = TrCsvImport.MATCH_TIER_STRONG,
                        fieldsAdded = added.takeIf { it.isNotEmpty() }
                            ?.let { gson.toJson(it) },
                        sourcesAdded = packageName,
                        // The CSV row IS the canonical expense — undo
                        // never materialises it, no snapshot needed.
                        csvSnapshot = null,
                        captureEvents = gson.toJson(listOf(event)),
                        issuerObserved = issuer
                    )
                )
            } else {
                // Corroborating event on an already-linked row: the
                // same link accumulates provenance and the event
                // record — cardinality stays 1 CSV ↔ 1 expense.
                val priorFields = parseFieldsAdded(gson, link.fieldsAdded)
                    .toMutableMap()
                added.forEach { (k, v) -> priorFields.putIfAbsent(k, v) }
                db.reconDao().updateLink(
                    link.copy(
                        sourcesAdded = (
                            link.sourcesAdded?.split(",")
                                ?.filter { it.isNotBlank() }?.toSet()
                                ?: emptySet()
                            ).plus(packageName).sorted()
                            .joinToString(","),
                        captureEvents = gson.toJson(
                            parseCaptureEvents(gson, link.captureEvents) + event
                        ),
                        fieldsAdded = priorFields.takeIf { it.isNotEmpty() }
                            ?.let { gson.toJson(it) }
                    )
                )
            }
        }
        return CaptureResult.Merged(updated)
    }

    /** Minimal absorbed-event record persisted in the link's
     *  `captureEvents` — enough for undo 'capture' materialisation
     *  (01c): the real data of each notification, nothing invented. */
    internal data class ReconCaptureEvent(
        val pkg: String,
        val postTime: Long,
        val amountCents: Long,
        val currency: String,
        val merchant: String?,
        val rawText: String?,
        /** FX day frozen at capture time — recomputing at undo could
         *  re-date the movement after a timezone change (01c). NULL on
         *  links written before the field existed. */
        val fxDate: String? = null
    )

    /** Same {"first","second"} shape the import link's fieldsAdded
     *  serialises (a Kotlin Pair) — prev value, introduced value. */
    internal data class FieldAdded(val first: String?, val second: String?)

    private val reconCaptureEventsType =
        object : TypeToken<List<ReconCaptureEvent>>() {}.type

    private val fieldsAddedType =
        object : TypeToken<Map<String, FieldAdded>>() {}.type

    internal fun parseCaptureEvents(
        gson: Gson,
        json: String?
    ): List<ReconCaptureEvent> =
        json?.let {
            runCatching {
                gson.fromJson<List<ReconCaptureEvent>>(
                    it, reconCaptureEventsType
                )
            }.getOrNull()
        } ?: emptyList()

    internal fun parseFieldsAdded(
        gson: Gson,
        json: String?
    ): Map<String, FieldAdded> =
        json?.let {
            runCatching {
                gson.fromJson<Map<String, FieldAdded>>(it, fieldsAddedType)
            }.getOrNull()
        } ?: emptyMap()

    // ---------- Ciclo de vida de retenciones (DEDUP-01b) ----------

    /**
     * Liquidación de una retención: asocia solo con UNA retención
     * PENDING compatible del mismo banco (patrón registrado, sin
     * edición manual, sin vínculo a plazos, en ventana, importe
     * positivo y decreciente). Sin identidad suficiente devuelve la
     * razón honesta y el ajuste sigue su camino como movimiento
     * propio — nunca se adivina ni se descarta un cargo real.
     */
    private suspend fun tryApplyAdjustment(
        db: SpentIADatabase,
        packageName: String,
        parsed: NotificationParser.ParsedAmount,
        eventTime: Long
    ): Pair<ExpenseEntity?, String?> {
        val candidates = db.expenseDao().findPendingHolds(packageName)
            .filter { e ->
                val p = HoldPatterns.matchesDeep(e)
                val holdPostTime = db.captureEventDao()
                    .earliestPostTimeForExpense(e.id, packageName)
                e.type == ExpenseType.EXPENSE && !e.userEdited &&
                    e.installmentPlanId == null && p != null &&
                    e.currency == parsed.currency &&
                    parsed.cents > 0 && parsed.cents < e.amountCents &&
                    holdPostTime != null &&
                    eventTime - holdPostTime in 0..p.windowMs
            }
        val hold = candidates.singleOrNull() ?: return null to
            if (candidates.isEmpty()) {
                "ajuste sin retención pendiente identificable"
            } else {
                "ajuste ambiguo: ${candidates.size} retenciones plausibles"
            }
        val settled = hold.copy(
            amountCents = parsed.cents,
            chargeState = null,
            rawText = "${hold.rawText.orEmpty()} | ajustado a ${parsed.cents / 100.0} ${parsed.currency}"
        )
        db.expenseDao().update(settled)
        return settled to null
    }

    /**
     * Liberación de una retención: solo neutraliza UNA retención
     * PENDING compatible del mismo banco (mismo patrón, importe
     * exacto, en ventana, sin edición ni vínculo a plazos). En
     * cualquier otro caso el evento queda como diagnóstico — NUNCA
     * genera ingreso, gasto ni bloquea compras posteriores.
     */
    private suspend fun applyRelease(
        db: SpentIADatabase,
        packageName: String,
        parsed: NotificationParser.ParsedAmount,
        eventTime: Long
    ): Pair<CaptureResult, String?> {
        val candidates = db.expenseDao().findPendingHolds(packageName)
            .filter { e ->
                val p = HoldPatterns.matchesDeep(e)
                val holdPostTime = db.captureEventDao()
                    .earliestPostTimeForExpense(e.id, packageName)
                e.type == ExpenseType.EXPENSE && !e.userEdited &&
                    e.installmentPlanId == null && p != null &&
                    e.currency == parsed.currency &&
                    e.amountCents == parsed.cents &&
                    holdPostTime != null &&
                    eventTime - holdPostTime in 0..p.windowMs
            }
        if (candidates.size != 1) {
            return CaptureResult.Discarded(
                if (candidates.isEmpty()) {
                    "cancelación sin retención identificable"
                } else {
                    "cancelación ambigua: ${candidates.size} retenciones"
                }
            ) to null
        }
        val released = candidates.single().copy(chargeState = ChargeState.RELEASED)
        db.expenseDao().update(released)
        return CaptureResult.Released(released) to null
    }

    // La reconciliación provisional Gmail↔PayPal↔banco está desactivada
    // deliberadamente hasta DEDUP-01c (ver mergeEligible): cada evento
    // PayPal/Gmail conserva su propio movimiento.

    // ---------- Política source-aware ----------

    /** Rol de la fuente: institución financiera vs intermediario/canal. */
    internal enum class Role { BANK, WALLET, PAYPAL, GMAIL }

    internal fun roleOf(pkg: String): Role = when (pkg) {
        GMAIL_PKG -> Role.GMAIL
        PAYPAL_PKG -> Role.PAYPAL
        WALLET_PKG -> Role.WALLET
        else -> Role.BANK
    }

    /**
     * Parejas que pueden representar UNA transacción: solo
     * banco<->intermediario (banco↔Wallet con emisor corroborado).
     * Dos bancos distintos son cuentas distintas: TR + Revolut jamás
     * fusionan.
     *
     * La reconciliación cruzada PayPal/Gmail está DESACTIVADA de forma
     * deliberada hasta DEDUP-01c: sin evidencia fiable en todos los
     * formatos reales, el owner prefiere posibles duplicados antes que
     * perder gastos legítimos. La captura de pagos PayPal/Gmail sigue
     * activa (cada notificación genera su movimiento) y los recordatorios
     * / totales de plan ambiguos se siguen rechazando.
     */
    internal fun mergeEligible(newRole: Role, oldRole: Role): Boolean =
        newRole != oldRole &&
            setOf(newRole, oldRole) == setOf(Role.BANK, Role.WALLET)

    /**
     * Corroboración contextual por pareja: el comercio extraído
     * compartido siempre vale; para canal PayPal se exige que el lado
     * BANCO evidencie PayPal en su propio texto (el provisional nunca
     * corrobora un cargo ajeno).
     */
    internal fun corroboratedFor(
        packageName: String,
        content: String,
        newMerchant: String?,
        existing: ExpenseEntity,
        aliases: List<MerchantAliasEntity> = emptyList()
    ): Boolean {
        // La única pareja elegible es banco↔Wallet: Wallet solo prueba
        // identidad cuando la tarjeta subyacente es identificable y
        // coincide con el banco del cargo ("con Trade Republic Visa
        // Card"); sin emisor no hay fusión. Las parejas PayPal/Gmail no
        // llegan aquí (mergeEligible las excluye hasta DEDUP-01c).
        // DEDUP-04b: un alias confirmado puede corroborar la puerta de
        // comercio — TODAS las demás puertas (emisor, roles, vetos)
        // siguen aplicando íntegras.
        return (merchantCorroborated(content, newMerchant, existing) ||
            aliasCorroborated(aliases, packageName, newMerchant, existing)) &&
            issuerMatch(packageName, content, existing)
    }

    /**
     * Identidad comercial completa normalizada de un nombre de
     * comercio (DEDUP-04 §8.3): minúsculas, sin acentos, espacios
     * compactados. `null`/blanco no forma extremo de alias.
     */
    internal fun merchantIdentity(merchant: String?): String? =
        merchant?.let { normalize(it).replace(Regex("\\s+"), " ").trim() }
            ?.takeIf { it.isNotEmpty() }

    /**
     * Puerta de comercio vía alias (§8.3): los extremos son tuplas
     * completas (merchantIdentity, packageName). Solo se acepta la
     * pareja original (lado nuevo = E1, lado existente = E2) o la
     * inversión completa de ambos extremos. Paquetes intercambiados,
     * fuentes distintas o coincidencias parciales se rechazan. El
     * alias NUNCA es transitivo — cada par es una correspondencia
     * exacta entre dos extremos observados.
     */
    internal fun aliasCorroborated(
        aliases: List<MerchantAliasEntity>,
        packageName: String,
        newMerchant: String?,
        existing: ExpenseEntity
    ): Boolean {
        if (aliases.isEmpty()) return false
        val newId = merchantIdentity(newMerchant) ?: return false
        val oldId = merchantIdentity(existing.merchant) ?: return false
        return aliases.any { a ->
            (a.identityA == newId && a.pkgA == packageName &&
                a.identityB == oldId && a.pkgB == existing.sourcePackage) ||
                (a.identityB == newId && a.pkgB == packageName &&
                    a.identityA == oldId && a.pkgA == existing.sourcePackage)
        }
    }

    /**
     * Comprobación por pareja (sugerencias 04b): la misma evidencia
     * léxica de [merchantCorroborated] aplicada entre dos gastos
     * persistidos — cada lado aporta su comercio + texto.
     */
    internal fun merchantCorroboratedPair(
        a: ExpenseEntity,
        b: ExpenseEntity
    ): Boolean {
        val aIds = identityTokens(a.merchant, a.rawText)
        val bIds = identityTokens(b.merchant, b.rawText)
        val aPool = significantTokens(
            listOfNotNull(a.merchant, a.rawText).joinToString(" ")
        ) + aIds
        val bPool = significantTokens(
            listOfNotNull(b.merchant, b.rawText).joinToString(" ")
        ) + bIds
        return aIds.any { it in bPool } || bIds.any { it in aPool }
    }

    /**
     * Emisor identificable en ambas partes y coincidente: "con Trade
     * Republic Visa Card" (Wallet) vs cargo de Trade Republic. Sin
     * evidencia en alguna parte no hay match — el movimiento se conserva.
     */
    /**
     * Procedencia institucional del emisor (DEDUP-04b, auditoría):
     * el paquete bancario ES la institución; Wallet solo acredita
     * mediante la evidencia válida de su cláusula de tarjeta
     * ("con <emisor> <marca> Card" al cierre — la misma que se
     * persiste en `issuerEvidence`). Un nombre de comercio que
     * menciona un banco ("TRADE REPUBLIC STORE … con BBVA Visa
     * Card" → BBVA) NUNCA acredita ese emisor, y una fila histórica
     * sin `issuerEvidence` persistido permanece desconocida — su
     * texto puede haber sido editado manualmente.
     */
    internal fun institutionalIssuer(pkg: String, content: String?): String? =
        issuerOfPackage(pkg) ?: cardIssuerEvidence(pkg, content)

    internal fun institutionalIssuer(e: ExpenseEntity): String? =
        issuerOfPackage(e.sourcePackage) ?: e.issuerEvidence

    internal fun issuerMatch(
        packageName: String,
        content: String,
        existing: ExpenseEntity
    ): Boolean {
        val newIssuer = institutionalIssuer(packageName, content)
        val oldIssuer = institutionalIssuer(existing)
        return newIssuer != null && newIssuer == oldIssuer
    }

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

    internal fun issuerOf(content: String?): String? =
        content?.let { c ->
            issuerAliases.firstOrNull { (re, _) -> re.containsMatchIn(c) }?.second
        }

    /**
     * RECON-01a: evidencia persistente del emisor de tarjeta. Solo una
     * notificación de Wallet puede acreditar la tarjeta subyacente, y
     * únicamente mediante su formato reconocido: la cláusula
     * "con <emisor> <marca> Card" CERRANDO el texto. El emisor no
     * puede contener otro "con" — en "…con Trade Republic Visa Store
     * con BBVA Visa Card" la única tarjeta es la última (BBVA); la
     * primera coincidencia textual jamás acredita. Sin marca
     * reconocida seguida de "card" al final → formato no reconocido
     * → null (un comercio llamado "Trade Republic" tampoco acredita).
     */
    private val walletCardClause = Regex(
        """\bcon\s+((?:(?!\bcon\b)[\s\S]){1,60}?)\s+""" +
            """(?:visa|mastercard|maestro|amex)\s+card\.?\s*$""",
        RegexOption.IGNORE_CASE
    )

    /** Every issuer alias present in a text — the evidence only
     *  counts when exactly ONE is named. */
    private fun issuersIn(content: String): Set<String> =
        issuerAliases.mapNotNull { (re, canonical) ->
            if (re.containsMatchIn(content)) canonical else null
        }.toSet()

    internal fun cardIssuerEvidence(
        packageName: String,
        content: String?
    ): String? {
        if (packageName != WALLET_PKG || content == null) return null
        val clause = walletCardClause.find(content)?.groupValues?.get(1)
            ?: return null
        // A single unequivocal issuer is required — "BBVA / Trade
        // Republic Visa Card" names two incompatible issuers and
        // accredits nothing.
        val issuer = issuersIn(clause).singleOrNull() ?: return null
        // …and the clause must BE that issuer's complete designation:
        // "Trade Republic / Banco Desconocido" leaves an unknown name
        // in the residue — ambiguous, never accredited.
        val residue = issuerAliases.fold(clause) { acc, (re, _) ->
            re.replace(acc, " ")
        }
        if (residue.any { it.isLetterOrDigit() }) return null
        return issuer
    }

    /** Emisor por paquete cuando la fuente ES la institución.
     *  Compartido con TrCsvImport para la resolución de procedencia
     *  de la reconciliación CSV. */
    internal fun issuerOfPackage(pkg: String): String? = when (pkg) {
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
    internal fun issuerConflict(
        packageName: String,
        content: String,
        existing: ExpenseEntity
    ): Boolean {
        val newIssuer = institutionalIssuer(packageName, content)
        val oldIssuer = institutionalIssuer(existing)
        return newIssuer != null && oldIssuer != null && newIssuer != oldIssuer
    }

    // ---------- Procedencia de fuentes ----------

    /** Fuentes ya representadas por el movimiento (csv; NULL = sourcePackage). */
    internal fun seenSourcesOf(e: ExpenseEntity): Set<String> =
        (e.seenSources ?: e.sourcePackage).split(",").toSet()

    /**
     * Añade la fuente entrante preservando la procedencia efectiva: en
     * filas legacy (seenSources NULL) el sourcePackage original cuenta.
     */
    internal fun appendSource(e: ExpenseEntity, pkg: String): String =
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

    internal fun normalize(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "")

    /**
     * Tokens significativos: letra, 3+ caracteres, fuera de la lista
     * genérica. Los números ("240" de "2,40 €") no corroboran.
     */
    internal fun significantTokens(s: String?): Set<String> =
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
    internal fun identityTokens(merchant: String?, text: String?): Set<String> =
        significantTokens(merchant) + merchantishTokens(text) +
            formatMerchantTokens(text)

    /**
     * Corroboración: un identificador de comercio de un lado aparece en
     * el material del otro. Palabras del cuerpo ("has", "paid", "eur")
     * nunca corroboran — el comercio es la única evidencia comparable.
     */
    internal fun merchantCorroborated(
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
    internal fun directionOf(e: ExpenseEntity): String =
        e.type ?: ExpenseType.EXPENSE

    /**
     * Ranking de fuente: el banco real trae mejor comercio que Google
     * Wallet ("MULTIDULCE" — el texto de Wallet describe la tarjeta,
     * no el comercio) y PayPal nombra el comercio real ("Tu compra en
     * AliExpress" vs "en PayPal").
     * A mayor rango, mejor fuente para fusionar.
     */
    internal fun sourceRank(pkg: String): Int = when (pkg) {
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
     * Trade Republic: "Gastaste 150,00 € en Plenergy." → el comercio
     * va delimitado entre "en " y el punto final (DEDUP-01b, B3).
     */
    private val spendAtMerchantRegex = Regex(
        """gastaste\s+[\d.,]+\s*(?:€|eur(?:os)?|usd|\$|gbp|£)\s+""" +
            """en\s+([\p{L}][\p{L}0-9 .,&\-']{0,38}[\p{L}0-9&\-'])\.?\s*$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Heurística para sacar el comercio del texto cuando no hay regla:
     * primero el formato propio de PayPal, luego el remitente de una
     * transferencia recibida; si no, "en MERCADONA", "at TESCO",
     * "de GOMEZ ROSA".
     *
     * El conector del fallback exige frontera de palabra: sin ella el
     * "de" dentro de "Trade" casaba y "…con Trade Republic Visa Card"
     * producía el comercio fantasma "Republic Visa Card".
     */
    private fun extractMerchant(content: String): String? =
        paypalMerchantRegex.find(content)
            ?.groupValues?.get(1)?.trim()?.take(40)
            ?: spendAtMerchantRegex.find(content)
                ?.groupValues?.get(1)?.trim()?.take(40)
            ?: senderRegex.find(content)
                ?.groupValues?.get(1)?.trim()?.take(40)
            ?: Regex(
                """\b(?:en|at|de|from)\s+([A-ZÁÉÍÓÚÑ][A-ZÁÉÍÓÚÑ0-9 .,&\-']{1,39})""",
                RegexOption.IGNORE_CASE
            ).find(content)
                ?.groupValues?.get(1)
                ?.trim()
                ?.take(40)

    // ---------- Comercio en notificaciones de Google Wallet ----------

    /**
     * Comercio de un aviso de pago de Google Wallet: el formato real
     * pone el comercio en el TÍTULO y el cuerpo solo lleva importe +
     * tarjeta ("2,50 € con Trade Republic Visa Card"). El emisor o la
     * tarjeta NUNCA son el comercio. Sin título plausible se prueba el
     * encabezado del cuerpo antes del importe ("LIMA&LIMON 2,40 € con
     * …") y después el extractor genérico.
     */
    private fun walletMerchantOf(
        title: String?,
        text: String?,
        content: String
    ): String? =
        plausibleMerchantTitle(title)
            ?: walletTextHead(text)
            ?: extractMerchant(content)

    /**
     * Título que puede ser un comercio: no está vacío, no nombra al
     * emisor/tarjeta/canal ("Trade Republic", "Visa Card", "Google
     * Wallet"), no contiene un importe y conserva al menos un token
     * significativo (un "Pago realizado" genérico no es un comercio).
     */
    private fun plausibleMerchantTitle(title: String?): String? {
        val t = title?.trim()?.takeIf { it.isNotEmpty() && it.length <= 40 }
            ?: return null
        if (issuerOf(t) != null) return null
        if (isChannelTitle(t)) return null
        if (NotificationParser.analyzeAmount(t).amount != null) return null
        return if (significantTokens(t).isNotEmpty()) t else null
    }

    /**
     * Canal o tarjeta en el título: dos niveles.
     *
     * - Frases de canal concretas por CONTENCIÓN: "Pago realizado
     *   Google Pay" es el canal aunque lleve plantilla delante o
     *   detrás. Son frases específicas — "Google Play" no contiene
     *   "Google Pay" y sigue siendo un comercio.
     * - Nombre de canal/marca como TÍTULO COMPLETO: "Visa", "Wallet",
     *   "Google" o "Trade Republic Visa Card" a secas nombran el
     *   servicio; un comercio llamado igual que la marca puede
     *   acompañarse de más palabras.
     */
    private val channelPhraseRegex = Regex(
        """\b(?:google\s+(?:wallet|pay)|g\s*pay|android\s+pay|""" +
            """samsung\s+(?:pay|wallet)|apple\s+(?:pay|wallet|card)|""" +
            """(?:visa|mastercard|maestro|amex)\s+card)\b""",
        RegexOption.IGNORE_CASE
    )

    private val bareChannelTitleRegex = Regex(
        """^(?:wallet|google|apple|bizum|paypal|""" +
            """visa|mastercard|maestro|amex|tarjeta|card|""" +
            """[\p{L} ]+\s+(?:visa|mastercard|maestro|amex|card))$""",
        RegexOption.IGNORE_CASE
    )

    private fun isChannelTitle(text: String): Boolean =
        channelPhraseRegex.containsMatchIn(text) ||
            bareChannelTitleRegex.matches(text)

    /**
     * Encabezado del cuerpo antes del primer dígito: el formato Wallet
     * sin título de comercio encabeza el texto con el comercio
     * ("LIMA&LIMON 2,40 € con Trade Republic Visa Card"). Un encabezado
     * que solo nombra emisor/tarjeta o vocabulario de plantilla no
     * aporta comercio.
     */
    private fun walletTextHead(text: String?): String? {
        val head = text?.takeWhile { !it.isDigit() }?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 40 } ?: return null
        if (issuerOf(head) != null) return null
        if (isChannelTitle(head)) return null
        if (significantTokens(head).isEmpty()) return null
        // "en MERCADONA 2,40 €…" -> el encabezado pasa por el extractor
        // para despojar el conector en vez de quedarse "en MERCADONA".
        return extractMerchant(head) ?: head
    }
}
