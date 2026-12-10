package com.example.venuswidget

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

object Notifications {

    const val CHANNEL_ALERTS = "grid_alerts"
    const val CHANNEL_MONITOR = "monitor"
    const val ID_MONITOR = 1
    private const val ID_ALERT = 2

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Зникнення і поява мережі", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "Сповіщення, коли станція почала розряджатися або заряджатися" }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_MONITOR, "Стеження за станцією", NotificationManager.IMPORTANCE_MIN)
                .apply { description = "Постійне сповіщення, поки працює стеження" }
        )
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    fun monitor(context: Context, text: String): Notification =
        Notification.Builder(context, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_stat_bolt)
            .setContentTitle("Стежу за мережею")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openApp(context))
            .build()

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** Сповіщення про зміну стану мережі. */
    fun gridEvent(context: Context, event: GridEvent, schedule: ScheduleNow?) {
        if (!canPost(context)) return
        val s = event.status
        val title = when (event.to) {
            GridState.ABSENT -> "Зникла мережа"
            GridState.PRESENT -> "Мережа повернулась"
            GridState.UNKNOWN -> return
        }
        val lines = mutableListOf(s.note.replaceFirstChar { it.uppercase() })
        s.soc?.let { lines += "Заряд $it %" }
        scheduleLine(schedule, event.to)?.let { lines += it }
        val text = lines.joinToString(". ")

        val n = Notification.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_bolt)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
            .build()
        context.getSystemService(NotificationManager::class.java).notify(ID_ALERT, n)
    }

    /** Порівняння з графіком: планове це відключення чи ні. */
    private fun scheduleLine(now: ScheduleNow?, grid: GridState): String? {
        if (now == null) return null
        now.dayStatus?.let { return "Графік: $it" }
        val outage = now.outageNow ?: return null
        val next = now.nextChange?.let { StationWidget.time(it) }
        return when {
            grid == GridState.ABSENT && outage ->
                "За графіком відключення" + (next?.let { " до $it" } ?: "")
            grid == GridState.ABSENT ->
                "За графіком світло мало бути" + (next?.let { " до $it" } ?: "") + " (позапланово)"
            outage ->
                "За графіком відключення ще мало тривати" + (next?.let { " до $it" } ?: "")
            else ->
                "За графіком світло" + (next?.let { " до $it" } ?: "")
        }
    }
}
