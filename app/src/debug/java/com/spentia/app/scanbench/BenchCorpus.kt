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
                merchant = "EPIC GAMES",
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
