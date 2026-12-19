package com.smartess.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class SmartEssWidgetProvider : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        ensureNetworkMonitorRegistered(context)
        NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        ensureNetworkMonitorRegistered(context)
        NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
        refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync())
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        // Віджет змінили в розмірі: перемальовуємо його під новий розмір (пейджер або обидві сторінки разом)
        scheduler.execute {
            val data = latestRenderedStatus ?: StatusRepository.loadCachedStatus(context, markStale = false)
            if (data != null) {
                renderStatusToWidgets(context, data)
            }
            appWidgetManager.notifyAppWidgetViewDataChanged(appWidgetId, R.id.a0_w_19_pager_list)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        ensureNetworkMonitorRegistered(context)
        when (intent.action) {
            ACTION_REFRESH -> {
                refreshAllWidgetsAsync(
                    context,
                    forceRefresh = true,
                    showLoadingHint = true,
                    pendingResult = goAsync()
                )
                return
            }
            ACTION_PAGER_CLICK -> {
                when (intent.getStringExtra(EXTRA_CLICK_TARGET)) {
                    "settings" -> {
                        val settingsIntent = Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        context.startActivity(settingsIntent)
                    }
                    "flip" -> {
                        val wId = intent.getIntExtra(
                            AppWidgetManager.EXTRA_APPWIDGET_ID,
                            AppWidgetManager.INVALID_APPWIDGET_ID
                        )
                        val nextPage = intent.getIntExtra(EXTRA_NEXT_PAGE, 1)
                        if (wId != AppWidgetManager.INVALID_APPWIDGET_ID &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                        ) {
                            val rv = RemoteViews(context.packageName, R.layout.a0_widget_card)
                            rv.setScrollPosition(R.id.a0_w_19_pager_list, nextPage)
                            AppWidgetManager.getInstance(context).partiallyUpdateAppWidget(wId, rv)
                        }
                    }
                    else -> {
                        refreshAllWidgetsAsync(
                            context,
                            forceRefresh = true,
                            showLoadingHint = true,
                            pendingResult = goAsync()
                        )
                    }
                }
                return
            }
            ACTION_PIN_SUCCESS -> {
                notifyPinConfirmed()
                refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync())
                return
            }
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_BOOT_COMPLETED -> {
                // Миттєво відновлюємо вигляд віджета зі збереженими даними одразу після оновлення APK
                StatusRepository.loadCachedStatus(context, markStale = false)?.let { cached ->
                    renderStatusToWidgets(context, cached)
                }
                NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
                refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync())
                return
            }
        }
        super.onReceive(context, intent)
    }

    companion object {
        const val ACTION_REFRESH = "com.smartess.widget.ACTION_REFRESH"
        const val ACTION_PAGER_CLICK = "com.smartess.widget.ACTION_PAGER_CLICK"
        const val ACTION_PIN_SUCCESS = "com.smartess.widget.ACTION_PIN_SUCCESS"
        const val EXTRA_CLICK_TARGET = "click_target"
        const val EXTRA_NEXT_PAGE = "next_page"

        @Volatile
        var lastPinCallbackAtMs: Long = 0L

        @Volatile
        var isRefreshingOverlayActive: Boolean = false

        @Volatile
        var latestRenderedStatus: InverterStatus? = null

        @Volatile
        private var networkCallbackRegistered = false

        @Volatile
        private var isCurrentlyShowingOffline = false

        @Volatile
        private var lastAutoReconnectAttemptMs = 0L

        private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

        fun ensureNetworkMonitorRegistered(context: Context) {
            if (networkCallbackRegistered) return
            val appCtx = context.applicationContext
            synchronized(this) {
                if (networkCallbackRegistered) return
                try {
                    val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                        ?: return
                    cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {

                        override fun onAvailable(network: Network) {
                            // Даємо 1.2 с на завершення DHCP/DNS після підключення Wi-Fi або LTE
                            scheduleRecoveryFetch(appCtx, delayMs = 1200L)
                        }

                        override fun onCapabilitiesChanged(
                            network: Network,
                            networkCapabilities: NetworkCapabilities
                        ) {
                            val isValidated =
                                networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

                            if (isValidated && isCurrentlyShowingOffline) {
                                val now = System.currentTimeMillis()
                                if (now - lastAutoReconnectAttemptMs > 2000L) {
                                    lastAutoReconnectAttemptMs = now
                                    scheduleRecoveryFetch(appCtx, delayMs = 300L)
                                }
                            }
                        }

                        override fun onLost(network: Network) {
                            // Чекаємо 800 мс на випадок плавного перемикання Wi-Fi -> мобільний інтернет (4G)
                            scheduler.schedule({
                                if (!StatusRepository.hasInternetConnection(appCtx)) {
                                    val offline = StatusRepository.buildNetworkOfflineStatus(appCtx)
                                    renderStatusToWidgets(appCtx, offline)
                                }
                            }, 800L, TimeUnit.MILLISECONDS)
                        }
                    })
                    networkCallbackRegistered = true
                } catch (_: Exception) {
                }
            }
        }

        private fun scheduleRecoveryFetch(appCtx: Context, delayMs: Long) {
            scheduler.schedule({
                var status = StatusRepository.fetchStatus(appCtx, forceRefresh = false)
                renderStatusToWidgets(appCtx, status)

                // Якщо DNS/роутер ще піднімався в першу секунду — робимо контрольний повтор через 3 с
                if (status.isNetworkDisconnected && StatusRepository.hasInternetConnection(appCtx)) {
                    try {
                        Thread.sleep(3000L)
                    } catch (_: InterruptedException) {
                    }
                    status = StatusRepository.fetchStatus(appCtx, forceRefresh = false)
                    renderStatusToWidgets(appCtx, status)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }

        fun getActiveWidgetIds(context: Context): IntArray {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, SmartEssWidgetProvider::class.java)
            return manager.getAppWidgetIds(component)
        }

        private fun notifyPinConfirmed() {
            lastPinCallbackAtMs = System.currentTimeMillis()
        }

        private fun buildSettingsPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                3001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun buildRefreshPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, SmartEssWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
            }
            return PendingIntent.getBroadcast(
                context,
                3002,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun buildPagerClickTemplate(context: Context, widgetId: Int): PendingIntent {
            val intent = Intent(context, SmartEssWidgetProvider::class.java).apply {
                action = ACTION_PAGER_CLICK
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            }
            val mutabilityFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Для setPendingIntentTemplate + setOnClickFillInIntent Android 12+ вимагає FLAG_MUTABLE із явним ComponentName
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            return PendingIntent.getBroadcast(
                context,
                4000 + widgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutabilityFlag
            )
        }

        fun buildPinSuccessCallback(context: Context): PendingIntent {
            val intent = Intent(context, SmartEssWidgetProvider::class.java).apply {
                action = ACTION_PIN_SUCCESS
            }
            return PendingIntent.getBroadcast(
                context,
                3003,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun parseSafeColor(hex: String): Int {
            return try {
                Color.parseColor(hex)
            } catch (_: Exception) {
                Color.parseColor("#EF4444")
            }
        }

        fun renderStatusToWidgets(context: Context, data: InverterStatus) {
            latestRenderedStatus = data
            val ids = getActiveWidgetIds(context)
            if (ids.isEmpty()) return

            val cfg = StatusRepository.loadSettings(context)
            val manager = AppWidgetManager.getInstance(context)
            val settingsPi = buildSettingsPendingIntent(context)
            val refreshPi = buildRefreshPendingIntent(context)
            val isUnconfigured = data.status == "UNCONFIGURED"
            val hasLoeGroup = cfg.loeGroup.isNotEmpty() && !isUnconfigured
            val dotColor = parseSafeColor(data.colorHex)
            val gridText = "🔌 ${String.format(Locale.US, "%.1f", data.gridV)} В"

            val showOffline = data.isNetworkDisconnected && !isUnconfigured
            isCurrentlyShowingOffline = showOffline

            if (showOffline) {
                // Ставимо системний тригер JobScheduler: Android сам розбудить віджет при появі інтернету
                NetworkRestoreJobService.scheduleWhenOnline(context)
            } else if (!isUnconfigured) {
                NetworkRestoreJobService.cancelWaitJob(context)
                NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
            }

            val blurredBitmap = if (showOffline) {
                OfflineBlurRenderer.renderBlurredCard(
                    StatusRepository.loadCachedStatus(context, markStale = true)
                )
            } else {
                null
            }

            for (widgetId in ids) {
                val views = RemoteViews(context.packageName, R.layout.a0_widget_card)

                if (showOffline) {
                    views.setViewVisibility(R.id.a0_w_02_normal_content, View.GONE)
                    views.setViewVisibility(R.id.a0_w_19_pager_list, View.GONE)
                    views.setInt(R.id.a0_w_01_root, "setBackgroundResource", R.drawable.widget_bg)
                    views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.VISIBLE)
                    if (blurredBitmap != null) {
                        views.setImageViewBitmap(R.id.a0_w_14_iv_blur_bg, blurredBitmap)
                    }
                    views.setTextViewText(R.id.a0_w_16_tv_offline_title, "Немає з'єднання")
                    views.setTextViewText(R.id.a0_w_17_tv_offline_sub, "Немає підключення до інтернету")
                    views.setOnClickPendingIntent(R.id.a0_w_01_root, refreshPi)
                    views.setOnClickPendingIntent(R.id.a0_w_18_btn_offline_settings, settingsPi)
                    manager.updateAppWidget(widgetId, views)
                } else if (hasLoeGroup && WidgetPageRenderer.shouldUseCombinedLayout(context, widgetId)) {
                    // Високий віджет: обидві сторінки разом, без свайпу та без точок
                    views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.GONE)
                    views.setViewVisibility(R.id.a0_w_02_normal_content, View.GONE)
                    views.setViewVisibility(R.id.a0_w_19_pager_list, View.GONE)
                    views.setViewVisibility(R.id.a0_w_20_combined_img, View.VISIBLE)
                    views.setViewVisibility(R.id.a0_w_21_combined_settings, View.VISIBLE)
                    views.setImageViewBitmap(
                        R.id.a0_w_20_combined_img,
                        WidgetPageRenderer.renderCombinedBitmap(
                            context, widgetId, data, cfg.loeGroup, isRefreshingOverlayActive
                        )
                    )
                    views.setOnClickPendingIntent(R.id.a0_w_01_root, refreshPi)
                    views.setOnClickPendingIntent(R.id.a0_w_21_combined_settings, settingsPi)
                    manager.updateAppWidget(widgetId, views)
                } else if (hasLoeGroup) {
                    // Двосторінковий режим із вертикальним свайпом (Сторінка 1: Інвертор, Сторінка 2: Відключення ЛОЕ)
                    views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.GONE)
                    views.setViewVisibility(R.id.a0_w_02_normal_content, View.GONE)
                    views.setViewVisibility(R.id.a0_w_19_pager_list, View.VISIBLE)

                    val svcIntent = Intent(context, WidgetPagerRemoteViewsService::class.java).apply {
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                        this.data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
                    }
                    views.setRemoteAdapter(R.id.a0_w_19_pager_list, svcIntent)
                    views.setPendingIntentTemplate(
                        R.id.a0_w_19_pager_list,
                        buildPagerClickTemplate(context, widgetId)
                    )
                    manager.updateAppWidget(widgetId, views)
                    manager.notifyAppWidgetViewDataChanged(widgetId, R.id.a0_w_19_pager_list)
                } else {
                    // Односторінковий режим (група не вказана -> свайп та точки навігації вимкнені)
                    views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.GONE)
                    views.setViewVisibility(R.id.a0_w_19_pager_list, View.GONE)
                    views.setViewVisibility(R.id.a0_w_02_normal_content, View.VISIBLE)
                    views.setInt(R.id.a0_w_01_root, "setBackgroundResource", R.drawable.widget_bg)

                    views.setInt(R.id.a0_w_03_dot_glow, "setColorFilter", dotColor)
                    views.setInt(R.id.a0_w_04_dot_core, "setColorFilter", dotColor)
                    views.setTextViewText(R.id.a0_w_05_status_label, data.label)
                    views.setViewVisibility(
                        R.id.a0_w_06_stale_badge,
                        if (data.isStale) View.VISIBLE else View.GONE
                    )

                    if (isUnconfigured) {
                        views.setTextViewText(R.id.a0_w_07_updated_time, "")
                        views.setTextViewText(R.id.a0_w_09_tile_load, "⚡ — Вт")
                        views.setTextViewText(R.id.a0_w_10_tile_battery, "🔋 —")
                        views.setTextViewText(R.id.a0_w_11_tile_grid, "🔌 — В")
                        views.setTextViewText(R.id.a0_w_12_tile_pv, "☀️ — Вт")
                        views.setOnClickPendingIntent(R.id.a0_w_01_root, settingsPi)
                    } else {
                        views.setTextViewText(
                            R.id.a0_w_07_updated_time,
                            if (data.updatedTimeShort != "--:--") data.updatedTimeShort else ""
                        )
                        views.setTextViewText(R.id.a0_w_09_tile_load, "⚡ ${data.loadW} Вт")
                        views.setTextViewText(R.id.a0_w_10_tile_battery, data.formatBatteryText())
                        views.setTextViewText(R.id.a0_w_11_tile_grid, gridText)
                        views.setTextViewText(R.id.a0_w_12_tile_pv, "☀️ ${data.pvW} Вт")
                        views.setOnClickPendingIntent(R.id.a0_w_01_root, refreshPi)
                    }
                    views.setOnClickPendingIntent(R.id.a0_w_08_btn_settings, settingsPi)
                    manager.updateAppWidget(widgetId, views)
                }
            }
        }

        private fun showRefreshingState(context: Context) {
            val cfg = StatusRepository.loadSettings(context)
            if (cfg.serverUrl.isEmpty()) return

            val ids = getActiveWidgetIds(context)
            if (ids.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)

            isRefreshingOverlayActive = true
            for (widgetId in ids) {
                val views = RemoteViews(context.packageName, R.layout.a0_widget_card)
                views.setTextViewText(R.id.a0_w_05_status_label, "Оновлення...")
                views.setTextViewText(R.id.a0_w_16_tv_offline_title, "Перевірка зв'язку...")
                manager.partiallyUpdateAppWidget(widgetId, views)
            }
            if (cfg.loeGroup.isNotEmpty() && !isCurrentlyShowingOffline) {
                manager.notifyAppWidgetViewDataChanged(ids, R.id.a0_w_19_pager_list)
            }
        }

        fun triggerImmediateUpdate(context: Context, forceRefresh: Boolean = true) {
            refreshAllWidgetsAsync(
                context.applicationContext,
                forceRefresh = forceRefresh,
                showLoadingHint = false,
                pendingResult = null
            )
        }

        private fun refreshAllWidgetsAsync(
            context: Context,
            forceRefresh: Boolean,
            showLoadingHint: Boolean = false,
            pendingResult: BroadcastReceiver.PendingResult?
        ) {
            scheduler.execute {
                try {
                    if (showLoadingHint) {
                        showRefreshingState(context)
                        if (!StatusRepository.hasInternetConnection(context)) {
                            try {
                                Thread.sleep(450L)
                            } catch (_: InterruptedException) {
                            }
                        }
                    }
                    val status = StatusRepository.fetchStatus(context, forceRefresh = forceRefresh)
                    isRefreshingOverlayActive = false
                    renderStatusToWidgets(context, status)
                } finally {
                    isRefreshingOverlayActive = false
                    pendingResult?.finish()
                }
            }
        }
    }
}
