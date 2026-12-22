package com.smartess.widget

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import java.util.concurrent.Executors

/**
 * Системний JobService, який:
 * 1) Автоматично будить віджет при відновленні інтернету (NET_CAPABILITY_VALIDATED);
 * 2) Виконує регулярне фонове оновлення кожні 5 хвилин (через ланцюжок one-shot JobInfo + AlarmManager).
 */
class NetworkRestoreJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        SmartEssWidgetProvider.ensureNetworkMonitorRegistered(appCtx)

        // Якщо це фоновий 5/15-хвилинний тік, а екран телефона ВИМКНЕНИЙ — не будимо лаунчер і не витрачаємо батарею!
        val isWaitInternetJob = params?.jobId == JOB_ID_WAIT_FOR_INTERNET
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (!isWaitInternetJob && pm != null && !pm.isInteractive) {
            scheduleFiveMinuteSync(appCtx)
            if (params != null) {
                jobFinished(params, false)
            }
            return false
        }

        jobExecutor.execute {
            try {
                var status = StatusRepository.fetchStatus(appCtx, forceRefresh = false)
                if (status.isNetworkDisconnected) {
                    try {
                        Thread.sleep(2500L)
                    } catch (_: InterruptedException) {
                    }
                    status = StatusRepository.fetchStatus(appCtx, forceRefresh = false)
                }

                SmartEssWidgetProvider.renderStatusToWidgets(appCtx, status)

                if (status.isNetworkDisconnected) {
                    scheduleWhenOnline(appCtx, minLatencyMs = 15_000L)
                } else {
                    scheduleFiveMinuteSync(appCtx)
                }
            } finally {
                if (params != null) {
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        return true
    }

    companion object {
        private const val JOB_ID_WAIT_FOR_INTERNET = 4101
        private const val JOB_ID_PERIODIC_REFRESH = 4102
        private const val JOB_ID_FIVE_MIN_SYNC = 4103
        const val FIVE_MINUTES_MS = 5 * 60 * 1000L

        private val jobExecutor = Executors.newSingleThreadExecutor()

        fun scheduleWhenOnline(context: Context, minLatencyMs: Long = 0L) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                if (SmartEssWidgetProvider.getActiveWidgetIds(context).isEmpty()) return

                val component = ComponentName(context, NetworkRestoreJobService::class.java)
                val builder = JobInfo.Builder(JOB_ID_WAIT_FOR_INTERNET, component)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val netRequest = NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        .build()
                    builder.setRequiredNetwork(netRequest)
                } else {
                    builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                }

                if (minLatencyMs > 0L) {
                    builder.setMinimumLatency(minLatencyMs)
                }

                scheduler.schedule(builder.build())
            } catch (_: Exception) {
            }
        }

        fun cancelWaitJob(context: Context) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                scheduler.cancel(JOB_ID_WAIT_FOR_INTERNET)
            } catch (_: Exception) {
            }
        }

        /**
         * Планує наступне оновлення рівно через 5 хвилин (one-shot JobInfo не має 15-хвилинного ліміту setPeriodic).
         */
        fun scheduleFiveMinuteSync(context: Context) {
            try {
                if (SmartEssWidgetProvider.getActiveWidgetIds(context).isEmpty()) return
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                val component = ComponentName(context, NetworkRestoreJobService::class.java)
                val fiveMinJob = JobInfo.Builder(JOB_ID_FIVE_MIN_SYNC, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(FIVE_MINUTES_MS)
                    .setOverrideDeadline(FIVE_MINUTES_MS + 60_000L)
                    .build()
                scheduler.schedule(fiveMinJob)
            } catch (_: Exception) {
            }
        }

        fun ensurePeriodicSyncScheduled(context: Context) {
            scheduleFiveMinuteSync(context)
            SmartEssWidgetProvider.scheduleFiveMinuteAlarm(context)
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                val alreadyScheduled = scheduler.allPendingJobs.any { it.id == JOB_ID_PERIODIC_REFRESH }
                if (alreadyScheduled) return

                val component = ComponentName(context, NetworkRestoreJobService::class.java)
                val periodicJob = JobInfo.Builder(JOB_ID_PERIODIC_REFRESH, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15 * 60 * 1000L) // Резервний страхувальний інтервал після перезавантаження
                    .setPersisted(true)
                    .build()
                scheduler.schedule(periodicJob)
            } catch (_: Exception) {
            }
        }
    }
}
