package com.spentia.app.ui.components

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.spentia.app.core.CaptureNotifier
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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

/** Texto del banner según el bloqueo (NOTIF-01, mockup aprobado). */
fun publishBannerCopy(block: PublishBlock): Pair<String, String> =
    when (block) {
        PublishBlock.APP_DISABLED ->
            "Avisos de SpentIA desactivados" to
                "Tus gastos siguen registrándose. Activa los avisos " +
                "para recibir confirmaciones."
        PublishBlock.CHANNEL_BLOCKED ->
            "Avisos de movimientos desactivados" to
                "Tus gastos siguen registrándose. El canal de avisos " +
                "de movimientos está desactivado."
    }

/**
 * Paleta ámbar fija del banner (NOTIF-01): colores semánticos propios,
 * independientes de dynamicColor — solo cambia claro/oscuro. El ámbar
 * es un aviso, no un error: se mantiene distinto del rojo del banner
 * de escucha. Contrastes medidos sobre el fondo de cada tema (WCAG):
 * texto 14,3:1 claro / 10,7:1 oscuro; acción 6,6:1 / 7,6:1; borde
 * 3,2:1 / 7,6:1; descripción 7,2:1 / 8,9:1.
 */
internal object PublishAmber {
    val lightBg = Color(0xFFFFF8E1)
    val lightBorder = Color(0xFFC77800)
    val lightText = Color(0xFF4E342E)
    val lightDesc = Color(0xFF6D4C41)
    val lightAction = Color(0xFF7A5600)
    val darkBg = Color(0xFF3B2F00)
    val darkBorder = Color(0xFFFFB300)
    val darkText = Color(0xFFFFE0B2)
    val darkDesc = Color(0xFFE7CE9E)
    val darkAction = Color(0xFFFFB300)
}

@Composable
fun PublishBanner(context: Context, block: PublishBlock) {
    val dark = isSystemInDarkTheme()
    val bg = if (dark) PublishAmber.darkBg else PublishAmber.lightBg
    val border = if (dark) PublishAmber.darkBorder else PublishAmber.lightBorder
    val text = if (dark) PublishAmber.darkText else PublishAmber.lightText
    val desc = if (dark) PublishAmber.darkDesc else PublishAmber.lightDesc
    val action = if (dark) PublishAmber.darkAction else PublishAmber.lightAction
    val (title, body) = publishBannerCopy(block)
    Card(
        colors = CardDefaults.cardColors(containerColor = bg),
        border = BorderStroke(1.dp, border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Outlined.NotificationsOff,
                contentDescription = null,
                tint = action
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    color = text
                )
                Text(
                    body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = desc
                )
                TextButton(
                    onClick = {
                        context.startActivity(
                            publishSettingsIntent(context, block)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text("Activar avisos →", color = action)
                }
            }
        }
    }
}
