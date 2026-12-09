package com.spentia.app.parser

import com.spentia.app.data.parser.NotificationParser
import com.spentia.app.data.parser.NotificationParser.ParsedAmount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class NotificationParserTest {

    @Test
    fun `formato europeo con coma decimal`() {
        assertEquals(240L, NotificationParser.extractAmountCents("Pago de 2,40 € en REPSOL"))
        assertEquals(1250L, NotificationParser.extractAmountCents("Has pagado 12,50 €"))
    }

    @Test
    fun `formato con punto decimal y EUR`() {
        assertEquals(240L, NotificationParser.extractAmountCents("You paid 2.40 EUR"))
        assertEquals(300L, NotificationParser.extractAmountCents("Pagaste 3.00 EUR en CEPSA"))
    }

    @Test
    fun `simbolo euro delante del importe`() {
        assertEquals(1250L, NotificationParser.extractAmountCents("Cargo: €12,50 en cafetería"))
        assertEquals(240L, NotificationParser.extractAmountCents("EUR 2,40 payment"))
    }

    @Test
    fun `miles con punto y decimales con coma`() {
        assertEquals(123456L, NotificationParser.extractAmountCents("Compra de 1.234,56 €"))
    }

    @Test
    fun `solo miles sin decimales`() {
        assertEquals(123400L, NotificationParser.extractAmountCents("Has pagado 1.234 €"))
    }

    @Test
    fun `importe entero sin decimales`() {
        assertEquals(1500L, NotificationParser.extractAmountCents("Gasto 15€ en BP"))
        assertEquals(800L, NotificationParser.extractAmountCents("8 euros en el bar"))
    }

    @Test
    fun `palabra euros en minuscula y mayuscula`() {
        assertEquals(875L, NotificationParser.extractAmountCents("Gasto de 8,75 euros"))
        assertEquals(875L, NotificationParser.extractAmountCents("Gasto de 8,75 EUROS"))
    }

    @Test
    fun `texto sin importe devuelve null`() {
        assertNull(NotificationParser.extractAmountCents("Hola, ¿qué tal?"))
        assertNull(NotificationParser.extractAmountCents("Te llegó un pago"))
    }

    @Test
    fun `importe cero devuelve null`() {
        assertNull(NotificationParser.extractAmountCents("Pago de 0,00 €"))
    }

    @Test
    fun `dolares con simbolo`() {
        assertEquals(
            ParsedAmount(5000L, "USD"),
            NotificationParser.extractAmount("You paid $50.00 at AMAZON")
        )
        assertEquals(
            ParsedAmount(1999L, "USD"),
            NotificationParser.extractAmount("Pago de 19,99 $ en STEAM")
        )
    }

    @Test
    fun `dolares con USD y palabra`() {
        assertEquals(
            ParsedAmount(4520L, "USD"),
            NotificationParser.extractAmount("Cargo de 45,20 USD")
        )
        assertEquals(
            ParsedAmount(3000L, "USD"),
            NotificationParser.extractAmount("Gasto de 30 dólares")
        )
    }

    @Test
    fun `libras esterlinas`() {
        assertEquals(
            ParsedAmount(1299L, "GBP"),
            NotificationParser.extractAmount("£12.99 at TESCO")
        )
        assertEquals(
            ParsedAmount(2000L, "GBP"),
            NotificationParser.extractAmount("Pago de 20,00 GBP")
        )
        assertEquals(
            ParsedAmount(1000L, "GBP"),
            NotificationParser.extractAmount("Coste: 10 libras")
        )
    }

    @Test
    fun `euros siguen siendo EUR`() {
        assertEquals(
            ParsedAmount(240L, "EUR"),
            NotificationParser.extractAmount("Pago de 2,40 €")
        )
    }

    @Test
    fun `formatos de bancos espanoles`() {
        assertEquals(2350L, NotificationParser.extractAmountCents("Compra en MERCADONA por 23,50€"))
        assertEquals(
            875L,
            NotificationParser.extractAmountCents("Cargo de 8,75 € en CAFETERIA con tu tarjeta ••4521")
        )
        assertEquals(
            1500L,
            NotificationParser.extractAmountCents("Has enviado un Bizum de 15,00 € a Juan")
        )
        assertEquals(
            4299L,
            NotificationParser.extractAmountCents("Se ha realizado un cargo de 42,99 EUR en NETFLIX")
        )
    }

    @Test
    fun `publicidad bancaria con importe no cuenta como movimiento`() {
        val publi = "Tu mejor eleccion: 3,25% TAE Para todo el dinero que " +
            "traigas a Openbank con el deposito a 6 meses por tener tu nomina " +
            "domiciliada o un ingreso mensual (min. 900€). Empieza a ahorrar " +
            "desde hoy *Publi"
        assertTrue(NotificationParser.isPromotion(publi))
    }

    @Test
    fun `un recibo domiciliado real no es promo`() {
        assertFalse(NotificationParser.isPromotion("Recibo domiciliado: 45,00€"))
    }

    @Test
    fun `pago de Revolut con has pagado se captura`() {
        // Texto real de la noti de Revolut (titulo + texto) que se perdia.
        val youtube = "YouTube Has pagado 6,75 € (7,29 US\$) en YouTube 🍿\n" +
            "⚠️ Saldo del Pocket EUR: 8,22 €"
        assertFalse(NotificationParser.isPromotion(youtube))
        assertTrue(NotificationParser.hasTransactionHint(youtube))
        assertEquals(ParsedAmount(675, "EUR"), NotificationParser.extractAmount(youtube))
        assertEquals(
            NotificationParser.Direction.EXPENSE,
            NotificationParser.detectDirection(youtube)
        )
    }

    @Test
    fun `participios y preteritos de pago cuentan como movimiento`() {
        listOf(
            "Has pagado 12,00 € en Mercadona",
            "Has gastado 8,50 € en Amazon",
            "Compraste por 20,00 € en Zara",
            "Te han cobrado 9,99 € de Spotify",
            "Se ha abonado 50,00 € en tu cuenta",
            "Has transferido 30,00 € a Juan",
            "Pago realizado: 4,20 €",
            "Cobro de 15,00 € de Netflix"
        ).forEach {
            assertTrue("Debe detectarse: $it", NotificationParser.hasTransactionHint(it))
        }
    }

    @Test
    fun `correo de PayPal de plazo procesado se captura como cuota`() {
        // Noti real de Gmail (remitente + asunto + extracto).
        val mail = "servicio@paypal.es Se ha procesado tu pago de Paga en 3 plazos\n" +
            "Ayoze Gómez Rosa, estamos procesando el pago.\n" +
            "Hola, Ayoze Gómez Rosa\nTu pago se está procesando.\n" +
            "Has realizado un pago de 26,66 € EUR correspondiente a tu plan de Paga en 3"
        assertFalse(NotificationParser.isPromotion(mail))
        assertTrue(NotificationParser.hasTransactionHint(mail))
        assertFalse(NotificationParser.isInstallmentPlanTotal(mail))
        assertEquals(ParsedAmount(2666, "EUR"), NotificationParser.extractAmount(mail))
        assertEquals(
            NotificationParser.Direction.EXPENSE,
            NotificationParser.detectDirection(mail)
        )
        assertTrue(com.spentia.app.core.PaymentCapture.isPaypalMail("com.google.android.gm", "servicio@paypal.es"))
        assertFalse(com.spentia.app.core.PaymentCapture.isPaypalMail("com.google.android.gm", "Amazon.es"))
    }
}
