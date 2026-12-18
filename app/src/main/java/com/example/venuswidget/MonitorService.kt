package com.example.venuswidget

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Постійне стеження: опитує станцію раз на 2 хв і сповіщає, коли вона почала
 * розряджатися (зникла мережа) або заряджатися (мережа повернулась).
 *
 * Поки станція не відповідає, паузи довшають (5, потім 10 хв): часте опитування
 * й пошуки, схоже, перезавантажували станцію, а після перезавантаження їй треба
 * дати спокійно піднятися.
 *
 * Таке часте опитування неможливе через WorkManager (мінімум 15 хв), тому це
 * foreground-сервіс із частковим wake lock: без нього в режимі сну телефон
 * «заморожує» таймери. Це коштує трохи заряду телефона.
 */
class MonitorService : Service() {

    companion object {
        private const val INTERVAL_MS = 2 * 60_000L
        /** Паузи після 1, 2 і більше невдалих опитувань поспіль. */
        private val BACKOFF_MS = longArrayOf(5 * 60_000L, 10 * 60_000L)
        private const val PREFS = "monitor"

        @Volatile
        var running = false
            private set

        fun isEnabled(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("enabled", enabled) }
            val intent = Intent(context, MonitorService::class.java)
            if (enabled) context.startForegroundService(intent) else context.stopService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notifications.createChannels(this)
        val notification = Notifications.monitor(this, "Запуск…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                Notifications.ID_MONITOR, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(Notifications.ID_MONITOR, notification)
        }

        if (job == null) {
            running = true
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VenusWidget:monitor")
                .apply { setReferenceCounted(false) }
            job = scope.launch { loop() }
        }
        return START_STICKY
    }

    private suspend fun loop() {
        val repo = StationRepository(applicationContext)
        var n = 0
        var failures = 0
        while (scope.isActive) {
            // Тримаємо процесор активним до наступного циклу; з таймаутом, щоб не «зависнути» назавжди.
            wakeLock?.acquire(BACKOFF_MS.last() + INTERVAL_MS)
            try {
                // Режим роботи питаємо рідше (~раз на 16 хв): це зайвий запит із паузою.
                val (status, event) = repo.refresh(withMode = n % 8 == 0)
                failures = if (status.online) 0 else failures + 1
                repo.refreshSchedule()
                val schedule = repo.schedule()?.let { Schedule.now(it) }
                event?.let { Notifications.gridEvent(applicationContext, it, schedule) }
                updateOngoing(status)
                StationWidget.updateAll(applicationContext)
            } catch (e: Exception) {
                failures++
                updateOngoingText("Помилка: ${e.message ?: e.javaClass.simpleName}")
            }
            n++
            delay(if (failures == 0) INTERVAL_MS else BACKOFF_MS[minOf(failures, BACKOFF_MS.size) - 1])
        }
    }

    private fun updateOngoing(s: StationStatus) {
        val parts = mutableListOf(if (s.online) s.grid.title else "Станція недоступна")
        s.soc?.let { parts += "заряд $it %" }
        parts += s.note
        updateOngoingText(parts.joinToString(" · "))
    }

    private fun updateOngoingText(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(Notifications.ID_MONITOR, Notifications.monitor(this, text))
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        job = null
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }
}
