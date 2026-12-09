package com.spentia.app.service

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.TileService
import androidx.core.service.quicksettings.PendingIntentActivityWrapper
import androidx.core.service.quicksettings.TileServiceCompat
import com.spentia.app.MainActivity

/**
 * Tile de ajustes rápidos: abre la app directamente en el diálogo de
 * añadir gasto (para Bizums y otros movimientos sin notificación).
 */
class AddExpenseTileService : TileService() {

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_ADD_EXPENSE
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        TileServiceCompat.startActivityAndCollapse(
            this,
            PendingIntentActivityWrapper(
                this, /* requestCode */ 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT, /* isMutable = */ false
            )
        )
    }
}
