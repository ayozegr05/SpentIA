package com.spentia.app.data.money

import com.spentia.app.data.money.MoneyParser.AmountStyle.EUROPEAN
import com.spentia.app.data.money.MoneyParser.AmountStyle.US
import com.spentia.app.data.money.MoneyParser.AmountStyle.UNSPECIFIED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Matriz de la política de separadores de MoneyParser:
 * formatos europeo/US, grupos con espacio/NBSP, ambigüedad de
 * separador único + cola de 3 dígitos, límites y malformaciones.
 */
class MoneyParserTest {

    private fun cents(raw: String, style: MoneyParser.AmountStyle = UNSPECIFIED) =
        (MoneyParser.parse(raw, style) as? MoneyParser.Result.Valid)?.cents

    private fun kind(raw: String, style: MoneyParser.AmountStyle = UNSPECIFIED) =
        MoneyParser.parse(raw, style)::class.simpleName

    // ---------- formatos válidos ----------

    @Test
    fun `decimales con coma o punto`() {
        assertEquals(123456L, cents("1234,56"))
        assertEquals(123456L, cents("1234.56"))
        assertEquals(750L, cents("7,5"))
        assertEquals(750L, cents("7.5"))
    }

    @Test
    fun `entero sin separador`() {
        assertEquals(700L, cents("7"))
        assertEquals(123400L, cents("1234"))
        assertEquals(0L, cents("0"))
    }

    @Test
    fun `miles y decimales europeos y US`() {
        assertEquals(123456L, cents("1.234,56", EUROPEAN))
        assertEquals(123456L, cents("1,234.56", US))
        // Cualquiera de las dos lecturas llega al mismo valor
        assertEquals(123456L, cents("1.234,56", UNSPECIFIED))
        assertEquals(123456L, cents("1,234.56", UNSPECIFIED))
    }

    @Test
    fun `miles con espacios y NBSP`() {
        assertEquals(123456L, cents("1 234,56"))
        assertEquals(123456L, cents("1 234,56"))
        assertEquals(123456L, cents("1 234,56"))
        assertEquals(12345600L, cents("123 456"))
        assertEquals(1234500L, cents("12 345"))
        // US también acepta grupos de espacio
        assertEquals(123456L, cents("1 234.56", US))
    }

    @Test
    fun `miles repetidos con mismo separador son inequivocos`() {
        assertEquals(12345600L, cents("123.456", EUROPEAN))
        assertEquals(12345600L, cents("123,456", US))
        // Sin estilo, un único separador + 3 dígitos es ambiguo
        assertEquals(MoneyParser.Result.Ambiguous, MoneyParser.parse("123.456"))
        // Separador repetido = miles inequívoco en cualquier estilo
        assertEquals(
            123456700L,
            (MoneyParser.parseLimitAmount("1,234,567") as MoneyParser.Result.Valid).cents
        )
        assertEquals(
            123456700L,
            (MoneyParser.parseLimitAmount("1.234.567") as MoneyParser.Result.Valid).cents
        )
        // Por encima del límite de captura -> OutOfRange, no truncado
        assertEquals(
            MoneyParser.Result.OutOfRange,
            MoneyParser.parse("1.234.567", EUROPEAN)
        )
    }

    @Test
    fun `un decimal se expande a centimos`() {
        assertEquals(50L, cents("0,5"))
        assertEquals(50L, cents("0.5"))
        assertEquals(999L, cents("9,99"))
    }

    // ---------- separador único + cola de 3 dígitos ----------

    @Test
    fun `EUR punto de miles es valido pero coma es ambigua`() {
        assertEquals(123400L, cents("1.234", EUROPEAN))
        assertEquals(755500L, cents("7.555", EUROPEAN))
        assertEquals(MoneyParser.Result.Ambiguous, MoneyParser.parse("1,234", EUROPEAN))
        assertEquals(MoneyParser.Result.Ambiguous, MoneyParser.parse("7,555", EUROPEAN))
    }

    @Test
    fun `USD coma de miles es valida pero punto es ambiguo`() {
        assertEquals(123400L, cents("1,234", US))
        assertEquals(755500L, cents("7,555", US))
        assertEquals(MoneyParser.Result.Ambiguous, MoneyParser.parse("1.234", US))
        assertEquals(MoneyParser.Result.Ambiguous, MoneyParser.parse("7.555", US))
    }

    @Test
    fun `entrada manual sin estilo rechaza las formas de tres digitos`() {
        assertEquals(MoneyParser.Result.Ambiguous, MoneyParser.parseTransactionAmount("1.234"))
        assertEquals(MoneyParser.Result.Ambiguous, MoneyParser.parseTransactionAmount("1,234"))
        assertEquals(MoneyParser.Result.Ambiguous, MoneyParser.parseTransactionAmount("7,555"))
    }

    // ---------- malformados ----------

    @Test
    fun `agrupacion malformada se rechaza`() {
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("1,23,456"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("1.234.56"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("12,34.56,78"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("1 2345"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("1 23"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("1234,"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("1,2345"))
    }

    @Test
    fun `precision excesiva y decimales raros se rechazan`() {
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("0,005"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("0.005"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("1,2345"))
        // Grupo con cero inicial nunca es miles
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("0,005", US))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("01,23"))
    }

    @Test
    fun `caracteres ajenos se rechazan`() {
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("abc"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("12a34"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("-5,00"))
        assertEquals(MoneyParser.Result.Invalid, MoneyParser.parse("5,00€"))
    }

    @Test
    fun `vacio es legitimo en campos opcionales`() {
        assertEquals(MoneyParser.Result.Empty, MoneyParser.parse(""))
        assertEquals(MoneyParser.Result.Empty, MoneyParser.parse("   "))
    }

    // ---------- limites ----------

    @Test
    fun `limite de captura de un millon de unidades`() {
        assertEquals(100_000_000L, cents("1.000.000,00", EUROPEAN))
        assertEquals(
            MoneyParser.Result.OutOfRange,
            MoneyParser.parse("1.000.001,00", EUROPEAN)
        )
        // El límite incluye los decimales: 1.000.000,01 ya se pasa
        assertEquals(
            MoneyParser.Result.OutOfRange,
            MoneyParser.parse("1.000.000,01", EUROPEAN)
        )
        assertEquals(
            MoneyParser.Result.OutOfRange,
            MoneyParser.parse("1,000,000.01", US)
        )
        assertEquals(
            MoneyParser.Result.OutOfRange,
            MoneyParser.parseTransactionAmount("1000001")
        )
        // Nunca se reinterpreta como sufijo menor
        assertEquals(
            MoneyParser.Result.OutOfRange,
            MoneyParser.parse("2.345.678,90", EUROPEAN)
        )
    }

    @Test
    fun `presupuestos y filtros no tienen limite de un millon`() {
        assertEquals(200_000_000L, (MoneyParser.parseLimitAmount("2000000")
                as MoneyParser.Result.Valid).cents)
        // pero sí el límite representable en Long
        assertEquals(
            MoneyParser.Result.OutOfRange,
            MoneyParser.parseLimitAmount("99999999999999999999")
        )
    }
}
