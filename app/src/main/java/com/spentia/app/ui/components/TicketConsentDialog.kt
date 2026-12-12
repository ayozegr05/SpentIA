package com.spentia.app.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/**
 * Aviso de consentimiento del escáner de tickets. Se muestra la
 * primera vez que se intenta escanear o compartir una imagen, y al
 * activar el ajuste: el consentimiento solo se guarda si la persona
 * acepta aquí.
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
                "Para leer el ticket automáticamente, SpentIA envía la " +
                    "imagen a Google Gemini. La imagen puede contener " +
                    "datos personales o financieros (comercio, importe, " +
                    "tarjeta).\n\nSi aceptas, el escáner quedará activado " +
                    "y podrás desactivarlo cuando quieras en Ajustes. Si " +
                    "prefieres no enviarla, siempre puedes añadir el " +
                    "gasto a mano."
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
