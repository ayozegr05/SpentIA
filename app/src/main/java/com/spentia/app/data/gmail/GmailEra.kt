package com.spentia.app.data.gmail

import android.content.Context

/**
 * GMAIL-01c §4.5.1 (audit): durable fact "the Gmail API channel was
 * once active on this device". Distinct from the connection state
 * itself: disconnecting never erases history. The flag is sticky —
 * once true it is never cleared locally, and a restore can only set
 * it, never unset it (a v1–v7 file knows nothing of Gmail, but the
 * mail history of THIS device physically happened; the safe failure
 * mode is review mode, lifted only by explicit user consent).
 *
 * Non-sensitive mode metadata — exported in backup v8.
 */
object GmailEra {

    private const val PREFS = "gmail_connection"

    fun wasEverConnected(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(GmailConnectionManager.KEY_API_ERA, false)

    /** Restore path: sticky-OR — the file can only ADD the fact. */
    fun restore(context: Context, fileSaysEra: Boolean?) {
        if (fileSaysEra != true) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(GmailConnectionManager.KEY_API_ERA, true).apply()
    }
}
