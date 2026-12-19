package com.spentia.app.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/**
 * Aviso de consentimiento CLOUD del escáner de tickets. Se muestra la
 * primera vez que se intenta escanear o compartir una imagen, y al
 * activar el ajuste: el consentimiento solo se guarda si la persona
 * acepta aquí. Rechazar nunca bloquea el escáner — el ticket se lee
 * en el dispositivo, sin enviar nada.
 */
@Composable
fun TicketConsentDialog(
    onAccept: () -> Unit,
    onReject: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onReject,
        title = { Text("Escanear tickets con IA") },
        text = {
            Text(
                "Para leer el ticket con más precisión, SpentIA puede " +
                    "enviar la imagen a Google Gemini. La imagen puede " +
                    "contener datos personales o financieros (comercio, " +
                    "importe, tarjeta).\n\nSin enviar nada, SpentIA también " +
                    "puede leer el ticket aquí, en tu dispositivo.\n\nSi " +
                    "aceptas, el envío a Gemini quedará activado y podrás " +
                    "desactivarlo cuando quieras en Ajustes."
            )
        },
        confirmButton = {
            TextButton(onClick = onAccept) { Text("Aceptar") }
        },
        dismissButton = {
            TextButton(onClick = onReject) { Text("Ahora no") }
        }
    )
}
