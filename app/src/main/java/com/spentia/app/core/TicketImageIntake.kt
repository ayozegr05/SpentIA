package com.spentia.app.core

import android.content.Intent
import android.net.Uri
import android.os.Build

/**
 * Extrae las URIs de imagen de un intent ACTION_SEND/ACTION_SEND_MULTIPLE.
 * Solo lee los extras del intent (referencias); nunca abre, consulta ni
 * copia el contenido del URI.
 */
fun sharedImageUris(intent: Intent): List<Uri> {
    if (intent.type?.startsWith("image/") != true) return emptyList()
    return when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        )
        Intent.ACTION_SEND_MULTIPLE ->
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }.orEmpty()
        else -> emptyList()
    }
}


/**
 * Cola de imágenes pendientes de análisis (multi-galería / multi-share).
 * Siempre procesa — la ruta (local/nube) se decide por elemento según
 * el consentimiento vigente; revocarlo la vacía desde el caller.
 */
class ScanQueue {
    var remaining = emptyList<Pair<Uri, Uri>>()
        private set

    /** Devuelve el primer elemento a procesar y deja el resto encolado. */
    fun enqueue(items: List<Pair<Uri, Uri>>): Pair<Uri, Uri>? {
        if (items.isEmpty()) {
            remaining = emptyList()
            return null
        }
        remaining = items.drop(1)
        return items.first()
    }

    /** Siguiente elemento a procesar; null si la cola acabó. */
    fun advance(): Pair<Uri, Uri>? {
        val next = remaining.firstOrNull()
        remaining = remaining.drop(1)
        return next
    }

    fun clear() {
        remaining = emptyList()
    }
}
