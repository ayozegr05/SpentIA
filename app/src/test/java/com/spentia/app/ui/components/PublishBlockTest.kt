package com.spentia.app.ui.components

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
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
}
