package com.spentia.app.ui.components

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import androidx.compose.ui.graphics.Color
import com.spentia.app.core.CaptureNotifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * NOTIF-01: tres interruptores distintos — acceso de escucha (captura),
 * permiso/interruptor general de publicación y canal de movimientos.
 * El banner rojo solo depende del primero; el ámbar de los otros dos.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33]) // POST_NOTIFICATIONS existe desde API 33
class PublishBlockTest {

    private lateinit var context: Context
    private lateinit var manager: NotificationManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
    }

    // ---------- Decisión pura ----------

    @Test
    fun `app notifications disabled blocks publishing`() {
        assertEquals(
            PublishBlock.APP_DISABLED,
            publishBlockOf(false, NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    @Test
    fun `app disabled takes precedence over blocked channel`() {
        assertEquals(
            PublishBlock.APP_DISABLED,
            publishBlockOf(false, NotificationManager.IMPORTANCE_NONE)
        )
    }

    @Test
    fun `enabled app with silenced channel is channel blocked`() {
        assertEquals(
            PublishBlock.CHANNEL_BLOCKED,
            publishBlockOf(true, NotificationManager.IMPORTANCE_NONE)
        )
    }

    @Test
    fun `enabled app with audible channel publishes`() {
        assertNull(
            publishBlockOf(true, NotificationManager.IMPORTANCE_DEFAULT)
        )
        assertNull(
            publishBlockOf(true, NotificationManager.IMPORTANCE_HIGH)
        )
    }

    @Test
    fun `missing channel is not a block`() {
        // El canal se crea en el primer aviso; su ausencia no bloquea.
        assertNull(publishBlockOf(true, null))
    }

    // ---------- Lectura real contra NotificationManager ----------

    @Test
    fun `denied post permission reads as app disabled`() {
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(PublishBlock.APP_DISABLED, publishBlockedReason(context))
    }

    @Test
    fun `channel set to none reads as channel blocked`() {
        manager.createNotificationChannel(
            NotificationChannel(
                CaptureNotifier.CHANNEL_ID, "Movimientos capturados",
                NotificationManager.IMPORTANCE_NONE
            )
        )
        assertEquals(PublishBlock.CHANNEL_BLOCKED, publishBlockedReason(context))
    }

    @Test
    fun `enabled app with default channel reads clear`() {
        manager.createNotificationChannel(
            NotificationChannel(
                CaptureNotifier.CHANNEL_ID, "Movimientos capturados",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        assertNull(publishBlockedReason(context))
    }

    @Test
    fun `no channel created yet reads clear`() {
        assertNull(publishBlockedReason(context))
    }

    // ---------- Ajuste que resuelve cada bloqueo ----------

    @Test
    fun `app disabled opens app notification settings`() {
        val intent = publishSettingsIntent(context, PublishBlock.APP_DISABLED)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(
            context.packageName,
            intent.getStringExtra(Settings.EXTRA_APP_PACKAGE)
        )
    }

    @Test
    fun `channel blocked opens channel notification settings`() {
        val intent = publishSettingsIntent(context, PublishBlock.CHANNEL_BLOCKED)
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(
            context.packageName,
            intent.getStringExtra(Settings.EXTRA_APP_PACKAGE)
        )
        assertEquals(
            CaptureNotifier.CHANNEL_ID,
            intent.getStringExtra(Settings.EXTRA_CHANNEL_ID)
        )
    }

    // ---------- Interruptor de escucha (banner rojo, sin cambios) ----------

    @Test
    fun `listener access off makes the red banner show`() {
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners", "com.otra.app"
        )
        assertFalse(isNotificationListenerEnabled(context))
    }

    @Test
    fun `listener access on clears the red banner`() {
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "com.otra.app:${context.packageName}"
        )
        assertTrue(isNotificationListenerEnabled(context))
    }

    @Test
    fun `listener enabled does not lift a publish block`() {
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners", context.packageName
        )
        shadowOf(manager).setNotificationsEnabled(false)
        assertTrue(isNotificationListenerEnabled(context))
        assertEquals(PublishBlock.APP_DISABLED, publishBlockedReason(context))
    }

    // ---------- Textos según el bloqueo (mockup aprobado) ----------

    @Test
    fun `app disabled copy keeps the approved wording`() {
        val (title, body) = publishBannerCopy(PublishBlock.APP_DISABLED)
        assertEquals("Avisos de SpentIA desactivados", title)
        assertTrue(body.contains("siguen registrándose"))
        assertTrue(body.contains("recibir confirmaciones"))
    }

    @Test
    fun `channel blocked copy names the movements channel`() {
        val (title, body) = publishBannerCopy(PublishBlock.CHANNEL_BLOCKED)
        assertEquals("Avisos de movimientos desactivados", title)
        assertTrue(body.contains("siguen registrándose"))
        assertTrue(body.contains("canal de avisos"))
    }

    // ---------- Contraste WCAG de la paleta ámbar ----------

    private fun luminance(c: Color): Double {
        fun lin(v: Float): Double =
            if (v <= 0.03928f) v / 12.92
            else Math.pow((v + 0.055) / 1.055, 2.4)
        return 0.2126 * lin(c.red) + 0.7152 * lin(c.green) +
            0.0722 * lin(c.blue)
    }

    private fun contrast(fg: Color, bg: Color): Double {
        val hi = maxOf(luminance(fg), luminance(bg))
        val lo = minOf(luminance(fg), luminance(bg))
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun `amber title meets AA contrast in both themes`() {
        assertTrue(
            contrast(PublishAmber.lightText, PublishAmber.lightBg) >= 4.5
        )
        assertTrue(
            contrast(PublishAmber.darkText, PublishAmber.darkBg) >= 4.5
        )
    }

    @Test
    fun `amber description meets AA contrast in both themes`() {
        assertTrue(
            contrast(PublishAmber.lightDesc, PublishAmber.lightBg) >= 4.5
        )
        assertTrue(
            contrast(PublishAmber.darkDesc, PublishAmber.darkBg) >= 4.5
        )
    }

    @Test
    fun `amber action meets AA contrast in both themes`() {
        assertTrue(
            contrast(PublishAmber.lightAction, PublishAmber.lightBg) >= 4.5
        )
        assertTrue(
            contrast(PublishAmber.darkAction, PublishAmber.darkBg) >= 4.5
        )
    }

    @Test
    fun `amber border stays visible on its background`() {
        assertTrue(
            contrast(PublishAmber.lightBorder, PublishAmber.lightBg) >= 3.0
        )
        assertTrue(
            contrast(PublishAmber.darkBorder, PublishAmber.darkBg) >= 3.0
        )
    }
}
