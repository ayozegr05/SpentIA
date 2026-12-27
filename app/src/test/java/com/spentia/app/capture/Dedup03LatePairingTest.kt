package com.spentia.app.capture

import androidx.room.Room
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ChargeState
import com.spentia.app.data.local.entity.ExpenseType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * DEDUP-03 invariant matrix: 24 h delivery-timestamp window and
 * deterministic one-to-one pairing between bank and Wallet. All
 * fixtures synthetic; timestamps are absolute delivery times (postTime).
 */
@RunWith(RobolectricTestRunner::class)
class Dedup03LatePairingTest {

    private lateinit var db: SpentIADatabase

    private val bank = "de.traderepublic.app"
    private val wallet = "com.google.android.apps.walletnfcrel"

    private val MIN = 60_000L
    private val DAY = 24 * 60 * MIN
    private val T0 = 1_766_188_800_000L // 2025-12-27 00:00 UTC boundary

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            SpentIADatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun process(
        pkg: String,
        text: String,
        key: String,
        postTime: Long
    ) = PaymentCapture.process(
        db, pkg, null, text, emptySet(), sbnKey = key, postTime = postTime
    )

    private suspend fun tr(key: String, post: Long, merchant: String = "MERCADONA") =
        process(bank, "Gastaste 12,34 € en $merchant.", key, post)

    private suspend fun wl(key: String, post: Long, merchant: String = "MERCADONA") =
        process(wallet, "$merchant 12,34 € con Trade Republic Visa Card", key, post)

    private fun allExpenses() = runBlocking { db.expenseDao().getAll() }
    private fun allEvents() = runBlocking { db.captureEventDao().getAll() }
    private fun seenSources() = allExpenses().map { it.seenSources }

    // ---------- Late pairing (observed real delays) ----------

    @Test
    fun `wallet delayed 14 minutes merges`() = runBlocking {
        tr("t1", T0)
        val w = wl("w1", T0 + 14 * MIN)
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `wallet delayed 34 minutes merges`() = runBlocking {
        tr("t1", T0)
        val w = wl("w1", T0 + 34 * MIN)
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `wallet delayed 42 minutes merges`() = runBlocking {
        tr("t1", T0)
        val w = wl("w1", T0 + 42 * MIN)
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `bank delayed after wallet merges`() = runBlocking {
        wl("w1", T0)
        val t = tr("t1", T0 + 42 * MIN)
        assertTrue(t is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
        assertEquals(setOf(bank, wallet), allExpenses().single().seenSources!!.split(",").toSet())
    }

    // ---------- Midnight crossing ----------

    @Test
    fun `bank at 23h59 then wallet at 00h30 merges`() = runBlocking {
        tr("t1", T0 - MIN)                    // 23:59
        val w = wl("w1", T0 + 30 * MIN)      // 00:30 next day
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `wallet at 23h59 then bank at 00h30 merges`() = runBlocking {
        wl("w1", T0 - MIN)
        val t = tr("t1", T0 + 30 * MIN)
        assertTrue(t is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    // ---------- Window bounds ----------

    @Test
    fun `exactly 24 hours apart merges`() = runBlocking {
        tr("t1", T0)
        val w = wl("w1", T0 + DAY)
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `beyond 24 hours stays separate`() = runBlocking {
        tr("t1", T0)
        val w = wl("w1", T0 + DAY + 1)
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `bank exactly 24 hours after wallet merges`() = runBlocking {
        wl("w1", T0)
        val t = tr("t1", T0 + DAY)
        assertTrue(t is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `bank beyond 24 hours after wallet stays separate`() = runBlocking {
        wl("w1", T0)
        val t = tr("t1", T0 + DAY + 1)
        assertTrue(t is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    // ---------- Out-of-order processing (audit #2) ----------

    @Test
    fun `candidate processed first with newer postTime merges inside window`() = runBlocking {
        // Llega al procesador antes el evento con postTime posterior:
        // |ΔpostTime| = 30 min sigue dentro de ventana.
        tr("t1", T0 + 30 * MIN)
        val w = wl("w1", T0)
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `candidate processed first beyond absolute window stays separate`() = runBlocking {
        // El candidato se procesó antes pero su postTime es 25 h
        // POSTERIOR al del evento entrante: |Δ| > 24 h -> sin fusión.
        tr("t1", T0 + DAY + 60 * MIN)
        val w = wl("w1", T0)
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `candidate exactly 24 hours newer merges`() = runBlocking {
        // Límite superior también inclusivo: Δ = +24 h exactas.
        tr("t1", T0 + DAY)
        val w = wl("w1", T0)
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    // ---------- Exact merchant preference (audit #1) ----------

    @Test
    fun `wallet pairs with exact merchant not older partial match`() = runBlocking {
        // "SUPERMERCADO" corrobora parcialmente ambas filas, pero el
        // comercio exacto gana aunque el otro candidato sea más antiguo.
        tr("t1", T0, "SUPERMERCADO NORTE")
        tr("t2", T0 + MIN, "SUPERMERCADO SUR")
        val w = wl("w1", T0 + 2 * MIN, "SUPERMERCADO SUR")
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        val merged = (w as PaymentCapture.CaptureResult.Merged).expense
        assertEquals("SUPERMERCADO SUR", merged.merchant)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `contradictory merchant names never merge`() = runBlocking {
        // Cada nombre tiene información que el otro no tiene
        // (NORTE vs SUR) -> no se fusionan aunque todo lo demás
        // coincida: importe, emisor y ventana.
        tr("t1", T0, "SUPERMERCADO NORTE")
        val w = wl("w1", T0 + MIN, "SUPERMERCADO SUR")
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `two contradictory candidates share a word and stay separate`() = runBlocking {
        // Ambos candidatos comparten "SUPERMERCADO" con Wallet pero
        // ninguno coincide ni es abreviatura: cero elegibles.
        tr("t1", T0, "SUPERMERCADO NORTE")
        tr("t2", T0 + MIN, "SUPERMERCADO ESTE")
        val w = wl("w1", T0 + 2 * MIN, "SUPERMERCADO SUR")
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(3, allExpenses().size)
    }

    @Test
    fun `abbreviated merchant still merges`() = runBlocking {
        // "MERCADONA" es abreviatura compatible de "MERCADONA CENTRO"
        // (subconjunto de tokens) -> fusión válida.
        tr("t1", T0, "MERCADONA CENTRO")
        val w = wl("w1", T0 + MIN, "MERCADONA")
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `abbreviated wallet prefers exact candidate over longer name`() = runBlocking {
        // Wallet abrevia; MERCADONA exacto gana a MERCADONA NORTE
        // (ambos compatibles) aunque NORTE sea más antiguo.
        tr("t1", T0, "MERCADONA NORTE")
        tr("t2", T0 + MIN, "MERCADONA")
        val w = wl("w1", T0 + 2 * MIN, "MERCADONA")
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        val merged = (w as PaymentCapture.CaptureResult.Merged).expense
        assertEquals("MERCADONA", merged.merchant)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `contradictory merchant is logged distinctly`() = runBlocking {
        tr("t1", T0, "SUPERMERCADO NORTE")
        wl("w1", T0 + MIN, "SUPERMERCADO SUR")
        assertEquals(
            "comercio contradictorio: movimiento conservado",
            allEvents().first().reason
        )
    }

    @Test
    fun `abbreviation compatible with mutually contradictory candidates stays separate`() = runBlocking {
        // "MERCADONA" abreviada es compatible con NORTE y con SUR, pero
        // NORTE y SUR se contradicen entre sí -> emparejar sería
        // arbitrario: el movimiento se conserva y se registra.
        tr("t1", T0, "MERCADONA NORTE")
        tr("t2", T0 + MIN, "MERCADONA SUR")
        val w = wl("w1", T0 + 2 * MIN, "MERCADONA")
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(3, allExpenses().size)
        assertEquals(
            "emparejamiento ambiguo: comercios contradictorios",
            allEvents().first().reason
        )
    }

    @Test
    fun `wallet first abbreviated then contradictory banks keep count`() = runBlocking {
        // Orden inverso: Wallet llega primero. El primer TR ("MERCADONA
        // NORTE") ve UN único candidato compatible (la fila Wallet
        // abreviada) y se empareja — emparejamiento único, no
        // arbitrario. El segundo TR no puede anexarse a una fila que ya
        // representa a un banco -> movimiento propio.
        wl("w1", T0, "MERCADONA")
        val t1 = tr("t1", T0 + MIN, "MERCADONA NORTE")
        val t2 = tr("t2", T0 + 2 * MIN, "MERCADONA SUR")
        assertTrue(t1 is PaymentCapture.CaptureResult.Merged)
        assertTrue(t2 is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `exact match still wins when contradictory candidates exist`() = runBlocking {
        // Hay coincidencia exacta para "MERCADONA" aunque NORTE y SUR
        // se contradigan: la identidad exacta resuelve sin ambigüedad.
        tr("t1", T0, "MERCADONA NORTE")
        tr("t2", T0 + MIN, "MERCADONA")
        tr("t3", T0 + 2 * MIN, "MERCADONA SUR")
        val w = wl("w1", T0 + 3 * MIN, "MERCADONA")
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        val merged = (w as PaymentCapture.CaptureResult.Merged).expense
        assertEquals("MERCADONA", merged.merchant)
        assertEquals(3, allExpenses().size)
    }

    @Test
    fun `identical twins still pair oldest first among exact matches`() = runBlocking {
        // Comercio idéntico en ambos candidatos -> desempate por
        // antigüedad como antes (uno a uno determinista).
        tr("t1", T0, "SUPERMERCADO")
        tr("t2", T0 + MIN, "SUPERMERCADO")
        val w = wl("w1", T0 + 2 * MIN, "SUPERMERCADO")
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        val merged = (w as PaymentCapture.CaptureResult.Merged).expense
        assertEquals(allExpenses().minByOrNull { it.timestamp }!!.id, merged.id)
        assertEquals(2, allExpenses().size)
    }

    // ---------- Deterministic one-to-one pairing ----------

    @Test
    fun `two identical purchases one hour apart produce two expenses`() = runBlocking {
        tr("t1", T0)
        wl("w1", T0 + 15 * MIN)
        tr("t2", T0 + 60 * MIN)
        val w2 = wl("w2", T0 + 75 * MIN)
        assertTrue(w2 is PaymentCapture.CaptureResult.Merged)
        val all = allExpenses()
        assertEquals(2, all.size)
        assertTrue(all.all { it.seenSources == "com.google.android.apps.walletnfcrel,de.traderepublic.app" })
    }

    @Test
    fun `two identical purchases close together produce two expenses`() = runBlocking {
        tr("t1", T0)
        tr("t2", T0 + 2 * MIN)
        val w1 = wl("w1", T0 + 3 * MIN)
        val w2 = wl("w2", T0 + 5 * MIN)
        assertTrue(w1 is PaymentCapture.CaptureResult.Merged)
        assertTrue(w2 is PaymentCapture.CaptureResult.Merged)
        assertEquals(2, allExpenses().size)
        // determinista: cada Wallet ocupó un TR distinto
        assertEquals(2, allExpenses().map { it.id }.toSet().size)
    }

    @Test
    fun `bank bank wallet wallet pairs deterministically`() = runBlocking {
        tr("t1", T0)
        tr("t2", T0 + MIN)
        val w1 = wl("w1", T0 + 2 * MIN)
        val w2 = wl("w2", T0 + 3 * MIN)
        assertTrue(w1 is PaymentCapture.CaptureResult.Merged)
        assertTrue(w2 is PaymentCapture.CaptureResult.Merged)
        assertEquals(2, allExpenses().size)
        // el primero se empareja con el TR más antiguo
        val first = (w1 as PaymentCapture.CaptureResult.Merged).expense
        assertEquals(allExpenses().minByOrNull { it.timestamp }!!.id, first.id)
    }

    @Test
    fun `wallet bank wallet bank interleaved produces two expenses`() = runBlocking {
        wl("w1", T0)
        tr("t1", T0 + MIN)
        val w2 = wl("w2", T0 + 2 * MIN)
        val t2 = tr("t2", T0 + 3 * MIN)
        assertTrue(t2 is PaymentCapture.CaptureResult.Merged)
        assertTrue(w2 is PaymentCapture.CaptureResult.Inserted ||
            w2 is PaymentCapture.CaptureResult.Merged)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `two wallet events never collapse into one row`() = runBlocking {
        // Dos eventos Wallet legítimos (dos compras) jamás se absorben
        // entre sí: la fuente wallet ya representada queda excluida.
        tr("t1", T0)
        wl("w1", T0 + 30 * MIN)
        val w2 = wl("w2", T0 + 35 * MIN)
        assertTrue(w2 is PaymentCapture.CaptureResult.Inserted ||
            w2 is PaymentCapture.CaptureResult.Merged)
        assertEquals(2, allExpenses().size)
        // ninguna fila tiene wallet dos veces en seenSources
        assertTrue(allExpenses().none {
            it.seenSources!!.split(",").count { s -> s == wallet } > 1
        })
    }

    // ---------- Direct card + wallet purchase ----------

    @Test
    fun `physical card purchase plus wallet purchase keeps two expenses`() = runBlocking {
        // Compra con tarjeta física (solo TR notifica) y otra con Wallet
        // (TR + Wallet): dos compras reales -> dos gastos.
        tr("t1", T0, "RESTAURANTE")                 // tarjeta física
        tr("t2", T0 + 30 * MIN, "RESTAURANTE")      // compra con Wallet
        wl("w1", T0 + 45 * MIN, "RESTAURANTE")
        assertEquals(2, allExpenses().size)
    }

    // ---------- Missing / replayed notifications ----------

    @Test
    fun `wallet without bank notification stays single`() = runBlocking {
        wl("w1", T0)
        assertEquals(1, allExpenses().size)
        assertEquals(wallet, allExpenses().single().sourcePackage)
    }

    @Test
    fun `identical repost is replayed`() = runBlocking {
        tr("t1", T0)
        wl("w1", T0 + MIN)
        val repost = wl("w1", T0 + MIN)
        assertTrue(repost is PaymentCapture.CaptureResult.Replayed)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `repost with new postTime is a new event`() = runBlocking {
        tr("t1", T0)
        wl("w1", T0 + MIN)
        val repost = wl("w2", T0 + 2 * MIN) // nueva entrega, mismo contenido
        assertTrue(repost is PaymentCapture.CaptureResult.Inserted ||
            repost is PaymentCapture.CaptureResult.Merged)
        // nueva entrega = nuevo evento; sin señal de que falta notif
        // del banco, se conserva (riesgo residual documentado)
        assertEquals(2, allExpenses().size)
    }

    // ---------- Indistinguishable / residual risk ----------

    @Test
    fun `single candidate possibly belonging to another purchase merges`() = runBlocking {
        // Compra X con tarjeta física (solo TR) + compra Y con Wallet
        // cuya notificación TR nunca llegó: Wallet ve un único
        // candidato corroborado y se empareja — indistinguible sin
        // identificador financiero compartido (riesgo residual).
        tr("t1", T0, "TAXI")                        // compra X (tarjeta)
        val w = wl("w1", T0 + 30 * MIN, "TAXI")     // compra Y (Wallet)
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    // ---------- Incompatible merchant / issuer ----------

    @Test
    fun `different merchants never merge`() = runBlocking {
        tr("t1", T0, "MERCADONA")
        val w = wl("w1", T0 + MIN, "FARMACIA")
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `different card issuers never merge`() = runBlocking {
        tr("t1", T0)
        val w = process(
            wallet, "MERCADONA 12,34 € con Revolut Visa Card", "w1", T0 + MIN
        )
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `wallet without issuer evidence never merges`() = runBlocking {
        tr("t1", T0)
        val w = process(wallet, "MERCADONA 12,34 € con Visa Card", "w1", T0 + MIN)
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    // ---------- Diagnostic notes ----------

    @Test
    fun `deterministic pairing between multiple candidates is logged`() = runBlocking {
        tr("t1", T0)
        tr("t2", T0 + MIN)
        wl("w1", T0 + 2 * MIN)
        val last = allEvents().first()
        assertEquals(
            "emparejamiento determinista entre 2 candidatos",
            last.reason
        )
    }

    @Test
    fun `uncorroborated same amount keeps diagnostic note`() = runBlocking {
        tr("t1", T0)
        wl("w1", T0 + MIN, "FARMACIA")
        val last = allEvents().first()
        assertEquals("posible duplicado sin corroboración", last.reason)
    }

    // ---------- RELEASED holds never absorb pairings (audit #4) ----------

    private val holdText = "Gastaste 150,00 € en Plenergy."
    private val releaseText = "Se ha cancelado el cargo de 150,00 €"
    private val adjustText = "Tu pago se ha ajustado a 38,03 €."
    private val walletHoldText = "Plenergy 150,00 € con Trade Republic Visa Card"

    @Test
    fun `wallet pairs with new pending hold not released twin`() = runBlocking {
        process(bank, holdText, "h1", T0)
        process(bank, releaseText, "r1", T0 + 2 * MIN)
        process(bank, holdText, "h2", T0 + 10 * MIN)
        val r = process(wallet, walletHoldText, "w1", T0 + 15 * MIN)

        val rows = allExpenses()
        assertEquals(2, rows.size)
        val released = rows.single { it.chargeState == ChargeState.RELEASED }
        val merged = (r as PaymentCapture.CaptureResult.Merged).expense
        assertEquals(ChargeState.PENDING, merged.chargeState)
        assertEquals(
            setOf(bank, wallet),
            merged.seenSources!!.split(",").toSet()
        )
        assertEquals(ChargeState.RELEASED, released.chargeState)
        assertEquals(bank, released.seenSources)
    }

    @Test
    fun `late wallet matching only a released hold stays separate`() = runBlocking {
        process(bank, holdText, "h1", T0)
        process(bank, releaseText, "r1", T0 + 2 * MIN)
        val r = process(wallet, walletHoldText, "w1", T0 + 30 * MIN)

        val rows = allExpenses()
        assertEquals(2, rows.size)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val released = rows.single { it.chargeState == ChargeState.RELEASED }
        assertEquals(bank, released.seenSources)
        val own = rows.single { it.chargeState != ChargeState.RELEASED }
        assertEquals(wallet, own.seenSources)
        assertEquals(
            "posible coincidencia con retención cancelada",
            allEvents().first().reason
        )
    }

    @Test
    fun `wallet merged into pending hold ends released`() = runBlocking {
        process(bank, holdText, "h1", T0)
        process(wallet, walletHoldText, "w1", T0 + MIN)
        val r = process(bank, releaseText, "r1", T0 + 5 * MIN)

        assertTrue(r is PaymentCapture.CaptureResult.Released)
        val row = allExpenses().single()
        assertEquals(ChargeState.RELEASED, row.chargeState)
        assertEquals(
            setOf(bank, wallet),
            row.seenSources!!.split(",").toSet()
        )
    }

    @Test
    fun `wallet merged into pending hold then adjusted settles`() = runBlocking {
        process(bank, holdText, "h1", T0)
        process(wallet, walletHoldText, "w1", T0 + MIN)
        val r = process(bank, adjustText, "a1", T0 + 5 * MIN)

        assertTrue(r is PaymentCapture.CaptureResult.Adjusted)
        val row = allExpenses().single()
        assertEquals(3803, row.amountCents)
        assertEquals(null, row.chargeState)
        assertEquals(
            setOf(bank, wallet),
            row.seenSources!!.split(",").toSet()
        )
    }
}
