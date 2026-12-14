package com.spentia.app.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.spentia.app.MainActivity
import com.spentia.app.R
import com.spentia.app.data.local.SpentIADatabase
import com.spentia.app.data.local.entity.InstallmentEntity
import com.spentia.app.widget.SpentIAWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Aviso de plazos no cobrados: si el día del cobro no llegó ningún cargo
 * que encaje, se pregunta "¿Se cobró el plazo 2/3 de X?" con
 * Sí / En 3 días / No, anular. Si se ignora, vuelve a preguntar al día
 * siguiente.
 */
object InstallmentReminders {

    private const val CHANNEL_ID = "spentia_installments"
    private const val WORK_NAME = "installment-reminders"
    private const val NOTIF_BASE = 50_000
    private const val DAY_MS = 86_400_000L

    const val ACTION_CONFIRM = "com.spentia.app.installment.CONFIRM"
    const val ACTION_SNOOZE = "com.spentia.app.installment.SNOOZE"
    const val ACTION_CANCEL = "com.spentia.app.installment.CANCEL"
    const val EXTRA_ID = "installment_id"
    const val EXTRA_PLAN = "installment_plan"
    const val EXTRA_NUMBER = "installment_number"
    const val EXTRA_DUE = "installment_due"

    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<Worker>(6, TimeUnit.HOURS).build()
        )
    }

    suspend fun checkDue(context: Context) {
        val db = SpentIADatabase.get(context)
        val now = System.currentTimeMillis()
        db.installmentDao().getPending()
            .filter { InstallmentPlans.isDue(it, now) }
            .forEach {
                notify(context, it)
                db.installmentDao().update(it.copy(remindAfter = now + DAY_MS))
            }
    }

    fun dismiss(context: Context, id: Long) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(NOTIF_BASE + id.toInt())
    }

    fun question(item: InstallmentEntity): String {
        val amount = String.format(Locale("es", "ES"), "%.2f €", item.amountCents / 100.0)
        val date = Instant.ofEpochMilli(item.dueDate).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("d MMM", Locale("es", "ES")))
        return "¿Se cobró el plazo ${item.number}/${item.total} de " +
            "${item.merchant ?: "PayPal"} ($amount, previsto el $date)?"
    }

    private fun notify(context: Context, item: InstallmentEntity) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Plazos pendientes", NotificationManager.IMPORTANCE_DEFAULT)
        )
        fun action(action: String, code: Int) = PendingIntent.getBroadcast(
            context,
            item.id.toInt() * 10 + code,
            Intent(context, ActionReceiver::class.java)
                .setAction(action)
                .putExtra(EXTRA_ID, item.id)
                .putExtra(EXTRA_PLAN, item.planId)
                .putExtra(EXTRA_NUMBER, item.number.toLong())
                .putExtra(EXTRA_DUE, item.dueDate),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openApp = PendingIntent.getActivity(
            context,
            NOTIF_BASE + item.id.toInt(),
            Intent(context, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = question(item)
        manager.notify(
            NOTIF_BASE + item.id.toInt(),
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Plazo pendiente")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .addAction(0, "Sí", action(ACTION_CONFIRM, 1))
                .addAction(0, "En 3 días", action(ACTION_SNOOZE, 2))
                .addAction(0, "No, anular", action(ACTION_CANCEL, 3))
                .build()
        )
    }

    /**
     * Executes an action only when the stored installment still matches
     * the identity captured when the notification was issued. After a
     * backup restore an old pending intent may reference an id now owned
     * by a DIFFERENT installment — identity (plan + number + dueDate)
     * must match or the action is ignored. Missing extras (pre-BAK-01
     * notifications) never match: ignoring is safer than mutating the
     * wrong row.
     */
    internal suspend fun applyAction(
        db: SpentIADatabase,
        action: String,
        id: Long,
        plan: Long,
        number: Long,
        due: Long
    ): Boolean {
        val item = db.installmentDao().getById(id) ?: return false
        if (item.planId != plan || item.number.toLong() != number || item.dueDate != due) {
            return false
        }
        when (action) {
            ACTION_CONFIRM -> InstallmentPlans.confirm(db, item)
            ACTION_SNOOZE -> InstallmentPlans.snooze(db, item, 3)
            ACTION_CANCEL -> InstallmentPlans.cancel(db, item)
            else -> return false
        }
        return true
    }

    class Worker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result {
            checkDue(applicationContext)
            return Result.success()
        }
    }

    class ActionReceiver : BroadcastReceiver() {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(EXTRA_ID, -1L)
            if (id < 0) return
            dismiss(context, id)
            val plan = intent.getLongExtra(EXTRA_PLAN, -1L)
            val number = intent.getLongExtra(EXTRA_NUMBER, -1L)
            val due = intent.getLongExtra(EXTRA_DUE, -1L)
            val pending = goAsync()
            scope.launch {
                try {
                    val db = SpentIADatabase.get(context)
                    if (applyAction(db, intent.action ?: "", id, plan, number, due)) {
                        SpentIAWidget.updateAll(context)
                    }
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
