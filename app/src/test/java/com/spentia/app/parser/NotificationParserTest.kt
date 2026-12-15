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

    // ---------- MON-01: tokens completos, nunca sufijos ----------

    @Test
    fun `moneda pegada al importe con separadores`() {
        // Antes: el patrón cogía un sufijo ("€1234,56" -> 123 €)
        assertEquals(
            ParsedAmount(123456, "EUR"),
            NotificationParser.extractAmount("Compra: €1234,56")
        )
        assertEquals(
            ParsedAmount(123456, "USD"),
            NotificationParser.extractAmount("You paid $1234.56")
        )
        assertEquals(
            ParsedAmount(123456, "USD"),
            NotificationParser.extractAmount("Charged 1,234.56 USD")
        )
    }

    @Test
    fun `separador de miles con espacio y NBSP`() {
        assertEquals(
            ParsedAmount(123456, "EUR"),
            NotificationParser.extractAmount("Pago de 1 234,56 €")
        )
        assertEquals(
            ParsedAmount(123456, "EUR"),
            NotificationParser.extractAmount("Pago de 1 234,56 €")
        )
        assertEquals(
            ParsedAmount(123456, "EUR"),
            NotificationParser.extractAmount("Pago de 1 234,56 €")
        )
    }

    @Test
    fun `token fuera de rango no se reinterpreta como sufijo`() {
        // Antes: "€1.000.001,00" devolvía 1,00 € y "2.345.678,90 €" 678,90 €
        assertNull(NotificationParser.extractAmount("Pago de 1.000.001,00 €"))
        assertNull(NotificationParser.extractAmount("Pago de 2.345.678,90 €"))
        assertEquals(
            NotificationParser.Rejection.INVALID_TOKEN,
            NotificationParser.analyzeAmount("Pago de 1.000.001,00 €").rejection
        )
    }

    @Test
    fun `separador unico de tres digitos es ambiguo segun moneda`() {
        // EUR: punto = miles (preservado), coma = ambiguo
        assertEquals(123400L, NotificationParser.extractAmountCents("Has pagado 1.234 €"))
        assertNull(NotificationParser.extractAmount("Pago de 1,234 €"))
        assertNull(NotificationParser.extractAmount("Pago de 7,555 €"))
        // USD/GBP: coma = miles, punto = ambiguo
        assertEquals(
            ParsedAmount(123400, "USD"),
            NotificationParser.extractAmount("You paid 1,234 USD")
        )
        assertEquals(
            ParsedAmount(755500, "GBP"),
            NotificationParser.extractAmount("Charged 7,555 £")
        )
        assertNull(NotificationParser.extractAmount("You paid 1.234 USD"))
        assertEquals(
            NotificationParser.Rejection.AMBIGUOUS,
            NotificationParser.analyzeAmount("Pago de 7,555 €").rejection
        )
    }

    @Test
    fun `varios importes monetarios distintos son ambiguos`() {
        // Sin evidencia de cuál es el cargo real -> no se elige.
        val r = NotificationParser.analyzeAmount(
            "Pagaste en 3 plazos de 5,00 € total 15,00 €"
        )
        assertNull(r.amount)
        assertEquals(NotificationParser.Rejection.AMBIGUOUS, r.rejection)
    }

    @Test
    fun `mismo importe repetido no es ambiguo`() {
        assertEquals(
            ParsedAmount(500, "EUR"),
            NotificationParser.extractAmount("Cargo de 5,00 €. Importe: 5,00 €")
        )
    }

    @Test
    fun `saldo en la misma linea no es el cargo`() {
        assertEquals(
            ParsedAmount(1250, "EUR"),
            NotificationParser.extractAmount(
                "Has pagado 12,50 € en REPSOL\nSaldo disponible: 800,00 €"
            )
        )
    }

    @Test
    fun `alias de moneda no casan dentro de palabras`() {
        // "USDT", "EURONET" o "eurobonus" no son moneda
        assertNull(NotificationParser.extractAmount("Swap de 100 USDT"))
        assertNull(NotificationParser.extractAmount("Puntos: 500 EURONET"))
        // y el símbolo/alias correcto sí
        assertEquals(
            ParsedAmount(5000, "USD"),
            NotificationParser.extractAmount("Recibiste 50 US$")
        )
    }

    @Test
    fun `importe sin pista de moneda adyacente no se captura`() {
        assertNull(NotificationParser.extractAmount("El total es 1234,56"))
    }

    // ---------- Auditoría MON-01 ronda 2 ----------

    @Test
    fun `saldo nunca se promueve cuando el importe primario es invalido`() {
        // El importe real está fuera de rango; el saldo es informativo
        // y no puede convertirse en la transacción.
        val r = NotificationParser.analyzeAmount(
            "Has pagado 1.000.001,00 €\nSaldo: 8,22 €"
        )
        assertNull(r.amount)
        assertEquals(NotificationParser.Rejection.INVALID_TOKEN, r.rejection)
    }

    @Test
    fun `equivalente en parentesis no sustituye a un primario ambiguo`() {
        val r = NotificationParser.analyzeAmount("Has pagado 1,234 € (12 USD)")
        assertNull(r.amount)
        assertEquals(NotificationParser.Rejection.AMBIGUOUS, r.rejection)
    }

    @Test
    fun `notificacion de solo saldo no produce importe`() {
        val r = NotificationParser.analyzeAmount("Saldo de tu tarjeta: 500 €")
        assertNull(r.amount)
        assertEquals(NotificationParser.Rejection.NONE_FOUND, r.rejection)
    }

    @Test
    fun `revolut con equivalente y saldo sigue capturando el primario`() {
        val t = "Has pagado 6,75 € (7,29 US$) en YouTube\n" +
            "Saldo del Pocket EUR: 8,22 €"
        assertEquals(ParsedAmount(675, "EUR"), NotificationParser.extractAmount(t))
    }

    @Test
    fun `espacio fino U+2009 agrupa miles en ambas posiciones`() {
        assertEquals(
            ParsedAmount(123456, "EUR"),
            NotificationParser.extractAmount("Pago: €1 234,56")
        )
        assertEquals(
            ParsedAmount(123456, "EUR"),
            NotificationParser.extractAmount("Pago de 1 234,56 €")
        )
    }

    @Test
    fun `apostrofo de miles no se acepta ni produce sufijo`() {
        // "1'234,56" se reconoce como token monetario completo y
        // MoneyParser lo rechaza: nunca "1" ni "234,56", y ahora el
        // candidato inválido queda registrado como INVALID_TOKEN en vez
        // de desaparecer silenciosamente en la tokenización.
        val r = NotificationParser.analyzeAmount("Pago de 1'234,56 €")
        assertNull(r.amount)
        assertEquals(
            NotificationParser.Rejection.INVALID_TOKEN, r.rejection
        )
    }

    @Test
    fun `prefijos de dolar no soportados no son USD`() {
        assertEquals(
            ParsedAmount(3000, "USD"),
            NotificationParser.extractAmount("You paid $30,00")
        )
        assertEquals(
            ParsedAmount(3000, "USD"),
            NotificationParser.extractAmount("You paid US$30,00")
        )
        assertNull(NotificationParser.extractAmount("You paid CAD$30,00"))
        assertNull(NotificationParser.extractAmount("You paid A$30,00"))
        assertNull(NotificationParser.extractAmount("You paid HK$30,00"))
    }

    @Test
    fun `limite sobre el importe completo con decimales`() {
        assertEquals(
            ParsedAmount(100000000, "EUR"),
            NotificationParser.extractAmount("Pago de 1.000.000,00 €")
        )
        assertNull(NotificationParser.extractAmount("Pago de 1.000.000,01 €"))
    }

    // ---------- Disputa de auditoría: verificación empírica ----------

    @Test
    fun `apostrofo tras prefijo de moneda no produce prefijo menor`() {
        // "€12'345,67" nunca se lee como 1 EUR (el backtracking del
        // token retrocedía a "1" antes de la frontera de dígitos).
        assertNull(NotificationParser.extractAmount("Pago €12'345,67"))
        assertNull(NotificationParser.extractAmount("Pago €123’456,78"))
    }

    @Test
    fun `tabulador agrupa miles en ambas posiciones`() {
        assertEquals(
            ParsedAmount(123456, "EUR"),
            NotificationParser.extractAmount("Pago €1	234,56")
        )
        assertEquals(
            ParsedAmount(123456, "EUR"),
            NotificationParser.extractAmount("Pago 1	234,56 €")
        )
    }

    @Test
    fun `primario ambiguo invalida aunque haya secundario valido`() {
        // "1,234 €" ambiguo + "2,00 €" válido: no se captura la comisión
        val r = NotificationParser.analyzeAmount(
            "Has pagado 1,234 € Comisión: 2,00 €"
        )
        assertNull(r.amount)
        assertEquals(NotificationParser.Rejection.AMBIGUOUS, r.rejection)
    }

    @Test
    fun `primario fuera de rango invalida aunque haya secundario valido`() {
        val r = NotificationParser.analyzeAmount(
            "Has pagado 1.000.001,00 € Comisión: 2,00 €"
        )
        assertNull(r.amount)
        assertEquals(NotificationParser.Rejection.INVALID_TOKEN, r.rejection)
    }

    @Test
    fun `token informativo invalido no invalida al primario valido`() {
        // El equivalente entre paréntesis mal formado se ignora entero:
        // ni compite ni invalida (informativo, no primario).
        assertEquals(
            ParsedAmount(500, "EUR"),
            NotificationParser.extractAmount("Has pagado 5,00 € (xx 9.999.999,99 US$)")
        )
    }

    // ---------- Ronda 4: token malformado nunca desaparece ----------

    @Test
    fun `apostrofo en primario invalida aunque haya secundario valido`() {
        // El token malformado llega entero a MoneyParser -> INVALID_TOKEN;
        // la comisión válida NUNCA lo sustituye.
        val r1 = NotificationParser.analyzeAmount(
            "Has pagado €12'345,67 Comisión: 2,00 €"
        )
        assertNull(r1.amount)
        assertEquals(NotificationParser.Rejection.INVALID_TOKEN, r1.rejection)

        val r2 = NotificationParser.analyzeAmount(
            "Has pagado 12'345,67 € Comisión: 2,00 €"
        )
        assertNull(r2.amount)
        assertEquals(NotificationParser.Rejection.INVALID_TOKEN, r2.rejection)
    }

    @Test
    fun `apostrofo tipografico en primario tambien invalida`() {
        val r1 = NotificationParser.analyzeAmount(
            "Has pagado €12’345,67 Comisión: 2,00 €"
        )
        assertNull(r1.amount)
        assertEquals(NotificationParser.Rejection.INVALID_TOKEN, r1.rejection)

        val r2 = NotificationParser.analyzeAmount(
            "Has pagado 12’345,67 € Comisión: 2,00 €"
        )
        assertNull(r2.amount)
        assertEquals(NotificationParser.Rejection.INVALID_TOKEN, r2.rejection)
    }

    @Test
    fun `token malformado sin secundario se descarta nunca parcial`() {
        val r = NotificationParser.analyzeAmount("Pago €12'345,67 en TIENDA")
        assertNull(r.amount)
        assertEquals(NotificationParser.Rejection.INVALID_TOKEN, r.rejection)
        assertNull(NotificationParser.extractAmount("Pago €12'345,67 en TIENDA"))
        assertNull(NotificationParser.extractAmount("Pago 12'345,67 € en TIENDA"))
    }

    @Test
    fun `equivalente informativo malformado no invalida al primario`() {
        // "12'345,67 US$" entre paréntesis es informativo: se ignora
        // completo y el primario válido se captura.
        assertEquals(
            ParsedAmount(500, "EUR"),
            NotificationParser.extractAmount(
                "Has pagado 5,00 € (equiv 12'345,67 US$)"
            )
        )
    }

}
