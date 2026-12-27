package com.spentia.app.ui.components

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.spentia.app.core.CaptureNotifier
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

fun isNotificationListenerEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        "enabled_notification_listeners"
    ) ?: return false
    return enabled.contains(context.packageName)
}

@Composable
fun PermissionBanner(context: Context) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Acceso a notificaciones desactivado",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                "SpentIA necesita leer las notificaciones de tus apps de pago para registrar gastos automáticamente.",
                style = MaterialTheme.typography.bodyMedium
            )
            Button(
                onClick = {
                    context.startActivity(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            ) {
                Text("Conceder permiso")
            }
        }
    }
}

// ---------- Avisos propios de la app (captura intacta) ----------

/**
 * Por qué SpentIA no puede publicar sus propios avisos (NOTIF-01).
 * Tres interruptores distintos: el acceso de escucha (banner rojo,
 * [isNotificationListenerEnabled]) gobierna la CAPTURA; el permiso
 * POST_NOTIFICATIONS / interruptor general y el canal de movimientos
 * gobiernan solo la PUBLICACIÓN — sin ellos los gastos se siguen
 * registrando pero el aviso "Nuevo gasto…" se descarta en silencio.
 */
enum class PublishBlock { APP_DISABLED, CHANNEL_BLOCKED }

/** Decisión pura: qué impide publicar, en orden de prevalencia. */
fun publishBlockOf(
    notificationsEnabled: Boolean,
    channelImportance: Int?
): PublishBlock? = when {
    !notificationsEnabled -> PublishBlock.APP_DISABLED
    channelImportance == NotificationManager.IMPORTANCE_NONE ->
        PublishBlock.CHANNEL_BLOCKED
    else -> null
}

/**
 * Lectura real: areNotificationsEnabled cubre POST_NOTIFICATIONS
 * (API 33+) y el interruptor global de la app; el canal se chequea
 * por su importance. Un canal aún no creado (null) no cuenta como
 * bloqueado — se crea en el primer aviso.
 */
fun publishBlockedReason(context: Context): PublishBlock? {
    val manager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    return publishBlockOf(
        manager.areNotificationsEnabled(),
        manager.getNotificationChannel(CaptureNotifier.CHANNEL_ID)?.importance
    )
}

/** Ajuste que resuelve cada bloqueo: general de la app o del canal. */
fun publishSettingsIntent(context: Context, block: PublishBlock): Intent =
    when (block) {
        PublishBlock.APP_DISABLED ->
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        PublishBlock.CHANNEL_BLOCKED ->
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_CHANNEL_ID, CaptureNotifier.CHANNEL_ID)
    }.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

@Composable
fun PublishBanner(context: Context, block: PublishBlock) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "Avisos de SpentIA desactivados",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                "Tus gastos siguen registrándose. Activa los avisos " +
                    "para recibir confirmaciones.",
                style = MaterialTheme.typography.bodyMedium
            )
            Button(
                onClick = {
                    context.startActivity(
                        publishSettingsIntent(context, block)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            ) {
                Text("Activar avisos")
            }
        }
    }
}
