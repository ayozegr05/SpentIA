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
 * Puerta de consentimiento para imágenes compartidas. Sin consentimiento
 * retiene únicamente las referencias en memoria — [import] (que es donde
 * se lee/copia el contenido) no se invoca jamás.
 */
class SharedImageGate(
    private val consent: () -> Boolean,
    private val grantConsent: () -> Unit,
    private val import: (List<Uri>) -> Unit
) {
    /** URIs a la espera del consentimiento: solo referencias en memoria. */
    var pendingConsent: List<Uri>? = null
        private set

    fun onSharedImages(sources: List<Uri>) {
        if (sources.isEmpty()) return
        if (!consent()) {
            pendingConsent = sources
            return
        }
        import(sources)
    }

    /**
     * Respuesta del aviso: aceptar PERSISTE el consentimiento antes de
     * importar (la cola de escaneo lo lee después; si quedara apagado
     * descartaría las imágenes importadas). Rechazar solo suelta las
     * referencias retenidas.
     */
    fun onConsentAnswer(accepted: Boolean) {
        val held = pendingConsent
        pendingConsent = null
        if (!accepted) return
        grantConsent()
        if (held != null) import(held)
    }
}

/**
 * Cola de imágenes pendientes de análisis (multi-galería / multi-share).
 * Sin consentimiento no encola ni devuelve elementos a procesar — la
 * revocación en mitad de la cola la vacía.
 */
class ScanQueue(private val consent: () -> Boolean) {
    var remaining = emptyList<Pair<Uri, Uri>>()
        private set

    /** Devuelve el primer elemento a procesar y deja el resto encolado. */
    fun enqueue(items: List<Pair<Uri, Uri>>): Pair<Uri, Uri>? {
        if (items.isEmpty() || !consent()) {
            remaining = emptyList()
            return null
        }
        remaining = items.drop(1)
        return items.first()
    }

    /** Siguiente elemento a procesar; null si la cola acabó o se revocó. */
    fun advance(): Pair<Uri, Uri>? {
        if (!consent()) {
            remaining = emptyList()
            return null
        }
        val next = remaining.firstOrNull()
        remaining = remaining.drop(1)
        return next
    }

    fun clear() {
        remaining = emptyList()
    }
}
