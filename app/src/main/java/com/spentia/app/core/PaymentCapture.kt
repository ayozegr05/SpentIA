package com.spentia.app.core

import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.parser.NotificationParser

/**
 * Pipeline compartida de captura de pagos:
 * texto de notificación -> regla de comercio -> parser de importe -> Room.
 *
 * La usan tanto el NotificationListenerService (notificaciones reales)
 * como el simulador (modo test sin permiso de notificaciones).
 *
 * Devuelve el gasto insertado (o null si no se capturó) para que el
 * llamador pueda disparar efectos como las alertas de presupuesto.
 */
object PaymentCapture {

    suspend fun process(
        db: SpentIADatabase,
        packageName: String,
        title: String?,
        text: String?
    ): ExpenseEntity? {
        val content = listOfNotNull(title, text).joinToString(" ").trim()
        if (content.isBlank()) return null

        val parsed = NotificationParser.extractAmount(content) ?: return null

        // La regla sirve para categorizar/comercio conocido; sin regla el
        // gasto se captura igualmente como "sin categoría".
        val rule = db.merchantRuleDao().getEnabled()
            .firstOrNull { content.contains(it.keyword, ignoreCase = true) }

        val expense = ExpenseEntity(
            amountCents = parsed.cents,
            currency = parsed.currency,
            merchant = rule?.merchantName ?: extractMerchant(content),
            categoryId = rule?.categoryId,
            sourcePackage = packageName,
            rawText = content,
            type = NotificationParser.detectDirection(content).name
        )
        val id = db.expenseDao().insert(expense)
        return expense.copy(id = id)
    }

    /**
     * Heurística simple para sacar el comercio del texto cuando no hay
     * regla: "en MERCADONA", "at TESCO", "de GOMEZ ROSA".
     */
    private fun extractMerchant(content: String): String? =
        Regex(
            """(?:en|at|de|from)\s+([A-ZÁÉÍÓÚÑ][A-ZÁÉÍÓÚÑ0-9 .,&\-']{1,39})""",
            RegexOption.IGNORE_CASE
        ).find(content)
            ?.groupValues?.get(1)
            ?.trim()
            ?.take(40)
}
