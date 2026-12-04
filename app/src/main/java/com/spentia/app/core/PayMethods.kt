package com.spentia.app.core

import com.spentia.app.data.local.entity.ExpenseEntity

/**
 * Medio de pago de un gasto, venga de donde venga (capturado, escaneado
 * o a mano): sirve para buscar y filtrar sin tocar la categoría.
 */
object PayMethods {

    const val BIZUM = "bizum"
    const val PAYPAL = "paypal"
    const val EFECTIVO = "efectivo"
    const val TARJETA = "tarjeta"

    /** (valor, etiqueta) en el orden de los chips del filtro. */
    val ALL = listOf(
        BIZUM to "Bizum",
        PAYPAL to "PayPal",
        EFECTIVO to "Efectivo",
        TARJETA to "Tarjeta"
    )

    private val CARD_APPS = setOf(
        "de.traderepublic.app",
        "com.google.android.apps.walletnfcrel",
        "com.samsung.android.spay"
    )

    fun of(e: ExpenseEntity): String? {
        val text = "${e.rawText.orEmpty()} ${e.note.orEmpty()}"
        return when {
            e.sourcePackage == BIZUM || text.contains("bizum", ignoreCase = true) -> BIZUM
            e.sourcePackage == PAYPAL || e.payMethod.equals("PayPal", ignoreCase = true) ||
                e.sourcePackage == "com.paypal.android.p2pmobile" -> PAYPAL
            e.sourcePackage == EFECTIVO -> EFECTIVO
            e.sourcePackage == TARJETA || e.sourcePackage in CARD_APPS -> TARJETA
            else -> null
        }
    }

    fun label(e: ExpenseEntity): String? = of(e)?.let { m -> ALL.first { it.first == m }.second }
}
