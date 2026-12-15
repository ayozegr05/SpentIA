package com.spentia.app.capture

import androidx.room.Room
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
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
    fun `source repost same key new postTime same content is replay`() = runBlocking {
        process(bank, text = "Gastaste 5,00 € en CAFE", key = "k1", postTime = 1000)
        // La fuente republica la misma notificación (postTime nuevo).
        val repost = process(bank, text = "Gastaste 5,00 € en CAFE",
            key = "k1", postTime = 2000)
        assertTrue(repost is PaymentCapture.CaptureResult.Replayed)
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
        process(bank, text = "Compra en MERCADONA por 12,34 €", key = "k1")
        db.expenseDao().deleteById(allExpenses().single().id)

        val replay = process(bank, text = "Compra en MERCADONA por 12,34 €",
            key = "k1")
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
        val other = process(wallet, text = "OTRATIENDA 50,00 € con Visa Card")
        assertTrue(other is PaymentCapture.CaptureResult.Inserted)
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
        process(wallet, text = "LIMA&LIMON 2,40 € con Visa Card")
        val second = process(bank, text = "Compra en LIMA&LIMON por 2,40 €")
        assertTrue(second is PaymentCapture.CaptureResult.Merged)
        val all = allExpenses()
        assertEquals(1, all.size)
        assertEquals(bank, all.single().sourcePackage)
    }

    @Test
    fun `cross-source merge works wallet after bank`() = runBlocking {
        process(bank, text = "Compra en LIMA&LIMON por 2,40 €")
        val second = process(wallet, text = "LIMA&LIMON 2,40 € con Visa Card")
        assertTrue(second is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
        // El banco (mejor rango) conserva la fuente.
        assertEquals(bank, allExpenses().single().sourcePackage)
    }

    @Test
    fun `third source after a merge still merges`() = runBlocking {
        process(wallet, text = "MERCADONA 12,34 € con Visa Card")
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        val third = process(
            "com.revolut.revolut", text = "You paid 12,34 € at MERCADONA"
        )
        assertTrue(third is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `user-edited merchant and category survive enrichment`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        val id = allExpenses().single().id
        db.expenseDao().update(
            allExpenses().single().copy(merchant = "MiTienda", categoryId = 7)
        )

        val merge = process(wallet, text = "MERCADONA 12,34 € con Visa Card")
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
    fun `bank charge naming paypal absorbs the provisional`() = runBlocking {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2666, currency = "EUR", merchant = "PayPal",
                categoryId = null, sourcePackage = gmail,
                rawText = "Has realizado un pago de 26,66 € EUR",
                timestamp = System.currentTimeMillis() - 5 * 86_400_000L,
                payMethod = "PayPal"
            )
        )
        val r = process(
            openbank,
            text = "Cargo de 26,66 EUR de PayPal (Europe) S.a r.l."
        )
        assertTrue(r is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
        assertEquals(openbank, allExpenses().single().sourcePackage)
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
                    process(wallet, text = "LIMA&LIMON 2,40 € con Visa Card", key = "w1")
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
    fun `restore invalidates event history inside the transaction`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €", key = "k1")
        assertEquals(1, allEvents().size)

        val json = """{"version":2,"categories":[],"rules":[],""" +
            """"expenses":[{"id":50,"amountCents":900,"currency":"EUR",""" +
            """"merchant":"RESTORED","categoryId":null,"sourcePackage":"x",""" +
            """"rawText":null,"timestamp":1}],"trips":[],"installments":[]}"""
        assertEquals(
            BackupManager.RestoreResult.Success,
            BackupManager.restore(db, json)
        )
        assertTrue(allEvents().isEmpty())
        assertEquals("RESTORED", allExpenses().single().merchant)

        // Y el proceso sigue funcionando sobre la historia nueva.
        val r = process(bank, text = "Compra en OTRO por 1,00 €", key = "k1")
        assertTrue(r is PaymentCapture.CaptureResult.Inserted)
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
