package com.spentia.app.ui.onboarding

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.spentia.app.service.PaymentNotificationListener
import com.spentia.app.ui.components.isNotificationListenerEnabled

/**
 * Primera ejecución: explica qué hace la app y guía al usuario para
 * activar el acceso a notificaciones, que es el permiso clave.
 */
@Composable
fun OnboardingScreen(onFinish: () -> Unit) {
    val context = LocalContext.current
    var listenerEnabled by remember {
        mutableStateOf(isNotificationListenerEnabled(context))
    }

    // Re-comprueba el permiso al volver de Ajustes
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                listenerEnabled = isNotificationListenerEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text("SpentIA", style = MaterialTheme.typography.displayMedium)
            Spacer(Modifier.height(8.dp))
            Text(
                "Tus gastos se registran solos",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(40.dp))

            FeatureRow(
                icon = Icons.Default.Notifications,
                title = "Captura automática",
                text = "Lee las notificaciones de tus apps de pago y registra cada gasto sin que escribas nada."
            )
            Spacer(Modifier.height(16.dp))
            FeatureRow(
                icon = Icons.Default.Category,
                title = "Categorías y presupuestos",
                text = "Organiza por categorías con reglas de comercio y controla tus límites mensuales."
            )
            Spacer(Modifier.height(16.dp))
            FeatureRow(
                icon = Icons.AutoMirrored.Filled.Chat,
                title = "Asistente IA",
                text = "Pregunta en lenguaje natural cuánto gastas y detecta patrones y suscripciones."
            )
            Spacer(Modifier.height(40.dp))

            if (listenerEnabled) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text("Acceso a notificaciones activado")
                }
                Spacer(Modifier.height(16.dp))
                Button(onClick = onFinish, modifier = Modifier.fillMaxWidth()) {
                    Text("Empezar")
                }
            } else {
                Text(
                    "Para funcionar, SpentIA necesita permiso para leer notificaciones. " +
                        "Tus datos nunca salen del móvil.",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { openListenerSettings(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Activar acceso a notificaciones")
                }
                TextButton(onClick = onFinish) {
                    Text("Configurar después")
                }
            }
        }
    }
}

@Composable
private fun FeatureRow(icon: ImageVector, title: String, text: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary
        )
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun openListenerSettings(context: Context) {
    // API 30+: pantalla de detalle de SpentIA directamente;
    // fallback: lista general de listeners
    if (Build.VERSION.SDK_INT >= 30) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                    putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(context, PaymentNotificationListener::class.java)
                            .flattenToString()
                    )
                }
            )
            return
        } catch (e: ActivityNotFoundException) {
            // Algunos fabricantes no implementan la pantalla de detalle
        }
    }
    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
}
