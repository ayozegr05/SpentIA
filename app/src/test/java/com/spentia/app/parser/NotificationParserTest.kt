package com.spentia.app.parser

import com.spentia.app.data.parser.NotificationParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
