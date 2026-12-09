package com.spentia.app.capture

import androidx.room.Room
import com.spentia.app.core.PaymentCapture
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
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
 * Pipeline de captura contra Room en memoria: parseo, deduplicación
 * entre fuentes, palabras ignoradas y la fuente provisional de Gmail
 * (correo de PayPal -> cargo del banco días después).
 */
@RunWith(RobolectricTestRunner::class)
class PaymentCaptureTest {

    private lateinit var db: SpentIADatabase

    private val wallet = "com.google.android.apps.walletnfcrel"
    private val bank = "de.traderepublic.app"
    private val openbank = "es.openbank.mobile"
    private val gmail = "com.google.android.gm"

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
        ignore: Set<String> = emptySet()
    ) = PaymentCapture.process(db, pkg, title, text, ignore)

    private fun allExpenses() = runBlocking { db.expenseDao().getAll() }

    @Test
    fun `cargo del banco se inserta con importe y comercio`() = runBlocking {
        val result = process(bank, text = "Compra en MERCADONA por 12,34 €")

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        val expense = allExpenses().single()
        assertEquals(1234L, expense.amountCents)
        assertEquals("EUR", expense.currency)
        assertEquals(bank, expense.sourcePackage)
    }

    @Test
    fun `wallet y banco del mismo cargo se fusionan en un gasto`() = runBlocking {
        val first = process(wallet, text = "LIMA&LIMON 2,40 € con Visa Card")
        assertTrue(first is PaymentCapture.CaptureResult.Inserted)

        val second = process(bank, text = "Compra en LIMA&LIMON por 2,40 €")
        assertTrue(second is PaymentCapture.CaptureResult.Merged)

        val all = allExpenses()
        assertEquals(1, all.size)
        // El banco tiene mejor ranking: aporta paquete y texto.
        assertEquals(bank, all.single().sourcePackage)
    }

    @Test
    fun `fuente de peor ranking que llega despues se descarta`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €")

        val dup = process(wallet, text = "MERCADONA 12,34 € con Visa Card")

        assertTrue(dup is PaymentCapture.CaptureResult.Discarded)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `palabra ignorada descarta la notificacion`() = runBlocking {
        val result = process(
            bank,
            text = "Compra en SAVEBACK por 5,00 €",
            ignore = setOf("saveback")
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertEquals(
            "palabra ignorada: saveback",
            (result as PaymentCapture.CaptureResult.Discarded).reason
        )
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `publicidad con importe no se captura`() = runBlocking {
        val result = process(
            bank,
            text = "Oferta exclusiva: consigue un ETF gratis por 500 €"
        )

        assertEquals(
            "publicidad",
            (result as PaymentCapture.CaptureResult.Discarded).reason
        )
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `importe sin vocabulario de transaccion se descarta`() = runBlocking {
        val result = process(bank, text = "Tu saldo es de 1.234,56 €")

        assertEquals(
            "sin vocabulario de transacción",
            (result as PaymentCapture.CaptureResult.Discarded).reason
        )
    }

    @Test
    fun `revolut has pagado se captura`() = runBlocking {
        val result = process(
            "com.revolut.revolut",
            title = "YouTube",
            text = "Has pagado 6,75 € (7,29 US\$) en YouTube"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals(675L, allExpenses().single().amountCents)
    }

    @Test
    fun `correo de paypal en gmail se captura como PayPal`() = runBlocking {
        val result = process(
            gmail,
            title = "servicio@paypal.es",
            text = "Has realizado un pago de 26,66 € EUR correspondiente " +
                "a tu plan de Paga en 3"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        val expense = allExpenses().single()
        assertEquals(2666L, expense.amountCents)
        assertEquals("PayPal", expense.payMethod)
    }

    @Test
    fun `correo de gmail que no es de paypal se ignora`() = runBlocking {
        val result = process(
            gmail,
            title = "Amazon.es",
            text = "Tu pedido de 19,99 € ha sido enviado"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `cargo del banco absorbe el provisional de gmail sin duplicar`() = runBlocking {
        // El correo de PayPal llegó hace 2 días y ya generó el gasto.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2666,
                currency = "EUR",
                merchant = "PayPal",
                categoryId = null,
                sourcePackage = gmail,
                rawText = "Has realizado un pago de 26,66 € EUR",
                timestamp = System.currentTimeMillis() - 2 * 86_400_000L,
                payMethod = "PayPal"
            )
        )

        val result = process(
            openbank,
            text = "Te informamos de que recibirás un cargo por " +
                "importe de 26,66 EUR de PayPal (Europe) S.a r.l."
        )

        assertTrue(result is PaymentCapture.CaptureResult.Merged)
        val all = allExpenses()
        assertEquals(1, all.size)
        // Misma fila, ahora con la fuente del banco.
        assertEquals(openbank, all.single().sourcePackage)
        assertEquals("PayPal", all.single().payMethod)
    }

    @Test
    fun `correo de paypal que llega despues del cargo se descarta`() = runBlocking {
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2666,
                currency = "EUR",
                merchant = "PayPal (Europe)",
                categoryId = null,
                sourcePackage = openbank,
                rawText = "cargo por importe de 26,66 EUR de PayPal",
                payMethod = "PayPal"
            )
        )

        val result = process(
            gmail,
            title = "servicio@paypal.es",
            text = "Has realizado un pago de 26,66 € EUR"
        )

        assertEquals(
            "duplicado: el banco ya lo registró",
            (result as PaymentCapture.CaptureResult.Discarded).reason
        )
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `notificacion propia nunca se procesa`() = runBlocking {
        val result = process("com.spentia.app", text = "Gastaste 5,00 €")

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }
}
