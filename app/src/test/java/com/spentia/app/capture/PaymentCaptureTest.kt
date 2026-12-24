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
        val first = process(wallet, text = "LIMA&LIMON 2,40 € con Trade Republic Visa Card")
        assertTrue(first is PaymentCapture.CaptureResult.Inserted)

        val second = process(bank, text = "Compra en LIMA&LIMON por 2,40 €")
        assertTrue(second is PaymentCapture.CaptureResult.Merged)

        val all = allExpenses()
        assertEquals(1, all.size)
        // El banco tiene mejor ranking: aporta paquete y texto.
        assertEquals(bank, all.single().sourcePackage)
    }

    @Test
    fun `fuente de peor ranking que llega despues se fusiona`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €")

        val dup = process(wallet, text = "MERCADONA 12,34 € con Trade Republic Visa Card")

        // Confirmado (comercio corroborado): un solo gasto, sin insertar
        // otra fila ni notificar dos veces.
        assertTrue(dup is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    // ---------- Comercio en avisos de Google Wallet ----------

    @Test
    fun `wallet toma el comercio del titulo cuando es plausible`() = runBlocking {
        // Formato real de Wallet: el comercio va en el título y el
        // cuerpo solo lleva importe + tarjeta. Antes el comercio salía
        // como "Republic Visa Card" (el "de" dentro de "Trade" casaba
        // como conector del extractor genérico).
        val result = process(
            wallet,
            title = "HELADERIA LA PLAZA",
            text = "2,50 € con Trade Republic Visa Card"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        val e = allExpenses().single()
        assertEquals("HELADERIA LA PLAZA", e.merchant)
        assertEquals(250L, e.amountCents)
        assertEquals("EUR", e.currency)
        assertEquals(wallet, e.sourcePackage)
    }

    @Test
    fun `wallet sin comercio no inventa la tarjeta como comercio`() = runBlocking {
        val result = process(
            wallet,
            text = "2,50 € con Trade Republic Visa Card"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals(null, allExpenses().single().merchant)
    }

    @Test
    fun `wallet con comercio al inicio del cuerpo lo extrae`() = runBlocking {
        // Otro formato Wallet observado: comercio encabezando el texto.
        val result = process(
            wallet,
            text = "LIMA&LIMON 2,40 € con Trade Republic Visa Card"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals("LIMA&LIMON", allExpenses().single().merchant)
    }

    @Test
    fun `wallet con titulo de tarjeta no lo usa como comercio`() = runBlocking {
        val result = process(
            wallet,
            title = "Trade Republic Visa Card",
            text = "2,50 € con Trade Republic Visa Card"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals(null, allExpenses().single().merchant)
    }

    @Test
    fun `wallet acepta comercio que comparte marca con el canal`() = runBlocking {
        // El filtro de canal es de título completo: "Google Play" y
        // "Apple Store" son comercios aunque el canal se llame Google
        // Wallet / Apple Pay.
        var result = process(
            wallet,
            title = "Google Play",
            text = "12,99 € con Trade Republic Visa Card"
        )
        assertTrue(result is PaymentCapture.CaptureResult.Inserted)

        result = process(
            wallet,
            title = "Apple Store",
            text = "49,00 € con Trade Republic Visa Card"
        )
        assertTrue(result is PaymentCapture.CaptureResult.Inserted)

        val merchants = allExpenses().map { it.merchant }.toSet()
        assertEquals(setOf("Google Play", "Apple Store"), merchants)
    }

    @Test
    fun `wallet rechaza nombres de canal como comercio`() = runBlocking {
        for ((title, amount) in listOf(
            "Google Wallet" to "1,00",
            "Google Pay" to "2,00",
            "Apple Pay" to "3,00",
            "Trade Republic Visa Card" to "4,00"
        )) {
            val result = process(
                wallet,
                title = title,
                text = "$amount € con Trade Republic Visa Card"
            )
            assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        }

        assertTrue(allExpenses().all { it.merchant == null })
    }

    @Test
    fun `wallet rechaza canal aunque el titulo lleve texto de plantilla`() = runBlocking {
        for ((title, amount) in listOf(
            "Pago realizado Google Wallet" to "1,00",
            "Pago realizado Google Pay" to "2,00",
            "Pago realizado G Pay" to "3,00",
            "Pago realizado Android Pay" to "4,00",
            "Pago realizado Samsung Pay" to "5,00",
            "Pago realizado Visa Card" to "6,00"
        )) {
            val result = process(
                wallet,
                title = title,
                text = "$amount € con Trade Republic Visa Card"
            )
            assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        }

        assertTrue(allExpenses().all { it.merchant == null })
    }

    @Test
    fun `wallet titulo de comercio observado se conserva`() = runBlocking {
        // Caso real que originó la corrección (nombre del comercio,
        // sin sufijos de tarjeta ni texto privado).
        val result = process(
            wallet,
            title = "OASIS DEL GELATO",
            text = "2,50 € con Trade Republic Visa Card"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals("OASIS DEL GELATO", allExpenses().single().merchant)
    }

    @Test
    fun `wallet y banco del mismo cargo se fusionan con comercio del titulo`() = runBlocking {
        process(
            wallet,
            title = "HELADERIA LA PLAZA",
            text = "2,50 € con Trade Republic Visa Card"
        )

        val second = process(
            bank,
            text = "Gastaste 2,50 € en Heladeria La Plaza."
        )

        assertTrue(second is PaymentCapture.CaptureResult.Merged)
        assertEquals(1, allExpenses().size)
    }

    @Test
    fun `el titulo de un banco no se confunde con el comercio`() = runBlocking {
        // La extracción bancaria no cambia: el comercio sale del formato
        // del cuerpo, nunca del título de la app.
        val result = process(
            bank,
            title = "Trade Republic",
            text = "Gastaste 5,00 € en Plenergy."
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals("Plenergy", allExpenses().single().merchant)
    }

    @Test
    fun `conector generico sigue extrayendo comercio del banco`() = runBlocking {
        val result = process(bank, text = "Has pagado 7,00 € en TALLER NORTE")

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals("TALLER NORTE", allExpenses().single().merchant)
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
    fun `cargo del banco tras provisional de gmail se conserva`() = runBlocking {
        // Reconciliación provisional desactivada hasta DEDUP-01c: el
        // cargo se conserva como movimiento propio aunque el correo
        // corrobora el mismo comercio.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2666,
                currency = "EUR",
                merchant = "PayPal",
                categoryId = null,
                sourcePackage = gmail,
                rawText = "Has realizado un pago de 26,66 € EUR a TEMU",
                timestamp = System.currentTimeMillis() - 2 * 86_400_000L,
                payMethod = "PayPal"
            )
        )

        val result = process(
            openbank,
            text = "Te informamos de que recibirás un cargo por " +
                "importe de 26,66 EUR de TEMU con PayPal"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `correo de paypal tras el cargo se conserva`() = runBlocking {
        // Reconciliación desactivada: el correo genera su movimiento
        // provisional aunque el cargo corrobora el comercio.
        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = 2666,
                currency = "EUR",
                merchant = "PayPal (Europe)",
                categoryId = null,
                sourcePackage = openbank,
                rawText = "cargo por importe de 26,66 EUR de TEMU con PayPal",
                payMethod = "PayPal"
            )
        )

        val result = process(
            gmail,
            title = "servicio@paypal.es",
            text = "Has realizado un pago de 26,66 € EUR a TEMU"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `correo de paypal sin comercio tras el cargo se conserva`() = runBlocking {
        // Sin evidencia de comercio el canal no prueba la transacción:
        // el correo se conserva como provisional independiente.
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

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals(2, allExpenses().size)
    }

    @Test
    fun `notificacion propia nunca se procesa`() = runBlocking {
        val result = process("com.spentia.app", text = "Gastaste 5,00 €")

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    // ---------- MON-01: integridad monetaria ----------

    @Test
    fun `importe con miles y decimales se captura exacto`() = runBlocking {
        val result = process(bank, text = "Compra en HIPER por 1.234,56 €")

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals(123456L, allExpenses().single().amountCents)
    }

    @Test
    fun `moneda pegada al importe no trunca el token`() = runBlocking {
        // Antes: "€1234,56" se leía como 1,23 €
        val result = process(bank, text = "Has pagado €1234,56 en AMAZON")

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        assertEquals(123456L, allExpenses().single().amountCents)
    }

    @Test
    fun `importe fuera de rango se descarta sin insertar`() = runBlocking {
        // Antes: "1.000.001,00 €" colaba como 1,00 €
        val result = process(bank, text = "Has pagado 1.000.001,00 € en X")

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertEquals(
            "importe no válido o fuera de rango",
            (result as PaymentCapture.CaptureResult.Discarded).reason
        )
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `separador ambiguo en euros se descarta`() = runBlocking {
        val result = process(bank, text = "Has pagado 7,555 € en TIENDA")

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertEquals(
            "importe ambiguo (varios valores)",
            (result as PaymentCapture.CaptureResult.Discarded).reason
        )
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `varios importes distintos se descartan sin elegir`() = runBlocking {
        val result = process(
            bank,
            text = "Pagaste en 3 plazos de 5,00 € total 15,00 €"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `notificacion rechazada no modifica gastos existentes`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        assertEquals(1, allExpenses().size)

        process(bank, text = "Pagaste en 3 plazos de 5,00 € total 15,00 €")
        process(bank, text = "Has pagado 1.000.001,00 €")

        val all = allExpenses()
        assertEquals(1, all.size)
        assertEquals(1234L, all.single().amountCents)
    }

    @Test
    fun `equivalente entre parentesis y saldo no son el cargo`() = runBlocking {
        val result = process(
            "com.revolut.revolut",
            title = "YouTube",
            text = "Has pagado 6,75 € (7,29 US$) en YouTube\n" +
                "Saldo del Pocket EUR: 8,22 €"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        val e = allExpenses().single()
        assertEquals(675L, e.amountCents)
        assertEquals("EUR", e.currency)
    }

    @Test
    fun `importe de miles USD con coma se captura`() = runBlocking {
        val result = process(bank, text = "You paid 1,234 USD at STORE")

        assertTrue(result is PaymentCapture.CaptureResult.Inserted)
        val e = allExpenses().single()
        assertEquals(123400L, e.amountCents)
        assertEquals("USD", e.currency)
    }

    // ---------- Auditoría MON-01 ronda 2 ----------

    @Test
    fun `saldo informativo no sustituye al importe primario invalido`() = runBlocking {
        val result = process(
            bank,
            text = "Has pagado 1.000.001,00 €\nSaldo: 8,22 €"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `notificacion de solo saldo no inserta gasto`() = runBlocking {
        val result = process(bank, text = "Saldo de tu tarjeta: 500 €")

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `dolar con prefijo no soportado se descarta`() = runBlocking {
        val result = process(bank, text = "Has pagado CAD$30,00 en SHOP")

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `rechazos no tocan registros previos`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        process(bank, text = "Has pagado 1,234 € (12 USD)")
        process(bank, text = "Has pagado CAD$30,00")

        val all = allExpenses()
        assertEquals(1, all.size)
        assertEquals(1234L, all.single().amountCents)
    }

    // ---------- Disputa de auditoría: verificación empírica ----------

    @Test
    fun `comision valida no sustituye a primario ambiguo`() = runBlocking {
        val result = process(bank, text = "Has pagado 1,234 € Comisión: 2,00 €")

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `comision valida no sustituye a primario fuera de rango`() = runBlocking {
        val result = process(
            bank,
            text = "Has pagado 1.000.001,00 € Comisión: 2,00 €"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `apostrofo tras simbolo no inserta prefijo menor`() = runBlocking {
        val result = process(bank, text = "Pago €12'345,67 en TIENDA")

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    // ---------- Ronda 4: token malformado no deja pasar al secundario ----------

    @Test
    fun `comision no sustituye a primario con apostrofo`() = runBlocking {
        val result = process(
            bank,
            text = "Has pagado €12'345,67 Comisión: 2,00 €"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `comision no sustituye a primario con apostrofo sufijo`() = runBlocking {
        val result = process(
            bank,
            text = "Has pagado 12'345,67 € Comisión: 2,00 €"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `apostrofo tipografico no inserta nada`() = runBlocking {
        val result = process(
            bank,
            text = "Has pagado €12’345,67 Comisión: 2,00 €"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        assertTrue(allExpenses().isEmpty())
    }

    @Test
    fun `rechazo por apostrofo no modifica registros previos`() = runBlocking {
        process(bank, text = "Compra en MERCADONA por 12,34 €")
        val before = allExpenses()
        assertEquals(1, before.size)

        val result = process(
            bank,
            text = "Has pagado €12'345,67 Comisión: 2,00 €"
        )

        assertTrue(result is PaymentCapture.CaptureResult.Discarded)
        val after = allExpenses()
        assertEquals(1, after.size)
        assertEquals(1234L, after[0].amountCents)
    }

}
