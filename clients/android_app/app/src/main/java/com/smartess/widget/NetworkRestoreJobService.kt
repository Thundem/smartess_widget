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
import java.util.concurrent.Executors

/**
 * Системний JobService, який будить віджет автоматично (навіть якщо лаунчер/MIUI вивантажив
 * процес додатка з пам'яті), щойно Android підтверджує появу реального доступу до інтернету.
 */
class NetworkRestoreJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        SmartEssWidgetProvider.ensureNetworkMonitorRegistered(appCtx)

        jobExecutor.execute {
            try {
                var status = StatusRepository.fetchStatus(appCtx, forceRefresh = false)
                if (status.isNetworkDisconnected) {
                    // Короткий повтор на випадок, якщо DNS або роутер щойно піднялися після Wi-Fi
                    try {
                        Thread.sleep(2500L)
                    } catch (_: InterruptedException) {
                    }
                    status = StatusRepository.fetchStatus(appCtx, forceRefresh = false)
                }

                SmartEssWidgetProvider.renderStatusToWidgets(appCtx, status)

                if (status.isNetworkDisconnected) {
                    // Якщо Wi-Fi підключився до роутера, але провайдер ще не дав інтернет —
                    // плануємо наступну автоперевірку із затримкою 15 с
                    scheduleWhenOnline(appCtx, minLatencyMs = 15_000L)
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
        // Якщо система перервала задачу до завершення — просимо перезапустити
        return true
    }

    companion object {
        private const val JOB_ID_WAIT_FOR_INTERNET = 4101
        private const val JOB_ID_PERIODIC_REFRESH = 4102
        private val jobExecutor = Executors.newSingleThreadExecutor()

        fun scheduleWhenOnline(context: Context, minLatencyMs: Long = 0L) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                if (SmartEssWidgetProvider.getActiveWidgetIds(context).isEmpty()) return

                val component = ComponentName(context, NetworkRestoreJobService::class.java)
                val builder = JobInfo.Builder(JOB_ID_WAIT_FOR_INTERNET, component)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    // Чекаємо саме перевіреного зовнішнього інтернету (NET_CAPABILITY_VALIDATED)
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

        fun ensurePeriodicSyncScheduled(context: Context) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                    ?: return
                val alreadyScheduled = scheduler.allPendingJobs.any { it.id == JOB_ID_PERIODIC_REFRESH }
                if (alreadyScheduled) return

                val component = ComponentName(context, NetworkRestoreJobService::class.java)
                val periodicJob = JobInfo.Builder(JOB_ID_PERIODIC_REFRESH, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15 * 60 * 1000L) // Мінімальний інтервал JobScheduler в Android (15 хв)
                    .setPersisted(true)
                    .build()
                scheduler.schedule(periodicJob)
            } catch (_: Exception) {
            }
        }
    }
}
