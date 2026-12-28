package com.zekikoese

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * Erinnert kurz vor Beginn einer vorgemerkten Sendung per Benachrichtigung. Ist die App gerade
 * sichtbar, zeigt sie den Hinweis selbst (siehe MainViewModel.checkReminders).
 */
class ReminderWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val reminder = Reminder(
            channelKey = inputData.getString(KEY_CHANNEL) ?: return Result.success(),
            channelName = inputData.getString(KEY_NAME).orEmpty(),
            title = inputData.getString(KEY_TITLE).orEmpty(),
            startMs = inputData.getLong(KEY_START, 0L)
        )
        if (appVisible) return Result.success()
        // Zu spät ausgeführt (z. B. Gerät war aus): kein Hinweis auf eine längst laufende Sendung.
        if (System.currentTimeMillis() < reminder.startMs + EXPIRY_MS) notify(reminder)
        PlaylistRepository(applicationContext).updateReminders { list -> list.filter { it.id != reminder.id } }
        return Result.success()
    }

    private fun notify(reminder: Reminder) {
        val context = applicationContext
        if (needsPermission(context)) return
        val manager = NotificationManagerCompat.from(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Erinnerungen", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = PendingIntent.getActivity(
            context,
            reminder.id.hashCode(),
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_CHANNEL_KEY, reminder.channelKey),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(reminder.title)
            .setContentText("Um ${clockLabel(reminder.startMs)} auf ${reminder.channelName}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // Die Berechtigung kann zwischen Prüfung und Anzeige entzogen werden.
        try {
            manager.notify(reminder.id.hashCode(), notification)
        } catch (_: SecurityException) {
        }
    }

    companion object {
        const val EXTRA_CHANNEL_KEY = "channel_key"
        const val LEAD_MS = 2 * 60_000L
        const val EXPIRY_MS = 10 * 60_000L
        private const val CHANNEL_ID = "reminders"
        private const val KEY_CHANNEL = "channel"
        private const val KEY_NAME = "name"
        private const val KEY_TITLE = "title"
        private const val KEY_START = "start"

        /** true, solange die App im Vordergrund ist (von MainActivity gesetzt). */
        @Volatile
        var appVisible = false

        private fun workName(reminder: Reminder) = "reminder_${reminder.id}"

        fun needsPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED

        fun schedule(context: Context, reminder: Reminder) {
            val delay = (reminder.startMs - LEAD_MS - System.currentTimeMillis()).coerceAtLeast(0L)
            val request = OneTimeWorkRequestBuilder<ReminderWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        KEY_CHANNEL to reminder.channelKey,
                        KEY_NAME to reminder.channelName,
                        KEY_TITLE to reminder.title,
                        KEY_START to reminder.startMs
                    )
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(workName(reminder), ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context, reminder: Reminder) {
            WorkManager.getInstance(context).cancelUniqueWork(workName(reminder))
        }
    }
}
