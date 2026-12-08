package com.spentia.app.data.repository

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * Registro de depuración: guarda las últimas notificaciones recibidas
 * de las apps de pago activadas, incluidas las que el parser no entiende,
 * para poder afinar formatos sobre casos reales.
 */
object NotificationLogger {

    private const val PREFS = "notif_log"
    private const val KEY = "entries"
    private const val MAX = 30

    data class Entry(
        val ts: Long,
        val pkg: String,
        val title: String?,
        val text: String?,
        val result: String? = null
    )

    fun log(context: Context, pkg: String, title: String?, text: String?): Long {
        val ts = System.currentTimeMillis()
        val entries = getAll(context).toMutableList()
        entries.add(0, Entry(ts, pkg, title, text))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, Gson().toJson(entries.take(MAX)))
            .apply()
        return ts
    }

    fun setResult(context: Context, ts: Long, result: String) {
        val entries = getAll(context).toMutableList()
        val idx = entries.indexOfFirst { it.ts == ts }
        if (idx < 0) return
        entries[idx] = entries[idx].copy(result = result)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, Gson().toJson(entries))
            .apply()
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY).apply()
    }
}
