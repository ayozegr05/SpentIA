package com.spentia.app.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/**
 * Aviso de consentimiento CLOUD del escáner de tickets. Se muestra
 * cuando el usuario pide expresamente la ruta nube ("Mejorar con IA"
 * en el diálogo de revisión) sin consentimiento previo, y al activar
 * el ajuste: el consentimiento solo se guarda si la persona acepta
 * aquí. La lectura en el dispositivo nunca lo necesita — nada sale
 * del teléfono sin esta aceptación.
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
