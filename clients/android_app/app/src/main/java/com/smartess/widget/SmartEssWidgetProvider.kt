package com.smartess.widget

import android.app.AlarmManager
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
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class SmartEssWidgetProvider : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        ensureNetworkMonitorRegistered(context)
        NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        cancelFiveMinuteAlarm(context)
        widgetModes.clear()
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        for (id in appWidgetIds) {
            widgetModes.remove(id)
            activePagerPages.remove(id)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        ensureNetworkMonitorRegistered(context)
        // Лаунчер ініціалізує віджети заново — скидаємо кеш режимів, щоб гарантовано прив'язати адаптер
        for (id in appWidgetIds) {
            widgetModes.remove(id)
        }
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
        // При зміні розміру очищуємо режим віджета, щоб шари (пейджер / 2-в-1) перемкнулися без жодних накладань
        widgetModes.remove(appWidgetId)
        val pending = goAsync()
        scheduler.execute {
            try {
                val data = latestRenderedStatus
                    ?: StatusRepository.loadCachedStatus(context, markStale = false)
                    ?: StatusRepository.fetchStatus(context, forceRefresh = false)
                renderStatusToWidgets(context, data, forceFullRebind = true)
            } finally {
                pending.finish()
            }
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
            ACTION_AUTO_REFRESH -> {
                refreshAllWidgetsAsync(
                    context,
                    forceRefresh = false,
                    showLoadingHint = false,
                    pendingResult = goAsync()
                )
                return
            }
            ACTION_PAGER_CLICK -> {
                val wId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID
                )
                when (intent.getStringExtra(EXTRA_CLICK_TARGET)) {
                    "settings" -> {
                        val settingsIntent = Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        context.startActivity(settingsIntent)
                    }
                    "flip" -> {
                        val nextPage = intent.getIntExtra(EXTRA_NEXT_PAGE, 1)
                        if (wId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                            activePagerPages[wId] = nextPage
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                val rv = RemoteViews(context.packageName, R.layout.a0_widget_card)
                                rv.setScrollPosition(R.id.a0_w_19_pager_list, nextPage)
                                AppWidgetManager.getInstance(context).partiallyUpdateAppWidget(wId, rv)
                            }
                        }
                    }
                    else -> {
                        // Зберігаємо поточну сторінку, на якій натиснули оновлення, і оновлюємо БЕЗ скидання на 1-шу!
                        val tappedPage = intent.getIntExtra(EXTRA_ACTIVE_PAGE, -1)
                        if (wId != AppWidgetManager.INVALID_APPWIDGET_ID && tappedPage in 0..1) {
                            activePagerPages[wId] = tappedPage
                        }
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
                widgetModes.clear()
                refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync())
                return
            }
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_BOOT_COMPLETED -> {
                widgetModes.clear()
                StatusRepository.loadCachedStatus(context, markStale = false)?.let { cached ->
                    renderStatusToWidgets(context, cached, forceFullRebind = true)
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
        const val ACTION_AUTO_REFRESH = "com.smartess.widget.ACTION_AUTO_REFRESH"
        const val ACTION_PAGER_CLICK = "com.smartess.widget.ACTION_PAGER_CLICK"
        const val ACTION_PIN_SUCCESS = "com.smartess.widget.ACTION_PIN_SUCCESS"
        const val EXTRA_CLICK_TARGET = "click_target"
        const val EXTRA_NEXT_PAGE = "next_page"
        const val EXTRA_ACTIVE_PAGE = "active_page"

        private const val MODE_OFFLINE = 1
        private const val MODE_SINGLE = 2
        private const val MODE_PAGER = 3
        private const val MODE_COMBINED_VERT = 4
        private const val MODE_COMBINED_HORIZ = 5

        @Volatile
        var lastPinCallbackAtMs: Long = 0L

        @Volatile
        var isRefreshingOverlayActive: Boolean = false

        @Volatile
        var latestRenderedStatus: InverterStatus? = null

        private val widgetModes = ConcurrentHashMap<Int, Int>()
        private val activePagerPages = ConcurrentHashMap<Int, Int>()

        @Volatile
        private var networkCallbackRegistered = false

        @Volatile
        private var isCurrentlyShowingOffline = false

        @Volatile
        private var lastAutoReconnectAttemptMs = 0L

        private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

        fun scheduleFiveMinuteAlarm(context: Context) {
            try {
                if (getActiveWidgetIds(context).isEmpty()) return
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = buildAutoRefreshPendingIntent(context)
                am.set(
                    AlarmManager.ELAPSED_REALTIME,
                    SystemClock.elapsedRealtime() + NetworkRestoreJobService.FIVE_MINUTES_MS,
                    pi
                )
            } catch (_: Exception) {
            }
        }

        private fun cancelFiveMinuteAlarm(context: Context) {
            try {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                am.cancel(buildAutoRefreshPendingIntent(context))
            } catch (_: Exception) {
            }
        }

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

        private fun buildAutoRefreshPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, SmartEssWidgetProvider::class.java).apply {
                action = ACTION_AUTO_REFRESH
            }
            return PendingIntent.getBroadcast(
                context,
                3004,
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

        /**
         * Повністю приховує всі взаємовиключні шари перед увімкненням потрібного,
         * щоб під час зміни розміру у Xiaomi MIUI / HyperOS сторінки ніколи не накладалися одна на одну.
         */
        private fun resetAllLayers(views: RemoteViews) {
            views.setViewVisibility(R.id.a0_w_02_normal_content, View.GONE)
            views.setViewVisibility(R.id.a0_w_19_pager_list, View.GONE)
            views.setViewVisibility(R.id.a0_w_20_combined_img, View.GONE)
            views.setViewVisibility(R.id.a0_w_21_combined_settings, View.GONE)
            views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.GONE)
            views.setImageViewBitmap(R.id.a0_w_20_combined_img, null)
            views.setImageViewBitmap(R.id.a0_w_14_iv_blur_bg, null)
            views.setInt(R.id.a0_w_01_root, "setBackgroundResource", R.drawable.widget_bg)
        }

        fun renderStatusToWidgets(
            context: Context,
            data: InverterStatus,
            forceFullRebind: Boolean = false
        ) {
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
                val combinedMode = if (hasLoeGroup && !showOffline) {
                    WidgetPageRenderer.combinedLayoutMode(context, widgetId)
                } else {
                    0
                }
                val targetMode = when {
                    showOffline -> MODE_OFFLINE
                    hasLoeGroup && combinedMode == 1 -> MODE_COMBINED_VERT
                    hasLoeGroup && combinedMode == 2 -> MODE_COMBINED_HORIZ
                    hasLoeGroup -> MODE_PAGER
                    else -> MODE_SINGLE
                }
                val previousMode = if (forceFullRebind) null else widgetModes[widgetId]

                if (targetMode == MODE_PAGER && previousMode == MODE_PAGER) {
                    // КРИТИЧНО: якщо пейджер уже активний, НЕ перевстановлюємо setRemoteAdapter через updateAppWidget,
                    // а оновлюємо елементи на місці — тоді віджет НЕ перекидає з 2-ї сторінки назад на 1-шу!
                    manager.notifyAppWidgetViewDataChanged(widgetId, R.id.a0_w_19_pager_list)
                    continue
                }

                val views = RemoteViews(context.packageName, R.layout.a0_widget_card)
                resetAllLayers(views)

                when (targetMode) {
                    MODE_OFFLINE -> {
                        views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.VISIBLE)
                        if (blurredBitmap != null) {
                            views.setImageViewBitmap(R.id.a0_w_14_iv_blur_bg, blurredBitmap)
                        }
                        views.setTextViewText(R.id.a0_w_16_tv_offline_title, "Немає з'єднання")
                        views.setTextViewText(R.id.a0_w_17_tv_offline_sub, "Немає підключення до інтернету")
                        views.setOnClickPendingIntent(R.id.a0_w_01_root, refreshPi)
                        views.setOnClickPendingIntent(R.id.a0_w_18_btn_offline_settings, settingsPi)
                        manager.updateAppWidget(widgetId, views)
                    }
                    MODE_COMBINED_VERT, MODE_COMBINED_HORIZ -> {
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
                    }
                    MODE_PAGER -> {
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

                        // Якщо перед офлайном/ресайзом користувач був на 2-й сторінці — відновлюємо її
                        val savedPage = activePagerPages[widgetId] ?: 0
                        if (savedPage == 1 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            scheduler.schedule({
                                val rv = RemoteViews(context.packageName, R.layout.a0_widget_card)
                                rv.setScrollPosition(R.id.a0_w_19_pager_list, 1)
                                manager.partiallyUpdateAppWidget(widgetId, rv)
                            }, 350L, TimeUnit.MILLISECONDS)
                        }
                    }
                    else -> {
                        views.setViewVisibility(R.id.a0_w_02_normal_content, View.VISIBLE)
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
                widgetModes[widgetId] = targetMode
            }
        }

        private fun showRefreshingState(context: Context) {
            val cfg = StatusRepository.loadSettings(context)
            if (cfg.serverUrl.isEmpty()) return

            val ids = getActiveWidgetIds(context)
            if (ids.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)
            val prevData = latestRenderedStatus

            isRefreshingOverlayActive = true
            for (widgetId in ids) {
                when (widgetModes[widgetId]) {
                    MODE_PAGER -> {
                        manager.notifyAppWidgetViewDataChanged(widgetId, R.id.a0_w_19_pager_list)
                    }
                    MODE_COMBINED_VERT, MODE_COMBINED_HORIZ -> {
                        if (prevData != null) {
                            val rv = RemoteViews(context.packageName, R.layout.a0_widget_card)
                            rv.setImageViewBitmap(
                                R.id.a0_w_20_combined_img,
                                WidgetPageRenderer.renderCombinedBitmap(
                                    context, widgetId, prevData, cfg.loeGroup, isRefreshing = true
                                )
                            )
                            manager.partiallyUpdateAppWidget(widgetId, rv)
                        }
                    }
                    else -> {
                        val views = RemoteViews(context.packageName, R.layout.a0_widget_card)
                        views.setTextViewText(R.id.a0_w_05_status_label, "Оновлення...")
                        views.setTextViewText(R.id.a0_w_16_tv_offline_title, "Перевірка зв'язку...")
                        manager.partiallyUpdateAppWidget(widgetId, views)
                    }
                }
            }
        }

        fun triggerImmediateUpdate(context: Context, forceRefresh: Boolean = true) {
            widgetModes.clear()
            refreshAllWidgetsAsync(
                context.applicationContext,
                forceRefresh = forceRefresh,
                showLoadingHint = false,
                pendingResult = null,
                forceFullRebind = true
            )
        }

        private fun refreshAllWidgetsAsync(
            context: Context,
            forceRefresh: Boolean,
            showLoadingHint: Boolean = false,
            pendingResult: BroadcastReceiver.PendingResult?,
            forceFullRebind: Boolean = false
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
                    renderStatusToWidgets(context, status, forceFullRebind = forceFullRebind)
                } finally {
                    isRefreshingOverlayActive = false
                    pendingResult?.finish()
                }
            }
        }
    }
}
