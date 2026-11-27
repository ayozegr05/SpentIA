package com.spentia.app.core

import android.content.Context
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.ExpenseEntity
import com.spentia.app.data.parser.NotificationParser

/**
 * Pipeline compartida de captura de pagos:
 * texto de notificación -> regla de comercio -> parser de importe -> Room.
 *
 * La usan tanto el NotificationListenerService (notificaciones reales)
 * como el simulador (modo test sin permiso de notificaciones).
 */
object PaymentCapture {

    suspend fun process(
        context: Context,
        packageName: String,
        title: String?,
        text: String?
    ): Boolean {
        val content = listOfNotNull(title, text).joinToString(" ").trim()
        if (content.isBlank()) return false

        val db = SpentIADatabase.get(context)
        val rule = db.merchantRuleDao().getEnabled()
            .firstOrNull { content.contains(it.keyword, ignoreCase = true) }
            ?: return false

        val amountCents = NotificationParser.extractAmountCents(content) ?: return false

        db.expenseDao().insert(
            ExpenseEntity(
                amountCents = amountCents,
                merchant = rule.merchantName,
                categoryId = rule.categoryId,
                sourcePackage = packageName,
                rawText = content
            )
        )
        return true
    }
}
