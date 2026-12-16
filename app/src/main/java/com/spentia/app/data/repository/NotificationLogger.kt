package com.spentia.app.data.repository

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

/**
 * Registro de depuración: guarda las últimas notificaciones recibidas
 * de las apps de pago activadas, incluidas las que el parser no entiende,
 * para poder afinar formatos sobre casos reales.
 *
 * Cada entrada lleva un [Entry.eventId] único (D14): las actualizaciones
 * de resultado correlacionan por id y no por timestamp, y todas las
 * lecturas-modificación-escritura van serializadas bajo [lock] con
 * commit síncrono — dos capturas concurrentes ya no se pisan.
 */
object NotificationLogger {

    private const val PREFS = "notif_log"
    private const val KEY = "entries"
    private const val MAX = 30

    private val lock = Any()

    data class Entry(
        val eventId: String = "",
        val ts: Long,
        val pkg: String,
        val title: String?,
        val text: String?,
        val result: String? = null
    )

    /** Devuelve el eventId para correlacionar el resultado posterior. */
    fun log(context: Context, pkg: String, title: String?, text: String?): String {
        val id = UUID.randomUUID().toString()
        synchronized(lock) {
            val entries = getAll(context).toMutableList()
            entries.add(0, Entry(id, System.currentTimeMillis(), pkg, title, text))
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, Gson().toJson(entries.take(MAX)))
                .commit()
        }
        return id
    }

    fun setResult(context: Context, eventId: String, result: String) {
        synchronized(lock) {
            val entries = getAll(context).toMutableList()
            val idx = entries.indexOfFirst { it.eventId == eventId }
            if (idx < 0) return
            entries[idx] = entries[idx].copy(result = result)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, Gson().toJson(entries))
                .commit()
        }
    }

    fun getAll(context: Context): List<Entry> {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return runCatching {
            Gson().fromJson<List<Entry>>(
                json,
                object : TypeToken<List<Entry>>() {}.type
            )
        }.getOrDefault(emptyList())
    }

    fun clear(context: Context) {
        synchronized(lock) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY).commit()
        }
    }
}
