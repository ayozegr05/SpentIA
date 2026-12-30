package com.spentia.app.capture

import androidx.room.Room
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.CaptureEventEntity
import com.spentia.app.data.local.entity.CaptureOutcome
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.local.entity.ExpenseType
import com.spentia.app.data.repository.BackupManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * DEDUP-01a invariant matrix: notification-event identity, three-level
 * transaction matching, PayPal classification, provisional identity,
 * concurrency and backup/restore compatibility. All fixtures synthetic.
 */
@RunWith(RobolectricTestRunner::class)
class Dedup01aIntegrityTest {

    private lateinit var db: SpentIADatabase

    private val bank = "de.traderepublic.app"
    private val wallet = "com.google.android.apps.walletnfcrel"
    private val openbank = "es.openbank.mobile"
    private val gmail = "com.google.android.gm"
    private val paypalApp = "com.paypal.android.p2pmobile"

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
        title: String? = null,
        text: String? = null,
        key: String? = null,
        postTime: Long? = null
    ) = PaymentCapture.process(
        db, pkg, title, text, emptySet(), sbnKey = key, postTime = postTime
    )

    private fun allExpenses() = runBlocking { db.expenseDao().getAll() }
    private fun allEvents() = runBlocking { db.captureEventDao().getAll() }

    // ---------- Event identity ----------

    @Test
    fun `exact replay suppressed for paypal and gmail sources`() = runBlocking {
        // La protección de replay sigue activa aunque la reconciliación
        // esté desactivada: misma entrega = cero mutación.
        process(gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU",
            key = "k1", postTime = 1000)
        val replay = process(gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU",
            key = "k1", postTime = 1000)
        assertTrue(replay is PaymentCapture.CaptureResult.Replayed)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `exact replay same key and content mutates nothing`() = runBlocking {
        val first = process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        assertTrue(first is PaymentCapture.CaptureResult.Inserted)

        val replay = process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        assertTrue(replay is PaymentCapture.CaptureResult.Replayed)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `repost same key and text with new postTime is preserved`() = runBlocking {
        process(bank, text = "Gastaste 5,00 € en CAFE", key = "k1", postTime = 1000)
        // La fuente republica el mismo texto bajo la misma clave con
        // postTime distinto: no es la misma entrega. Si no se puede
        // distinguir de una compra legítima, el movimiento se conserva.
        val repost = process(bank, text = "Gastaste 5,00 € en CAFE",
            key = "k1", postTime = 2000)
        assertTrue(repost is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `historical revision replay collapses not only latest`() = runBlocking {
        // La clave k1 fue usada por dos revisiones; el sistema reenvía
        // la PRIMERA revisión: sigue siendo la misma entrega.
        process(bank, text = "Gastaste 5,00 € en CAFE", key = "k1", postTime = 1000)
        process(bank, text = "Gastaste 7,50 € en CAFE", key = "k1", postTime = 2000)
        assertEquals(2, allExpenses().size)

        val replay = process(bank, text = "Gastaste 5,00 € en CAFE",
            key = "k1", postTime = 1000)
        assertTrue(replay is PaymentCapture.CaptureResult.Replayed)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `event without delivery metadata is always evaluated as new`() = runBlocking {
        // Sin clave SBN no hay evidencia de identidad de evento: se
        // procesa como nuevo (la política de transacción decide).
        process(bank, text = "Gastaste 5,00 € en CAFE", key = null, postTime = 1000)
        val again = process(bank, text = "Gastaste 5,00 € en CAFE",
            key = null, postTime = 1000)
        assertTrue(again is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `expired event identity does not collapse a new delivery`() = runBlocking {
        // Un evento fuera de retención (>30 días) se poda antes de la
        // búsqueda de replay: la entrega antigua no tapona la nueva.
        val old = System.currentTimeMillis() - 31 * 86_400_000L
        db.captureEventDao().insert(
            CaptureEventEntity(
                sourcePackage = bank, sbnKey = "k1", postTime = 1000,
                contentHash = PaymentCapture::class.java
                    .getDeclaredMethod("contentHash", String::class.java)
                    .let {
                        it.isAccessible = true
                        it.invoke(PaymentCapture, "Gastaste 5,00 € en CAFE") as Long
                    },
                outcome = CaptureOutcome.INSERTED, recordedAt = old
            )
        )
        val r = process(bank, text = "Gastaste 5,00 € en CAFE",
            key = "k1", postTime = 1000)
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `same key with updated content is evaluated as a new event`() = runBlocking {
        process(bank, text = "Gastaste 5,00 € en CAFE", key = "k1", postTime = 1000)
        // La app actualizó el contenido de la notificación.
        val updated = process(bank, text = "Gastaste 7,50 € en CAFE",
            key = "k1", postTime = 2000)
        // Contenido distinto = evento nuevo: se evalúa con la política
        // de transacción (importe distinto -> movimiento independiente).
        assertTrue(updated is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `key reuse with different transaction is a new event`() = runBlocking {
        process(bank, text = "Gastaste 5,00 € en CAFE", key = "k1", postTime = 1000)
        val other = process(bank, text = "Gastaste 9,00 € en TAXI",
            key = "k1", postTime = 3000)
        assertTrue(other is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `two legitimate purchases with identical text both insert`() = runBlocking {
        // Dos cafés reales producen el mismo texto bajo claves distintas:
        // el contenido idéntico no prueba duplicidad.
        val a = process(bank, text = "Gastaste 2,40 € en CAFE",
            key = "k1", postTime = 1000)
        val b = process(bank, text = "Gastaste 2,40 € en CAFE",
            key = "k2", postTime = 2000)
        assertTrue(a is PaymentCapture.CaptureResult.Inserted)
        assertTrue(b is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `event identity survives database close and reopen`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val file = ctx.getDatabasePath("dedup01a-test.db")
        file.delete()
        val fileDb = Room.databaseBuilder(ctx, SpentIADatabase::class.java, "dedup01a-test.db")
            .addMigrations(*SpentIADatabase.ALL_MIGRATIONS).build()
        try {
            val r1 = PaymentCapture.process(
                fileDb, bank, null, "Compra en MERCADONA por 12,34 €",
                emptySet(), sbnKey = "k1", postTime = 1000
            )
            assertTrue(r1 is PaymentCapture.CaptureResult.Inserted)
        } finally {
            fileDb.close()
        }
        val reopened = Room.databaseBuilder(
            ctx, SpentIADatabase::class.java, "dedup01a-test.db"
        ).addMigrations(*SpentIADatabase.ALL_MIGRATIONS).build()
        try {
            val r2 = PaymentCapture.process(
                reopened, bank, null, "Compra en MERCADONA por 12,34 €",
                emptySet(), sbnKey = "k1", postTime = 1000
            )
            assertTrue(r2 is PaymentCapture.CaptureResult.Replayed)
            assertEquals(1, reopened.expenseDao().getAll().size)
        } finally {
            reopened.close()
            file.delete()
        }
    }

    @Test
    fun `replay after expense deletion does not resurrect the row`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        db.expenseDao().deleteById(allExpenses().single().id)

        // La misma entrega reenviada tras borrar el gasto no lo recrea.
        val replay = process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        assertTrue(replay is PaymentCapture.CaptureResult.Replayed)
        assertTrue(allExpenses().isEmpty())
    }

    // ---------- Transaction matching policy ----------

    @Test
    fun `same amount different direction never merges`() = runBlocking {
        process(bank, text = "Has recibido 50,00 € de Juan")
        val purchase = process(wallet, text = "TIENDA 50,00 € con Visa Card")
        assertTrue(purchase is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
        assertEquals(1, allExpenses().count { it.type == ExpenseType.INCOME })
    }

    @Test
    fun `same amount clearly different merchants stay separate`() = runBlocking {
        process(bank, text = "Compra en FARMACIA por 50,00 €")
        val other = process(wallet, text = "OTRATIENDA 50,00 € con Trade Republic Visa Card")
        assertTrue(other is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `wallet without identifiable issuer never merges`() = runBlocking {
        // "con Visa Card" no identifica la tarjeta subyacente: dos
        // compras independientes del mismo comercio no se fusionan.
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        val w = process(wallet, text = "MERCADONA 12,34 € con Visa Card")
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `different currency same amount stays separate`() = runBlocking {
        process(bank, text = "Compra en TIENDA por 50,00 €")
        val other = process(
            "com.revolut.revolut", text = "You paid 50.00 USD at TIENDA"
        )
        assertTrue(other is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `cross-source merge works bank after wallet`() = runBlocking {
        process(wallet, text = "LIMA&LIMON 2,40 € con Trade Republic Visa Card")
        val second = process(bank, text = "Compra en LIMA&LIMON por 2,40 €")
        assertTrue(second is PaymentCapture.CaptureResult.Merged)
        val all = allExpenses()
        assertEquals(1, all.size)
        assertEquals(bank, all.single().sourcePackage)
    }

    @Test
    fun `cross-source merge works wallet after bank`() = runBlocking {
        process(bank, text = "Compra en LIMA&LIMON por 2,40 €")
        val second = process(wallet, text = "LIMA&LIMON 2,40 € con Trade Republic Visa Card")
        assertTrue(second is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
        // El banco (mejor rango) conserva la fuente.
        assertEquals(bank, allExpenses().single().sourcePackage)
    }

    // ---------- Política source-aware ----------

    @Test
    fun `two banks same merchant and amount stay separate`() = runBlocking {
        // Trade Republic y Revolut son instituciones financieras
        // distintas: nunca se fusionan aunque todo coincida.
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        val second = process(
            "com.revolut.revolut", text = "You paid 12,34 € at MERCADONA"
        )
        assertTrue(second is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `revolut wallet same purchase merges in both orders`() = runBlocking {
        // Revolut + Wallet (tarjeta Revolut): una sola compra.
        process("com.revolut.revolut", text = "You paid 12,34 € at MERCADONA")
        val w = process(wallet, text = "MERCADONA 12,34 € con Revolut Visa Card")
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `wallet first revolut charge merges`() = runBlocking {
        process(wallet, text = "MERCADONA 12,34 € con Revolut Visa Card")
        val b = process("com.revolut.revolut", text = "You paid 12,34 € at MERCADONA")
        assertTrue(b is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `conflicting card issuer evidence prevents merging`() = runBlocking {
        // El cargo es de Trade Republic pero la notificación de Wallet
        // evidencia la tarjeta Revolut: emisores en conflicto.
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        val w = process(wallet, text = "MERCADONA 12,34 € con Revolut Visa Card")
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `reconciled wallet plus independent identical wallet stays separate`() = runBlocking {
        // Compra 1: Wallet + TR se fusionan. Compra 2 (idéntica): la
        // notificación de Wallet no debe ser absorbida por la transacción
        // ya reconciliada — la fuente wallet ya está representada.
        process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card",
            key = "w1")
        process(bank, text = "Compra en MERCADONA por 12,34 €", key = "b1")
        assertEquals(1, allExpenses().size)

        val second = process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card",
            key = "w2")
        assertTrue(second is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `multiple corroborated candidates pair deterministically`() = runBlocking {
        // Dos compras legítimas en el mismo comercio e importe cobradas
        // por Trade Republic: la notificación de Wallet (tarjeta TR)
        // corrobora ambas. DEDUP-03 — decisión del propietario: dos
        // compras equivalentes con sus avisos deben producir 2 gastos;
        // la asignación es determinista, nunca arbitraria.
        process(bank, text = "Compra en MERCADONA por 12,34 €", key = "t1")
        process(bank, text = "Compra en MERCADONA por 12,34 €", key = "t2")
        val w = process(
            wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card", key = "w1"
        )
        assertTrue(w is PaymentCapture.CaptureResult.Merged)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `merchant names sharing generic tokens stay separate`() = runBlocking {
        // "TIENDA" es genérico: TIENDA A vs TIENDA B no corroboran
        // aunque el emisor de tarjeta coincida.
        process(bank, text = "Compra en TIENDA A por 12,34 €")
        val w = process(wallet, text = "TIENDA B 12,34 € con Trade Republic Visa Card")
        assertTrue(w is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `paypal app plus gmail confirmation stay separate until dedup01c`() = runBlocking {
        // Reconciliación PayPal/Gmail desactivada (DEDUP-01a cierre):
        // aun corroborados por comercio, cada fuente conserva su
        // movimiento — posible duplicado > gasto perdido.
        process(paypalApp, text = "Tu compra en MERCADONA — El pago de 12,34 € se está procesando")
        val g = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 12,34 € EUR en MERCADONA"
        )
        assertTrue(g is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `unrelated bank third source after merge stays separate`() = runBlocking {
        // Wallet + TR fusionados: un cargo de OTRO banco con el mismo
        // importe es una transacción independiente, no una tercera fuente.
        process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card")
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        assertEquals(1, allExpenses().size)
        val third = process(
            "com.revolut.revolut", text = "You paid 12,34 € at MERCADONA"
        )
        assertTrue(third is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `second bank never merges into row already representing a bank`() = runBlocking {
        // Wallet + TR fusionados ({wallet, TR}): un cargo de Openbank
        // del mismo importe NO puede anexarse a un movimiento que ya
        // representa a otro banco.
        process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card")
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        assertEquals(1, allExpenses().size)

        val second = process(openbank, text = "Cargo de 12,34 EUR en MERCADONA")
        assertTrue(second is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `corroborated paypal third source stays separate until dedup01c`() = runBlocking {
        // Aunque el pago PayPal corrobora comercio e importe con la
        // transacción ya reconciliada, la reconciliación PayPal está
        // desactivada: el movimiento se conserva.
        process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card")
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        assertEquals(1, allExpenses().size)
        val third = process(
            paypalApp,
            text = "Tu compra en MERCADONA — El pago de 12,34 € se está procesando"
        )
        assertTrue(third is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `user-edited merchant and category survive enrichment`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        val id = allExpenses().single().id
        db.expenseDao().update(
            allExpenses().single().copy(merchant = "MiTienda", categoryId = 7)
        )

        val merge = process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card")
        assertTrue(merge is PaymentCapture.CaptureResult.Merged)
        val e = db.expenseDao().getById(id)!!
        assertEquals("MiTienda", e.merchant)
        assertEquals(7L, e.categoryId)
    }

    // ---------- D1: wallet + "Trade Republic" ya no es publicidad ----------

    @Test
    fun `wallet text with trade republic is not promotion`() = runBlocking {
        val r = process(
            wallet, text = "MERCADONA 5,00 € con Trade Republic Visa Card"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(500L, allExpenses().single().amountCents)
    }

    @Test
    fun `real promotion still rejected`() = runBlocking {
        val r = process(
            bank, text = "Publi: oferta exclusiva consigue 500 € gratis"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertEquals("publicidad", (r as PaymentCapture.CaptureResult.Discarded).reason)
    }

    // ---------- D9/D12: clasificación PayPal ----------

    @Test
    fun `upcoming paypal reminder never creates an expense`() = runBlocking {
        val r = process(
            gmail, title = "servicio@paypal.es",
            text = "Tu pago de Paga en 3 plazos está en camino. " +
                "El próximo pago de 18,82 € EUR se cargará en tu cuenta."
        )
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertEquals(
            "recordatorio de pago próximo",
            (r as PaymentCapture.CaptureResult.Discarded).reason
        )
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `performed paypal payment is captured as provisional`() = runBlocking {
        val r = process(
            gmail, title = "servicio@paypal.es",
            text = "Se ha procesado tu pago de Paga en 3 plazos. " +
                "Tu pago se está procesando. Has realizado un pago de " +
                "13,69 € EUR correspondiente a tu plan de Paga en 3."
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        val e = allExpenses().single()
        assertEquals(1369L, e.amountCents)
        assertEquals("PayPal", e.payMethod)
    }

    @Test
    fun `ambiguous plan total creates nothing and mutates nothing`() = runBlocking {
        // Cargo ajeno cercano: bajo la heurística vieja hacía descartar
        // el pago y/o mutaba su comercio — ahora no se toca nada.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 5000, currency = "EUR", merchant = "FARMACIA",
                categoryId = 9, sourcePackage = bank, rawText = "x"
            )
        )
        val r = process(
            paypalApp,
            text = "El pago de 133,81 € se ha completado"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Discarded)
        assertEquals(
            "plan total ambiguo: sin corroboración",
            (r as PaymentCapture.CaptureResult.Discarded).reason
        )
        val all = allExpenses()
        assertEquals(1, all.size)
        assertEquals("FARMACIA", all.single().merchant)
        assertEquals(9L, all.single().categoryId)
    }

    // ---------- D10: identidad del provisional ----------

    @Test
    fun `unrelated bank charge does not absorb gmail provisional`() = runBlocking {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2666, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Has realizado un pago de 26,66 € EUR",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal"
            )
        )
        val r = process(openbank, text = "Cargo de 26,66 EUR en FARMACIA")
        // Sin evidencia PayPal en el propio cargo: movimiento separado.
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `bank charge no longer absorbs gmail provisional`() = runBlocking {
        // Reconciliación provisional desactivada hasta DEDUP-01c:
        // aunque el correo y el cargo corroboran el mismo comercio, el
        // cargo se conserva como movimiento independiente.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2666, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Has realizado un pago de 26,66 € EUR a TEMU",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal"
            )
        )
        val r = process(
            openbank,
            text = "Cargo de 26,66 EUR de TEMU con PayPal"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `merchant-free paypal installments stay separate`() = runBlocking {
        // Dos cuotas de planes distintos: mismo importe, mismo canal y
        // misma plantilla ("procesando", "plazos") pero SIN comercio
        // identificable — la plantilla no es evidencia de comercio.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Tu pago de Paga en 3 plazos se está procesando.",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal", seenSources = gmail
            )
        )
        val r = process(openbank, text = "Cargo de 13,69 EUR de PayPal (Europe)")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `merchant-free paypal installments stay separate reverse order`() = runBlocking {
        // Cargo bancario primero, correo sin comercio después: tampoco
        // se descarta — se inserta como provisional independiente.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = openbank,
                rawText = "Cargo de 13,69 EUR de PayPal (Europe)",
                payMethod = "PayPal", seenSources = openbank
            )
        )
        val r = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `paypal merchant capitalization variants stay separate until dedup01c`() = runBlocking {
        // Aun con el mismo comercio normalizado (temu = TEMU), la
        // reconciliación PayPal/Gmail está desactivada.
        process(paypalApp,
            text = "Tu compra en temu — El pago de 13,69 € se está procesando")
        val g = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU"
        )
        assertTrue(g is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `status wording en proceso is never merchant evidence`() = runBlocking {
        // Defecto reproducido por Codex: "en proceso" se extraía como
        // comercio por el conector genérico "en" y dos cuotas PayPal
        // independientes con la misma plantilla se fusionaban.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Tu pago de 13,69 € EUR está en proceso",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal", seenSources = gmail
            )
        )
        val r = process(
            openbank,
            text = "Cargo de 13,69 EUR de PayPal en proceso"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `stored unverified merchant cannot establish paypal identity`() = runBlocking {
        // Escenario exacto de Codex: el cargo real queda con merchant
        // "PayPal en proceso" por la extracción de conectores; el correo
        // independiente posterior NO puede apoyarse en ese valor.
        val b = process(
            openbank,
            text = "Cargo de 13,69 EUR de PayPal en proceso"
        )
        assertTrue(b is PaymentCapture.CaptureResult.Inserted)
        val m = process(
            gmail, title = "servicio@paypal.es",
            text = "Tu pago de 13,69 € está en proceso"
        )
        assertTrue(m is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `legacy row with wrongly extracted merchant stays separate`() = runBlocking {
        // Fila antigua cuyo merchant quedó como "proceso": ese valor
        // almacenado no es evidencia de transacción.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "proceso",
                categoryId = null, sourcePackage = openbank,
                rawText = "Cargo de 13,69 EUR de PayPal en proceso",
                payMethod = "PayPal", seenSources = openbank
            )
        )
        val r = process(
            gmail, title = "servicio@paypal.es",
            text = "Tu pago de 13,69 € está en proceso"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `user edited merchant cannot establish paypal identity`() = runBlocking {
        // El usuario editó el comercio del provisional a "proceso":
        // un cargo independiente con la misma palabra no reconcilia.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "proceso",
                categoryId = null, sourcePackage = gmail,
                rawText = "Tu pago de 13,69 € EUR está en proceso",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal", seenSources = gmail
            )
        )
        val r = process(
            openbank,
            text = "Cargo de 13,69 EUR de PayPal en proceso"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `status wording en proceso stays separate reverse order`() = runBlocking {
        // Cargo primero, correo después: el correo no se descarta
        // apoyándose en "en proceso" compartido.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = openbank,
                rawText = "Cargo de 13,69 EUR de PayPal en proceso",
                payMethod = "PayPal", seenSources = openbank
            )
        )
        val r = process(
            gmail, title = "servicio@paypal.es",
            text = "Tu pago de 13,69 € EUR está en proceso"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `status wording en curso and en camino stay separate`() = runBlocking {
        // Otras descripciones de estado ordinarias tras conector no son
        // comercio: dos cuotas distintas con la misma redacción.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Tu pago de 13,69 € EUR está en curso",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal", seenSources = gmail
            )
        )
        val r = process(
            openbank,
            text = "Cargo de 13,69 EUR de PayPal en curso"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)

        // Segundo par con "en camino" — también conservado.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Tu pago de 13,69 € EUR está en camino",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal", seenSources = gmail
            )
        )
        val r2 = process(
            openbank,
            text = "Cargo de 13,69 EUR de PayPal en camino"
        )
        assertTrue(r2 is PaymentCapture.CaptureResult.Inserted)
        assertEquals(4, allExpenses().size)
    }

    @Test
    fun `unknown paypal formats stay unsupported`() = runBlocking {
        // Formato no reconocido sin campo de comercio delimitado:
        // la reconciliación automática queda sin soporte — se conserva,
        // no se adivina.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = null,
                categoryId = null, sourcePackage = gmail,
                rawText = "Movimiento PayPal: 13,69 EUR registrado",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal", seenSources = gmail
            )
        )
        val r = process(
            openbank,
            text = "Cargo de 13,69 EUR de PayPal (Europe)"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `gmail mail after unrelated bank charge inserts as provisional`() = runBlocking {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2666, currency = "EUR", merchant = "FARMACIA",
                categoryId = null, sourcePackage = openbank,
                rawText = "Cargo en FARMACIA 26,66 EUR"
            )
        )
        val r = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 26,66 € EUR"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `repeated gmail confirmation of independent payment is preserved`() = runBlocking {
        // Sin reconciliación provisional: correo, cargo y segundo correo
        // idéntico (pago independiente, misma cuota) son tres
        // movimientos conservados.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Has realizado un pago de 13,69 € EUR a TEMU",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal", seenSources = gmail
            )
        )
        process(openbank, text = "Cargo de 13,69 EUR de TEMU con PayPal")
        assertEquals(2, allExpenses().size)

        val second = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU",
            key = "g2", postTime = 2000
        )
        assertTrue(second is PaymentCapture.CaptureResult.Inserted)
        assertEquals(3, allExpenses().size)
    }

    @Test
    fun `multiple provisionals for one charge are never arbitrarily absorbed`() = runBlocking {
        // Dos correos provisionales del mismo importe y mismo comercio:
        // el cargo no puede saber cuál es — conserva todo, no elige.
        val ts = System.currentTimeMillis() - 5 * 86_400_000L
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Has realizado un pago de 13,69 € EUR a TEMU",
                timestamp = ts, payMethod = "PayPal"
            )
        )
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Has realizado un pago de 13,69 € EUR a TEMU",
                timestamp = ts, payMethod = "PayPal"
            )
        )
        val r = process(openbank, text = "Cargo de 13,69 EUR de TEMU con PayPal")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(3, allExpenses().size)
    }

    // ---------- Ronda 3: PayPal / procedencia ----------

    @Test
    fun `independent paypal purchases different merchants stay separate`() = runBlocking {
        // App PayPal + correo Gmail de OTRO comercio con el mismo
        // importe: el canal compartido no prueba la transacción.
        process(paypalApp,
            text = "Tu compra en ALIEXPRESS — El pago de 13,69 € se está procesando")
        val g = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU"
        )
        assertTrue(g is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `independent paypal purchases different merchants reverse order`() = runBlocking {
        process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU"
        )
        val p = process(paypalApp,
            text = "Tu compra en ALIEXPRESS — El pago de 13,69 € se está procesando")
        assertTrue(p is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `bank charge does not absorb provisional naming another merchant`() = runBlocking {
        // El provisional evidencia TEMU; el cargo PayPal del banco no
        // nombra comercio alguno — la identidad es ambigua: se conserva.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Has realizado un pago de 13,69 € EUR a TEMU",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal", seenSources = gmail
            )
        )
        val r = process(openbank, text = "Cargo de 13,69 EUR de PayPal (Europe)")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `gmail naming different merchant is not discarded by bank charge`() = runBlocking {
        // Cargo PayPal ya registrado; un correo que nombra OTRO comercio
        // con el mismo importe es un pago independiente: inserta.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = openbank,
                rawText = "Cargo de 13,69 EUR de PayPal (Europe)",
                payMethod = "PayPal", seenSources = openbank
            )
        )
        val r = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU"
        )
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `gmail mail after corroborated bank charge stays separate`() = runBlocking {
        // Reconciliación desactivada: el correo no se descarta ni se
        // fusiona — genera su propio movimiento; el segundo correo
        // idéntico también (pago independiente, no duplicado).
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1369, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = openbank,
                rawText = "Cargo de 13,69 EUR de TEMU con PayPal",
                payMethod = "PayPal", seenSources = openbank
            )
        )
        val first = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU",
            key = "g1", postTime = 1000
        )
        assertTrue(first is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)

        val second = process(
            gmail, title = "servicio@paypal.es",
            text = "Has realizado un pago de 13,69 € EUR a TEMU",
            key = "g2", postTime = 2000
        )
        assertTrue(second is PaymentCapture.CaptureResult.Inserted)
        assertEquals(3, allExpenses().size)
    }

    @Test
    fun `legacy row without seenSources keeps original provenance`() = runBlocking {
        // Fila legacy (seenSources NULL): al fusionar, la fuente original
        // del banco no se pierde — queda {banco, wallet}.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 1234, currency = "EUR", merchant = "MERCADONA",
                categoryId = null, sourcePackage = bank,
                rawText = "Compra en MERCADONA por 12,34 €",
                seenSources = null
            )
        )
        process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card")
        val seen = allExpenses().single().seenSources!!
        assertTrue(seen.contains(bank))
        assertTrue(seen.contains(wallet))
    }

    @Test
    fun `seenSources survives export and restore round trip`() = runBlocking {
        process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card")
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        val seen = allExpenses().single().seenSources!!
        assertTrue(seen.contains(wallet))
        assertTrue(seen.contains(bank))

        val exported = BackupManager.export(db).let {
            (it as BackupManager.ExportResult.Success).json
        }
        assertTrue(exported.contains("seenSources"))
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, exported)
        )
        assertTrue(allExpenses().single().seenSources!!.contains(bank))
    }

    @Test
    fun `failed restore inside transaction preserves events and data`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        // Fallo REAL dentro de la transacción: la primera operación de
        // la restauración (deleteAll de installments) lanza porque la
        // tabla fue destruida — rollback atómico completo.
        db.openHelper.writableDatabase.execSQL("DROP TABLE installments")
        val json = """{"version":2,"categories":[],"rules":[],""" +
            """"expenses":[{"id":50,"amountCents":900,"currency":"EUR",""" +
            """"merchant":"RESTORED","categoryId":null,"sourcePackage":"x",""" +
            """"rawText":null,"timestamp":1}],"trips":[],"installments":[]}"""
        val r = BackupManager.restore(db, json)
        assertTrue(r is BackupManager.RestoreResult.Failed)
        // Nada se escribió: gasto original e identidad de evento intactos,
        // incluido el vínculo expenseId (clearExpenseLinks no se ejecutó).
        assertEquals(1, allExpenses().size)
        assertEquals(bank, allExpenses().single().sourcePackage)
        assertEquals(1, allEvents().size)
        assertEquals(allExpenses().single().id, allEvents().single().expenseId)
    }

    // ---------- Concurrencia determinista ----------

    @Test
    fun `concurrent same notification event yields exactly one expense`() = runBlocking {
        val results = coroutineScope {
            (1..8).map {
                async(Dispatchers.IO) {
                    process(
                        bank, text = "Compra en MERCADONA por 12,34 €",
                        key = "k1", postTime = 1000
                    )
                }
            }.awaitAll()
        }
        assertEquals(1, allExpenses().size)
        assertEquals(
            1,
            results.count { it is PaymentCapture.CaptureResult.Inserted }
        )
        assertTrue(
            results.all {
                it is PaymentCapture.CaptureResult.Inserted ||
                    it is PaymentCapture.CaptureResult.Replayed
            }
        )
    }

    @Test
    fun `concurrent independent purchases both commit`() = runBlocking {
        coroutineScope {
            listOf(
                async(Dispatchers.IO) {
                    process(bank, text = "Compra en MERCADONA por 12,34 €", key = "a")
                },
                async(Dispatchers.IO) {
                    process(bank, text = "Compra en FARMACIA por 77,77 €", key = "b")
                }
            ).awaitAll()
        }
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `concurrent cross-source same transaction yields one expense`() = runBlocking {
        val results = coroutineScope {
            listOf(
                async(Dispatchers.IO) {
                    process(
                        wallet,
                        text = "LIMA&LIMON 2,40 € con Trade Republic Visa Card",
                        key = "w1"
                    )
                },
                async(Dispatchers.IO) {
                    process(bank, text = "Compra en LIMA&LIMON por 2,40 €", key = "b1")
                }
            ).awaitAll()
        }
        assertEquals(1, allExpenses().size)
        assertEquals(
            1,
            results.count { it is PaymentCapture.CaptureResult.Inserted }
        )
        assertEquals(
            1,
            results.count { it is PaymentCapture.CaptureResult.Merged }
        )
    }

    // ---------- Persistencia / restore ----------

    @Test
    fun `capture event is recorded with outcome and expense id`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €", key = "k1")
        val events = allEvents()
        assertEquals(1, events.size)
        assertEquals(CaptureOutcome.INSERTED, events.single().outcome)
        assertEquals(allExpenses().single().id, events.single().expenseId)
    }

    @Test
    fun `restore keeps event identity but unlinks stale expense refs`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        assertEquals(1, allEvents().size)

        val json = """{"version":2,"categories":[],"rules":[],""" +
            """"expenses":[{"id":50,"amountCents":900,"currency":"EUR",""" +
            """"merchant":"RESTORED","categoryId":null,"sourcePackage":"x",""" +
            """"rawText":null,"timestamp":1}],"trips":[],"installments":[]}"""
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, json)
        )
        // La identidad de evento sobrevive al restore (la entrega ya fue
        // procesada), pero el expenseId queda NULO: los ids restaurados
        // podrían referirse a filas ajenas.
        val ev = allEvents().single()
        assertNull(ev.expenseId)
        assertEquals("RESTORED", allExpenses().single().merchant)

        // Replay de la entrega pre-restore: sigue siendo replay, no se
        // duplica el movimiento aunque el backup lo borrara.
        val replay = process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        assertTrue(replay is PaymentCapture.CaptureResult.Replayed)
        assertEquals(1, allExpenses().size)

        // Una compra nueva idéntica tras el restore inserta con normalidad.
        val fresh = process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k2", postTime = 2000)
        assertTrue(fresh is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `failed restore preserves event history and financial data`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        val r = BackupManager.restore(db, "esto no es json")
        assertTrue(r is BackupManager.RestoreResult.Invalid)
        // Historia intacta: la entrega sigue contando como procesada.
        assertEquals(1, allEvents().size)
        assertEquals(1, allExpenses().size)
        val replay = process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        assertTrue(replay is PaymentCapture.CaptureResult.Replayed)
    }

    @Test
    fun `restore with overlapping expense ids cannot attach stale event refs`() = runBlocking {
        // El evento 1 apuntaba al gasto id=50 pre-restore; tras restaurar
        // un dataset distinto que TAMBIÉN tiene id=50, el evento ya no
        // puede asociarse a esa fila ajena.
        process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1", postTime = 1000)
        val json = """{"version":2,"categories":[],"rules":[],""" +
            """"expenses":[{"id":50,"amountCents":999,"currency":"EUR",""" +
            """"merchant":"OTRA COSA","categoryId":null,""" +
            """"sourcePackage":"x","rawText":null,"timestamp":1}],""" +
            """"trips":[],"installments":[]}"""
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, json)
        )
        assertNull(allEvents().single().expenseId)
    }

    @Test
    fun `possible duplicate without corroboration is preserved not discarded`() = runBlocking {
        process(bank, text = "Compra en TIENDA por 12,34 €")
        // Mismo importe, otra fuente, comercio distinto: el resultado
        // conserva ambos movimientos (nunca descarte silencioso).
        val r = process("com.revolut.revolut", text = "You paid 12,34 € at OTHER")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `income events from different senders stay separate`() = runBlocking {
        process(bank, text = "Has recibido 50,00 € de Juan")
        val other = process("com.revolut.revolut", text = "You received 50,00 € from Maria")
        assertTrue(other is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().count { it.type == ExpenseType.INCOME })
    }

    @Test
    fun `own notification and empty content never record events`() = runBlocking {
        process("com.spentia.app", text = "Gastaste 5,00 €", key = "k")
        process(bank, text = "", key = "k2")
        assertTrue(allExpenses().isEmpty())
        assertTrue(allEvents().isEmpty())
    }

    @Test
    fun `discarded event is recorded for correlation`() = runBlocking {
        process(bank, text = "Tu saldo es de 1.234,56 €", key = "k1")
        val e = allEvents().single()
        assertEquals(CaptureOutcome.DISCARDED, e.outcome)
        assertEquals("sin vocabulario de transacción", e.reason)
        assertNull(e.expenseId)
    }
}
