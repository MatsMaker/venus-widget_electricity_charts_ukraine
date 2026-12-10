package com.example.venuswidget

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/** Опитує станцію у фоні та перемальовує віджети. */
class StatusWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val repo = StationRepository(applicationContext)
        repo.refreshSchedule(force = inputData.getBoolean(KEY_FORCE, false))
        // Якщо працює щохвилинне стеження, станцію вже опитує воно.
        if (!MonitorService.running) {
            val (_, event) = repo.refresh()
            val schedule = repo.schedule()?.let { Schedule.now(it) }
            event?.let { Notifications.gridEvent(applicationContext, it, schedule) }
        }
        StationWidget.updateAll(applicationContext)
        return Result.success()
    }

    companion object {
        private const val PERIODIC = "station_periodic"
        private const val NOW = "station_now"
        private const val KEY_FORCE = "force"

        private val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /** Опитування кожні 15 хвилин (найменший інтервал, який дозволяє Android). */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<StatusWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        }

        /** Разове опитування зараз (дотик до віджета). */
        fun refreshNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<StatusWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_FORCE to true))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, request)
        }
    }
}
