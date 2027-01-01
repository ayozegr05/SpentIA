package com.spentia.app.data.gmail

import android.content.Context

/**
 * GMAIL-01c §4.5.1: the explicit user decision to resume automatic
 * capture of Gmail notifications after an API era. Non-sensitive
 * mode metadata — never a credential — persisted in the connection
 * prefs and exported in backup v8 so the decision survives restart
 * and restore; review mode is the default while `mail_identities`
 * rows exist without it.
 */
object GmailNotifConsent {

    private const val PREFS = "gmail_connection"
    private const val KEY_NOTIF_RESUME = "notif_resume"

    fun isConsented(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIF_RESUME, false)

    fun setConsented(context: Context, consented: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_NOTIF_RESUME, consented).apply()
    }

    /** Restore path: the v8 metadata overwrites the local mode —
     *  a missing key (v1–v7 file) means no consent ever recorded. */
    fun restore(context: Context, consented: Boolean?) {
        setConsented(context, consented == true)
    }
}
