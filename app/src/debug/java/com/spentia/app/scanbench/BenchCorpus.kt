package com.spentia.app.scanbench

import java.time.LocalDate

object BenchCorpus {

    fun cases(today: LocalDate = LocalDate.now()): List<BenchCase> = listOf(
        BenchCase(
            "supermercado_estandar",
            """
            SUPERMERCADO LUNA S.A.
            C/ MAYOR 12, MADRID
            LECHE ENTERA 1L      1,20
            PAN BARRA            0,95
            POLLO ASADO          5,50
            SUBTOTAL            38,55
            IVA 10%              4,65
            TOTAL               43,20 €
            TARJETA **** 4532
            12/03/2025   18:45
            GRACIAS POR SU VISITA
            """.trimIndent(),
            ExpectedFields(
                merchant = "SUPERMERCADO LUNA S.A.",
                totalCents = 4320, currency = "EUR",
                date = "2025-03-12", time = "18:45",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "fecha_dos_cifras",
            """
            CAFETERIA SOL
            2 CAFES              4,00
            TOTAL                4,00 €
            15/06/26  09:12
            """.trimIndent(),
            ExpectedFields(
                merchant = "CAFETERIA SOL",
                totalCents = 400, currency = "EUR",
                date = "2026-06-15", time = "09:12",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "sin_fecha",
            """
            KIOSCO PRENSA
            REVISTA              3,50
            TOTAL                3,50 €
            EFECTIVO
            """.trimIndent(),
            ExpectedFields(
                merchant = "KIOSCO PRENSA",
                totalCents = 350, currency = "EUR",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "ingreso_bizum",
            """
            MARIA PEREZ
            Bizum - Has recibido 25,00 EUR
            Concepto: cena
            """.trimIndent(),
            ExpectedFields(
                merchant = "MARIA PEREZ",
                totalCents = 2500, currency = "EUR",
                payMethod = "bizum", direction = "INCOME",
                installment = false
            )
        ),
        BenchCase(
            "paypal_plazos",
            """
            TIENDA ONLINE ROJA
            PayPal Checkout
            Paga en 3 plazos de 50,00 €
            TOTAL               150,00 €
            """.trimIndent(),
            ExpectedFields(
                merchant = "TIENDA ONLINE ROJA",
                totalCents = 15000, currency = "EUR",
                payMethod = "paypal", direction = "EXPENSE",
                installment = true
            )
        ),
        BenchCase(
            "tarjeta_generica",
            """
            FERRETERIA EL TORNILLO
            TALADRO             59,90
            TOTAL               59,90 €
            VISA
            """.trimIndent(),
            ExpectedFields(
                merchant = "FERRETERIA EL TORNILLO",
                totalCents = 5990, currency = "EUR",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "multi_importe",
            """
            RESTAURANTE LA OLA
            MENU DIA            12,00
            MENU DIA            12,00
            BEBIDAS              6,00
            SUBTOTAL            30,00
            IVA 10%              3,30
            TOTAL               33,30 €
            """.trimIndent(),
            ExpectedFields(
                merchant = "RESTAURANTE LA OLA",
                totalCents = 3330, currency = "EUR",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "ruido_ocr",
            """
            PANA0ERIA MIGA
            CR0ISSANT            1,50
            T0TAL               43,2O €
            """.trimIndent(),
            ExpectedFields(
                merchant = "PANA0ERIA MIGA",
                totalCents = 4320, currency = "EUR",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "merchant_con_numeros",
            """
            TALLER 2000 AUTO S.L.
            REVISION            89,00
            TOTAL               89,00 €
            03/01/2026
            """.trimIndent(),
            ExpectedFields(
                merchant = "TALLER 2000 AUTO",
                totalCents = 8900, currency = "EUR",
                date = "2026-01-03",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "dolar",
            """
            TECH STORE MIAMI INC
            USB CABLE
            TOTAL USD 19.99
            11/20/2026
            """.trimIndent(),
            ExpectedFields(
                merchant = "TECH STORE MIAMI INC",
                totalCents = 1999, currency = "USD",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "fecha_sin_ano",
            """
            PANADERIA NORTE
            BARRA                1,10
            TOTAL                1,10 €
            12/03
            """.trimIndent(),
            ExpectedFields(
                merchant = "PANADERIA NORTE",
                totalCents = 110, currency = "EUR",
                date = "${today.year}-03-12",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "total_ilegible",
            """
            FLORISTERIA VERDE
            RAMO SURTIDO
            GRACIAS
            """.trimIndent(),
            ExpectedFields(
                merchant = "FLORISTERIA VERDE",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "comprobante_textual",
            """
            EPIC GAMES
            Has gastado 3,08 €
            29 nov · 1:18
            Comercio Epic Games
            Total 3,08 €
            """.trimIndent(),
            ExpectedFields(
                merchant = "Epic Games",
                totalCents = 308, currency = "EUR",
                date = "${today.year}-11-29", time = "01:18",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "hora_sin_fecha",
            """
            TALLER RAPIDO
            REVISION            89,00
            TOTAL               89,00 €
            8:18
            """.trimIndent(),
            ExpectedFields(
                merchant = "TALLER RAPIDO",
                totalCents = 8900, currency = "EUR",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "fecha_larga_es",
            """
            MUEBLES RIVERA
            SILLA                60,00
            TOTAL                60,00 €
            29 de noviembre de 2025 13:05
            """.trimIndent(),
            ExpectedFields(
                merchant = "MUEBLES RIVERA",
                totalCents = 6000, currency = "EUR",
                date = "2025-11-29", time = "13:05",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "fecha_iso",
            """
            LIBRERIA CENTRO
            LIBRO               20,00
            TOTAL               20,00 €
            2026-11-05 10:15
            """.trimIndent(),
            ExpectedFields(
                merchant = "LIBRERIA CENTRO",
                totalCents = 2000, currency = "EUR",
                date = "2026-11-05", time = "10:15",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "caducidad_tarjeta",
            """
            TALLER CENTRO
            CAMBIO ACEITE        45,00
            TOTAL                45,00 €
            TARJETA **** 1234 CADUCA 11/12
            05/11/2026 12:30
            """.trimIndent(),
            ExpectedFields(
                merchant = "TALLER CENTRO",
                totalCents = 4500, currency = "EUR",
                date = "2026-11-05", time = "12:30",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "total_a_pagar_vs_cambio",
            """
            BAR EL PUERTO
            CONSUMICIONES        21,50
            TOTAL A PAGAR        21,50 €
            ENTREGADO            50,00
            CAMBIO               28,50
            """.trimIndent(),
            ExpectedFields(
                merchant = "BAR EL PUERTO",
                totalCents = 2150, currency = "EUR",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "importe_recibido_no_total",
            """
            ESTANCO SUR
            TABACO               21,50
            TOTAL                21,50 €
            IMPORTE RECIBIDO     50,00
            CAMBIO               28,50
            """.trimIndent(),
            ExpectedFields(
                merchant = "ESTANCO SUR",
                totalCents = 2150, currency = "EUR",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "hora_no_relacionada",
            """
            TALLER SOL
            08:18 APERTURA
            TOTAL                45,00 €
            05/11/2026 12:30
            """.trimIndent(),
            ExpectedFields(
                merchant = "TALLER SOL",
                totalCents = 4500, currency = "EUR",
                date = "2026-11-05", time = "12:30",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "sin_total_fiable",
            """
            VERDULERIA LA HUERTA
            TOMATES               3,40
            CEBOLLAS              2,10
            GRACIAS
            """.trimIndent(),
            ExpectedFields(
                merchant = "VERDULERIA LA HUERTA",
                direction = "EXPENSE", installment = false
            )
        ),
        BenchCase(
            "documento_insuficiente",
            """
            PUNTOS ACUMULADOS
            CONSULTE SU SALDO EN LA APP
            """.trimIndent(),
            // No real merchant/date/total evidence: the parser's first-line
            // heuristic will propose the header as merchant — scored
            // UNSUPPORTED honestly to document the heuristic's limit.
            ExpectedFields(installment = false)
        ),
        BenchCase(
            "tr_cargo_tarjeta",
            """
            PLENERGY
            −150,00 €
            Pago con tarjeta
            Visa •• 1234
            29 nov · 1:18
            Total 150,00 €
            """.trimIndent(),
            ExpectedFields(
                merchant = "PLENERGY",
                totalCents = 15000, currency = "EUR",
                date = "${today.year}-11-29", time = "01:18",
                payMethod = "tarjeta", direction = "EXPENSE",
                installment = false
            )
        ),
        BenchCase(
            "tr_bizum_recibido",
            """
            MARIA PEREZ
            Has recibido 25,00 €
            12 dic · 18:05
            Remitente Maria Perez
            Bizum
            """.trimIndent(),
            ExpectedFields(
                merchant = "Maria Perez",
                totalCents = 2500, currency = "EUR",
                date = "${today.year}-12-12", time = "18:05",
                payMethod = "bizum", direction = "INCOME",
                installment = false
            )
        ),
        BenchCase(
            "tr_saveback_excluido",
            """
            CAFETERIA NORTE
            Has gastado 4,50 €
            Pago con tarjeta
            Saveback +0,09 €
            Comercio Cafeteria Norte
            Total 4,50 €
            """.trimIndent(),
            ExpectedFields(
                merchant = "CAFETERIA NORTE",
                totalCents = 450, currency = "EUR",
                payMethod = "tarjeta", direction = "EXPENSE",
                installment = false
            )
        ),
        BenchCase(
            "categoria_match",
            """
            CAFETERIA OCIO
            CERVEZA              3,00
            TOTAL                3,00 €
            """.trimIndent(),
            ExpectedFields(
                merchant = "CAFETERIA OCIO",
                totalCents = 300, currency = "EUR",
                category = "Ocio",
                direction = "EXPENSE", installment = false
            ),
            categories = listOf("Ocio", "Alimentación", "Transporte")
        )
    )
}
