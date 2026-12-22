package com.smartess.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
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
        clearAllRuntimeState(context)
        cachedFlipperBitmaps.clear()
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        for (id in appWidgetIds) {
            clearWidgetRuntimeState(context, id)
            cachedFlipperBitmaps.remove(id)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        ensureNetworkMonitorRegistered(context)
        // Лаунчер просить повну переініціалізацію віджетів — скидаємо лише прапорець режиму (активну сторінку зберігаємо!)
        for (id in appWidgetIds) {
            clearSavedMode(context, id)
        }
        NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
        refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync(), forceFullRebind = true)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        clearSavedMode(context, appWidgetId)
        cachedFlipperBitmaps.remove(appWidgetId)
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
                // Якщо екран вимкнений — не витрачаємо батарею та не будимо лаунчер у фоні
                if (!isScreenInteractive(context)) {
                    scheduleFiveMinuteAlarm(context)
                    return
                }
                refreshAllWidgetsAsync(
                    context,
                    forceRefresh = false,
                    showLoadingHint = false,
                    pendingResult = goAsync()
                )
                return
            }
            Intent.ACTION_USER_PRESENT -> {
                // Оновлюємо дані після розблокування екрана, якщо минуло більше 4 хвилин
                val now = System.currentTimeMillis()
                if (now - getLastFetchWallMs(context) >= 4 * 60 * 1000L) {
                    refreshAllWidgetsAsync(
                        context,
                        forceRefresh = false,
                        showLoadingHint = false,
                        pendingResult = goAsync()
                    )
                }
                return
            }
            ACTION_DOTS_TOGGLE -> {
                val wId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID
                )
                if (wId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    val pending = goAsync()
                    scheduler.execute {
                        try {
                            val cur = getSavedPage(context, wId)
                            val target = if (cur == 0) 1 else 0
                            saveLastFlipWallMs(context, wId, System.currentTimeMillis())
                            animateFlipToPage(context.applicationContext, wId, target)
                        } finally {
                            pending.finish()
                        }
                    }
                }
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
                            val pending = goAsync()
                            scheduler.execute {
                                try {
                                    saveLastFlipWallMs(context, wId, System.currentTimeMillis())
                                    animateFlipToPage(context.applicationContext, wId, nextPage)
                                } finally {
                                    pending.finish()
                                }
                            }
                        }
                    }
                    else -> {
                        // Короткий одиночний тап по віджету оновлює поточну сторінку (але ігнорується відразу після свайпу)
                        if (wId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                            if (System.currentTimeMillis() - getLastFlipWallMs(context, wId) < 550L) {
                                return
                            }
                            val tappedPage = intent.getIntExtra(EXTRA_ACTIVE_PAGE, -1)
                            if (tappedPage in 0..1) {
                                savePage(context, wId, tappedPage)
                            }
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
                clearAllSavedModes(context)
                refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync(), forceFullRebind = true)
                return
            }
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_BOOT_COMPLETED -> {
                clearAllSavedModes(context)
                cachedFlipperBitmaps.clear()
                StatusRepository.loadCachedStatus(context, markStale = false)?.let { cached ->
                    renderStatusToWidgets(context, cached, forceFullRebind = true)
                }
                NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
                refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync(), forceFullRebind = false)
                return
            }
        }
        super.onReceive(context, intent)
    }

    companion object {
        const val ACTION_REFRESH = "com.smartess.widget.ACTION_REFRESH"
        const val ACTION_AUTO_REFRESH = "com.smartess.widget.ACTION_AUTO_REFRESH"
        const val ACTION_PAGER_CLICK = "com.smartess.widget.ACTION_PAGER_CLICK"
        const val ACTION_DOTS_TOGGLE = "com.smartess.widget.ACTION_DOTS_TOGGLE"
        const val ACTION_PIN_SUCCESS = "com.smartess.widget.ACTION_PIN_SUCCESS"

        const val EXTRA_CLICK_TARGET = "click_target"
        const val EXTRA_NEXT_PAGE = "next_page"
        const val EXTRA_ACTIVE_PAGE = "active_page"
        const val EXTRA_SENSOR_DIRECTION = "sensor_direction"
        const val EXTRA_SENSOR_TOKEN = "sensor_token"

        private const val RUNTIME_PREFS = "smartess_widget_runtime"
        private const val MODE_UNKNOWN = 0
        private const val MODE_OFFLINE = 1
        private const val MODE_SINGLE = 2
        private const val MODE_PAGER = 3
        private const val MODE_COMBINED_VERT = 4
        private const val MODE_COMBINED_HORIZ = 5
        private const val MODE_SERVER_DOWN = 6

        private const val BOUNCE_GUARD_MS = 280L

        @Volatile
        var lastPinCallbackAtMs: Long = 0L

        @Volatile
        var isRefreshingOverlayActive: Boolean = false

        @Volatile
        var latestRenderedStatus: InverterStatus? = null

        private val tokenLock = Any()
        private val cachedFlipperBitmaps = ConcurrentHashMap<Int, Pair<Bitmap, Bitmap>>()

        @Volatile
        private var serverRetryScheduled = false

        @Volatile
        private var networkCallbackRegistered = false

        @Volatile
        private var isCurrentlyShowingOffline = false

        @Volatile
        private var lastAutoReconnectAttemptMs = 0L

        private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

        private fun runtimePrefs(context: Context) =
            context.applicationContext.getSharedPreferences(RUNTIME_PREFS, Context.MODE_PRIVATE)

        private fun isScreenInteractive(context: Context): Boolean {
            return try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isInteractive ?: true
            } catch (_: Exception) {
                true
            }
        }

        private fun getSavedMode(context: Context, widgetId: Int): Int =
            runtimePrefs(context).getInt("mode_$widgetId", MODE_UNKNOWN)

        private fun saveMode(context: Context, widgetId: Int, mode: Int) {
            runtimePrefs(context).edit().putInt("mode_$widgetId", mode).apply()
        }

        private fun clearSavedMode(context: Context, widgetId: Int) {
            runtimePrefs(context).edit().remove("mode_$widgetId").apply()
        }

        private fun clearAllSavedModes(context: Context) {
            val prefs = runtimePrefs(context)
            val editor = prefs.edit()
            for (k in prefs.all.keys) {
                if (k.startsWith("mode_")) editor.remove(k)
            }
            editor.apply()
        }

        private fun getSavedPage(context: Context, widgetId: Int): Int =
            runtimePrefs(context).getInt("page_$widgetId", 0).coerceIn(0, 1)

        private fun savePage(context: Context, widgetId: Int, page: Int) {
            runtimePrefs(context).edit().putInt("page_$widgetId", page.coerceIn(0, 1)).apply()
        }

        private fun getLastFlipWallMs(context: Context, widgetId: Int): Long =
            runtimePrefs(context).getLong("last_flip_ms_$widgetId", 0L)

        private fun saveLastFlipWallMs(context: Context, widgetId: Int, wallMs: Long) {
            runtimePrefs(context).edit().putLong("last_flip_ms_$widgetId", wallMs).apply()
        }

        private fun getLastFetchWallMs(context: Context): Long =
            runtimePrefs(context).getLong("last_fetch_wall_ms", 0L)

        private fun saveLastFetchWallMs(context: Context) {
            runtimePrefs(context).edit().putLong("last_fetch_wall_ms", System.currentTimeMillis()).apply()
        }

        private fun clearWidgetRuntimeState(context: Context, widgetId: Int) {
            runtimePrefs(context).edit()
                .remove("mode_$widgetId")
                .remove("page_$widgetId")
                .remove("armed_tok_$widgetId")
                .remove("consumed_tok_$widgetId")
                .remove("last_flip_ms_$widgetId")
                .apply()
        }

        private fun clearAllRuntimeState(context: Context) {
            runtimePrefs(context).edit().clear().apply()
        }

        /**
         * Генерує строго монотонний токен свайпу та зберігає його у SharedPreferences,
         * щоб свайп працював навіть після того, як Android/MIUI вивантажив процес із RAM!
         */
        private fun issueNewSensorToken(context: Context, widgetId: Int, markBindTime: Boolean = false): Long {
            synchronized(tokenLock) {
                val prefs = runtimePrefs(context)
                val prevSeq = prefs.getLong("global_tok_seq", 0L)
                val nextTok = maxOf(System.currentTimeMillis(), prevSeq + 1L)
                val edit = prefs.edit()
                    .putLong("global_tok_seq", nextTok)
                    .putLong("armed_tok_$widgetId", nextTok)
                if (markBindTime) {
                    edit.putLong("last_flip_ms_$widgetId", System.currentTimeMillis())
                }
                edit.apply()
                return nextTok
            }
        }

        fun getCurrentSensorToken(context: Context, widgetId: Int, fallback: Long): Long {
            val saved = runtimePrefs(context).getLong("armed_tok_$widgetId", -1L)
            return if (saved > 0L) saved else fallback
        }

        fun grantSwipeUriToLaunchers(context: Context, uri: Uri) {
            try {
                val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                @Suppress("DEPRECATION")
                val infos = context.packageManager.queryIntentActivities(
                    homeIntent,
                    PackageManager.MATCH_DEFAULT_ONLY
                )
                for (ri in infos) {
                    val pkg = ri.activityInfo?.packageName ?: continue
                    context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } catch (_: Exception) {
            }
        }

        /**
         * Елемент спокою прозорого сенсора: короткий одиночний тап оновлює дані на поточній сторінці,
         * а бічні відступи у item_widget_page.xml захищають від випадкового кліку при горизонтальному свайпі.
         */
        fun buildRestSensorItemViews(
            context: Context,
            widgetId: Int,
            activePage: Int = 0
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.item_widget_page)
            views.setImageViewBitmap(
                R.id.page_card_img,
                WidgetPageRenderer.renderSensorRestSpacerBitmap(context, widgetId)
            )
            views.setImageViewBitmap(R.id.page_swipe_probe, null)
            views.setOnClickFillInIntent(
                R.id.page_hotspot_refresh,
                Intent()
                    .putExtra(EXTRA_CLICK_TARGET, "refresh")
                    .putExtra(EXTRA_ACTIVE_PAGE, activePage)
            )
            return views
        }

        fun buildTriggerSensorItemViews(
            context: Context,
            widgetId: Int,
            targetPage: Int,
            token: Long
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.item_widget_page)
            views.setImageViewBitmap(
                R.id.page_card_img,
                WidgetPageRenderer.renderSensorTriggerSpacerBitmap()
            )
            val triggerUri = Uri.parse(
                "content://${SwipeSensorProvider.AUTHORITY}/flip/$widgetId/$targetPage/$token"
            )
            grantSwipeUriToLaunchers(context, triggerUri)
            views.setImageViewUri(R.id.page_swipe_probe, triggerUri)
            return views
        }

        /**
         * Обробка свайпу зі збереженими у SharedPreferences токенами:
         * 1) Працює безвідмовно навіть після вбивства фонового процесу системою (не «зависає» у статиці);
         * 2) Якщо спрацював фантомний імпульс у перші 280 мс після переприв'язки — гасить його і тихо
         *    перевзводить сенсор, щоб віджет НІКОЛИ не прогортувався сам двічі і не блокувався!
         */
        fun onSwipeSensorTriggered(
            context: Context,
            widgetId: Int,
            targetPage: Int,
            token: Long
        ) {
            if (targetPage !in 0..1) return
            val appCtx = context.applicationContext
            var shouldFlip = false
            var shouldSilentRearm = false

            synchronized(tokenLock) {
                val prefs = runtimePrefs(appCtx)
                val lastConsumed = prefs.getLong("consumed_tok_$widgetId", -1L)
                if (token == lastConsumed) return

                val now = System.currentTimeMillis()
                val lastFlipMs = prefs.getLong("last_flip_ms_$widgetId", 0L)
                val currentPage = prefs.getInt("page_$widgetId", 0).coerceIn(0, 1)

                if (now - lastFlipMs < BOUNCE_GUARD_MS) {
                    // Занадто рано після перемикання/прив'язки — блокуємо відскік, але перевзводимо токен через 300 мс!
                    prefs.edit().putLong("consumed_tok_$widgetId", token).apply()
                    shouldSilentRearm = true
                } else if (targetPage == currentPage) {
                    prefs.edit().putLong("consumed_tok_$widgetId", token).apply()
                    shouldSilentRearm = true
                } else {
                    prefs.edit()
                        .putLong("consumed_tok_$widgetId", token)
                        .putLong("last_flip_ms_$widgetId", now)
                        .remove("armed_tok_$widgetId")
                        .apply()
                    shouldFlip = true
                }
            }

            if (shouldFlip) {
                scheduler.execute {
                    animateFlipToPage(appCtx, widgetId, targetPage)
                }
            } else if (shouldSilentRearm) {
                scheduler.schedule({
                    rearmCurrentPageSensorSilently(appCtx, widgetId)
                }, 300L, TimeUnit.MILLISECONDS)
            }
        }

        private fun rearmCurrentPageSensorSilently(context: Context, widgetId: Int) {
            if (getSavedMode(context, widgetId) != MODE_PAGER) return
            val curPage = getSavedPage(context, widgetId)
            val newToken = issueNewSensorToken(context, widgetId, markBindTime = false)
            val rv = RemoteViews(context.packageName, R.layout.a0_widget_card)
            bindActiveSwipeSensor(context, rv, widgetId, activePage = curPage, token = newToken)
            AppWidgetManager.getInstance(context).partiallyUpdateAppWidget(widgetId, rv)
        }

        fun animateFlipToPage(context: Context, widgetId: Int, targetPage: Int) {
            val clampedTarget = targetPage.coerceIn(0, 1)
            val cfg = StatusRepository.loadSettings(context)
            val data = latestRenderedStatus
                ?: StatusRepository.loadCachedStatus(context, markStale = false)
                ?: StatusRepository.fetchStatus(context, forceRefresh = false)

            if (getSavedMode(context, widgetId) != MODE_PAGER || cfg.loeGroup.isEmpty()) {
                savePage(context, widgetId, clampedTarget)
                renderStatusToWidgets(context, data, forceFullRebind = true)
                return
            }

            savePage(context, widgetId, clampedTarget)
            val newToken = issueNewSensorToken(context, widgetId, markBindTime = true)
            val manager = AppWidgetManager.getInstance(context)
            val settingsPi = buildSettingsPendingIntent(context)
            val refreshPi = buildRefreshPendingIntent(context)

            val (bmp0, bmp1) = cachedFlipperBitmaps[widgetId] ?: renderAndCacheFlipperBitmaps(
                context = context,
                widgetId = widgetId,
                data = data,
                loeGroup = cfg.loeGroup,
                isRefreshing = false
            )

            val views = RemoteViews(context.packageName, R.layout.a0_widget_card)
            views.setViewVisibility(R.id.a0_w_02_normal_content, View.GONE)
            views.setViewVisibility(R.id.a0_w_20_combined_img, View.GONE)
            views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.GONE)
            views.setViewVisibility(R.id.a0_w_22_flipper_box, View.VISIBLE)
            views.setViewVisibility(R.id.a0_w_21_combined_settings, View.VISIBLE)
            views.setViewVisibility(R.id.a0_w_33_header_refresh, View.VISIBLE)
            views.setInt(R.id.a0_w_01_root, "setBackgroundResource", R.drawable.widget_bg)

            views.setImageViewBitmap(R.id.a0_w_24_up_page0, bmp0)
            views.setImageViewBitmap(R.id.a0_w_25_up_page1, bmp1)
            views.setImageViewBitmap(R.id.a0_w_27_down_page0, bmp0)
            views.setImageViewBitmap(R.id.a0_w_28_down_page1, bmp1)

            if (clampedTarget == 1) {
                views.setViewVisibility(R.id.a0_w_26_flipper_down, View.GONE)
                views.setViewVisibility(R.id.a0_w_23_flipper_up, View.VISIBLE)
                views.setDisplayedChild(R.id.a0_w_23_flipper_up, 1)
                views.setDisplayedChild(R.id.a0_w_26_flipper_down, 1)
            } else {
                views.setViewVisibility(R.id.a0_w_23_flipper_up, View.GONE)
                views.setViewVisibility(R.id.a0_w_26_flipper_down, View.VISIBLE)
                views.setDisplayedChild(R.id.a0_w_26_flipper_down, 0)
                views.setDisplayedChild(R.id.a0_w_23_flipper_up, 0)
            }

            applyFixedDotsColors(views, activePage = clampedTarget)
            views.setOnClickPendingIntent(
                R.id.a0_w_29_fixed_dots_box,
                buildDotsTogglePendingIntent(context, widgetId)
            )
            views.setOnClickPendingIntent(R.id.a0_w_21_combined_settings, settingsPi)
            views.setOnClickPendingIntent(R.id.a0_w_33_header_refresh, refreshPi)

            bindActiveSwipeSensor(
                context = context,
                views = views,
                widgetId = widgetId,
                activePage = clampedTarget,
                token = newToken
            )
            manager.updateAppWidget(widgetId, views)
        }

        private fun applyFixedDotsColors(views: RemoteViews, activePage: Int) {
            val activeColor = Color.parseColor("#FFF9FAFB")
            val inactiveColor = Color.parseColor("#FF4B5563")
            views.setInt(
                R.id.a0_w_30_dot_page0,
                "setColorFilter",
                if (activePage == 0) activeColor else inactiveColor
            )
            views.setInt(
                R.id.a0_w_31_dot_page1,
                "setColorFilter",
                if (activePage == 1) activeColor else inactiveColor
            )
        }

        private fun buildSensorServiceIntent(
            context: Context,
            widgetId: Int,
            direction: String,
            token: Long
        ): Intent {
            return Intent(context, WidgetPagerRemoteViewsService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                putExtra(EXTRA_SENSOR_DIRECTION, direction)
                putExtra(EXTRA_SENSOR_TOKEN, token)
                this.data = Uri.parse("smartess://swipe_sensor/$widgetId/$direction/$token")
            }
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

        private fun buildInertSpacerItemViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.item_widget_page)
            views.setImageViewBitmap(
                R.id.page_card_img,
                WidgetPageRenderer.renderSensorTriggerSpacerBitmap()
            )
            views.setImageViewBitmap(R.id.page_swipe_probe, null)
            return views
        }

        private fun bindActiveSwipeSensor(
            context: Context,
            views: RemoteViews,
            widgetId: Int,
            activePage: Int,
            token: Long
        ) {
            val clickTemplate = buildPagerClickTemplate(context, widgetId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val restViews = buildRestSensorItemViews(context, widgetId, activePage)
                val inertSpacer = buildInertSpacerItemViews(context)

                if (activePage == 0) {
                    val triggerUp = buildTriggerSensorItemViews(context, widgetId, targetPage = 1, token = token)
                    val upItems = RemoteViews.RemoteCollectionItems.Builder()
                        .setHasStableIds(false)
                        .setViewTypeCount(1)
                        .addItem(0L, restViews)
                        .addItem(1L, triggerUp)
                        .build()

                    val inertDownItems = RemoteViews.RemoteCollectionItems.Builder()
                        .setHasStableIds(false)
                        .setViewTypeCount(1)
                        .addItem(0L, inertSpacer)
                        .addItem(1L, restViews)
                        .build()

                    views.setViewVisibility(R.id.a0_w_32_sensor_down, View.INVISIBLE)
                    views.setRemoteAdapter(R.id.a0_w_32_sensor_down, inertDownItems)
                    views.setScrollPosition(R.id.a0_w_32_sensor_down, 1)

                    views.setViewVisibility(R.id.a0_w_19_pager_list, View.VISIBLE)
                    views.setRemoteAdapter(R.id.a0_w_19_pager_list, upItems)
                    views.setScrollPosition(R.id.a0_w_19_pager_list, 0)
                    views.setPendingIntentTemplate(R.id.a0_w_19_pager_list, clickTemplate)
                } else {
                    val triggerDown = buildTriggerSensorItemViews(context, widgetId, targetPage = 0, token = token)
                    val downItems = RemoteViews.RemoteCollectionItems.Builder()
                        .setHasStableIds(false)
                        .setViewTypeCount(1)
                        .addItem(0L, triggerDown)
                        .addItem(1L, restViews)
                        .build()

                    val inertUpItems = RemoteViews.RemoteCollectionItems.Builder()
                        .setHasStableIds(false)
                        .setViewTypeCount(1)
                        .addItem(0L, restViews)
                        .addItem(1L, inertSpacer)
                        .build()

                    views.setViewVisibility(R.id.a0_w_19_pager_list, View.INVISIBLE)
                    views.setRemoteAdapter(R.id.a0_w_19_pager_list, inertUpItems)
                    views.setScrollPosition(R.id.a0_w_19_pager_list, 0)

                    views.setViewVisibility(R.id.a0_w_32_sensor_down, View.VISIBLE)
                    views.setRemoteAdapter(R.id.a0_w_32_sensor_down, downItems)
                    views.setScrollPosition(R.id.a0_w_32_sensor_down, 1)
                    views.setPendingIntentTemplate(R.id.a0_w_32_sensor_down, clickTemplate)
                }
            } else {
                if (activePage == 0) {
                    views.setViewVisibility(R.id.a0_w_32_sensor_down, View.GONE)
                    views.setViewVisibility(R.id.a0_w_19_pager_list, View.VISIBLE)
                    views.setRemoteAdapter(
                        R.id.a0_w_19_pager_list,
                        buildSensorServiceIntent(context, widgetId, direction = "up", token = token)
                    )
                    views.setPendingIntentTemplate(R.id.a0_w_19_pager_list, clickTemplate)
                } else {
                    views.setViewVisibility(R.id.a0_w_19_pager_list, View.GONE)
                    views.setViewVisibility(R.id.a0_w_32_sensor_down, View.VISIBLE)
                    views.setRemoteAdapter(
                        R.id.a0_w_32_sensor_down,
                        buildSensorServiceIntent(context, widgetId, direction = "down", token = token)
                    )
                    views.setPendingIntentTemplate(R.id.a0_w_32_sensor_down, clickTemplate)
                }
            }
        }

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
                    try {
                        val screenFilter = IntentFilter().apply {
                            addAction(Intent.ACTION_SCREEN_ON)
                            addAction(Intent.ACTION_USER_PRESENT)
                        }
                        appCtx.registerReceiver(object : BroadcastReceiver() {
                            override fun onReceive(ctx: Context, i: Intent?) {
                                val now = System.currentTimeMillis()
                                if (now - getLastFetchWallMs(appCtx) >= 4 * 60 * 1000L &&
                                    getActiveWidgetIds(appCtx).isNotEmpty()
                                ) {
                                    refreshAllWidgetsAsync(
                                        appCtx,
                                        forceRefresh = false,
                                        showLoadingHint = false,
                                        pendingResult = null
                                    )
                                }
                            }
                        }, screenFilter)
                    } catch (_: Exception) {
                    }
                } catch (_: Exception) {
                }
            }
        }

        private fun scheduleServerRetryIfNeeded(context: Context) {
            if (serverRetryScheduled) return
            serverRetryScheduled = true
            val appCtx = context.applicationContext
            scheduler.schedule({
                serverRetryScheduled = false
                if (getActiveWidgetIds(appCtx).isNotEmpty() && isScreenInteractive(appCtx)) {
                    val fresh = StatusRepository.fetchStatus(appCtx, forceRefresh = false)
                    renderStatusToWidgets(appCtx, fresh)
                }
            }, 20L, TimeUnit.SECONDS)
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

        private fun buildDotsTogglePendingIntent(context: Context, widgetId: Int): PendingIntent {
            val intent = Intent(context, SmartEssWidgetProvider::class.java).apply {
                action = ACTION_DOTS_TOGGLE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            }
            return PendingIntent.getBroadcast(
                context,
                5000 + widgetId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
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

        private fun resetAllLayers(views: RemoteViews) {
            views.setViewVisibility(R.id.a0_w_02_normal_content, View.GONE)
            views.setViewVisibility(R.id.a0_w_22_flipper_box, View.GONE)
            views.setViewVisibility(R.id.a0_w_19_pager_list, View.GONE)
            views.setViewVisibility(R.id.a0_w_32_sensor_down, View.GONE)
            views.setViewVisibility(R.id.a0_w_33_header_refresh, View.GONE)
            views.setViewVisibility(R.id.a0_w_20_combined_img, View.GONE)
            views.setViewVisibility(R.id.a0_w_21_combined_settings, View.GONE)
            views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.GONE)
            views.setImageViewBitmap(R.id.a0_w_20_combined_img, null)
            views.setImageViewBitmap(R.id.a0_w_14_iv_blur_bg, null)
            views.setInt(R.id.a0_w_01_root, "setBackgroundResource", R.drawable.widget_bg)
        }

        private fun renderAndCacheFlipperBitmaps(
            context: Context,
            widgetId: Int,
            data: InverterStatus,
            loeGroup: String,
            isRefreshing: Boolean
        ): Pair<Bitmap, Bitmap> {
            val bmp0 = WidgetPageRenderer.renderPageBitmap(
                context = context,
                appWidgetId = widgetId,
                pageIndex = 0,
                data = data,
                loeGroup = loeGroup,
                isRefreshing = isRefreshing,
                drawEmbeddedDots = false,
                reserveRightDotsSpace = true
            )
            val bmp1 = WidgetPageRenderer.renderPageBitmap(
                context = context,
                appWidgetId = widgetId,
                pageIndex = 1,
                data = data,
                loeGroup = loeGroup,
                isRefreshing = isRefreshing,
                drawEmbeddedDots = false,
                reserveRightDotsSpace = true
            )
            if (!isRefreshing) {
                cachedFlipperBitmaps[widgetId] = bmp0 to bmp1
            }
            return bmp0 to bmp1
        }

        private fun setFlipperPageBitmaps(
            context: Context,
            views: RemoteViews,
            widgetId: Int,
            data: InverterStatus,
            loeGroup: String,
            isRefreshing: Boolean
        ) {
            val (bmp0, bmp1) = renderAndCacheFlipperBitmaps(
                context = context,
                widgetId = widgetId,
                data = data,
                loeGroup = loeGroup,
                isRefreshing = isRefreshing
            )
            views.setImageViewBitmap(R.id.a0_w_24_up_page0, bmp0)
            views.setImageViewBitmap(R.id.a0_w_25_up_page1, bmp1)
            views.setImageViewBitmap(R.id.a0_w_27_down_page0, bmp0)
            views.setImageViewBitmap(R.id.a0_w_28_down_page1, bmp1)
        }

        fun renderStatusToWidgets(
            context: Context,
            data: InverterStatus,
            forceFullRebind: Boolean = false
        ) {
            latestRenderedStatus = data
            if (!data.isNetworkDisconnected && !data.isServerUnreachable && data.status != "UNCONFIGURED") {
                saveLastFetchWallMs(context)
            }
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

            val showNoInternet = data.isNetworkDisconnected && !isUnconfigured
            val showServerDown = !showNoInternet && data.isServerUnreachable && !isUnconfigured
            val showOverlay = showNoInternet || showServerDown
            isCurrentlyShowingOffline = showNoInternet

            if (showNoInternet) {
                NetworkRestoreJobService.scheduleWhenOnline(context)
            } else if (showServerDown) {
                NetworkRestoreJobService.cancelWaitJob(context)
                NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
                scheduleServerRetryIfNeeded(context)
            } else if (!isUnconfigured) {
                NetworkRestoreJobService.cancelWaitJob(context)
                NetworkRestoreJobService.ensurePeriodicSyncScheduled(context)
            }

            val blurredBitmap = if (showOverlay) {
                OfflineBlurRenderer.renderBlurredCard(
                    StatusRepository.loadCachedStatus(context, markStale = true)
                )
            } else {
                null
            }

            val allowCombined = cfg.largeLayoutMode != StatusRepository.LAYOUT_MODE_ALWAYS_SWIPE

            for (widgetId in ids) {
                val combinedMode = if (hasLoeGroup && !showOverlay && allowCombined) {
                    WidgetPageRenderer.combinedLayoutMode(context, widgetId)
                } else {
                    0
                }
                val targetMode = when {
                    showNoInternet -> MODE_OFFLINE
                    showServerDown -> MODE_SERVER_DOWN
                    hasLoeGroup && combinedMode == 1 -> MODE_COMBINED_VERT
                    hasLoeGroup && combinedMode == 2 -> MODE_COMBINED_HORIZ
                    hasLoeGroup -> MODE_PAGER
                    else -> MODE_SINGLE
                }
                val previousMode = if (forceFullRebind) MODE_UNKNOWN else getSavedMode(context, widgetId)

                if (targetMode == MODE_PAGER && previousMode == MODE_PAGER) {
                    // Оскільки режим збережено у SharedPreferences, навіть після вбивства фонового процесу
                    // ми тихо оновлюємо лише картинки БЕЗ переприв'язки сенсора і БЕЗ самовільного перегортання!
                    val rv = RemoteViews(context.packageName, R.layout.a0_widget_card)
                    setFlipperPageBitmaps(
                        context = context,
                        views = rv,
                        widgetId = widgetId,
                        data = data,
                        loeGroup = cfg.loeGroup,
                        isRefreshing = isRefreshingOverlayActive
                    )
                    manager.partiallyUpdateAppWidget(widgetId, rv)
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
                        views.setImageViewResource(R.id.a0_w_15_iv_offline_icon, R.drawable.ic_wifi_off)
                        views.setTextViewText(R.id.a0_w_16_tv_offline_title, "Немає з'єднання")
                        views.setTextViewText(R.id.a0_w_17_tv_offline_sub, "Немає підключення до інтернету")
                        views.setOnClickPendingIntent(R.id.a0_w_01_root, refreshPi)
                        views.setOnClickPendingIntent(R.id.a0_w_18_btn_offline_settings, settingsPi)
                        manager.updateAppWidget(widgetId, views)
                    }
                    MODE_SERVER_DOWN -> {
                        views.setViewVisibility(R.id.a0_w_13_offline_overlay, View.VISIBLE)
                        if (blurredBitmap != null) {
                            views.setImageViewBitmap(R.id.a0_w_14_iv_blur_bg, blurredBitmap)
                        }
                        views.setImageViewResource(R.id.a0_w_15_iv_offline_icon, R.drawable.ic_server_off)
                        views.setTextViewText(R.id.a0_w_16_tv_offline_title, "Немає зв'язку з сервером")
                        views.setTextViewText(
                            R.id.a0_w_17_tv_offline_sub,
                            data.serverErrorDetail.ifEmpty {
                                "Сервер тимчасово недоступний або прокидається"
                            }
                        )
                        views.setOnClickPendingIntent(R.id.a0_w_01_root, refreshPi)
                        views.setOnClickPendingIntent(R.id.a0_w_18_btn_offline_settings, settingsPi)
                        manager.updateAppWidget(widgetId, views)
                    }
                    MODE_COMBINED_VERT, MODE_COMBINED_HORIZ -> {
                        views.setViewVisibility(R.id.a0_w_20_combined_img, View.VISIBLE)
                        views.setViewVisibility(R.id.a0_w_21_combined_settings, View.VISIBLE)
                        views.setViewVisibility(R.id.a0_w_33_header_refresh, View.VISIBLE)
                        views.setImageViewBitmap(
                            R.id.a0_w_20_combined_img,
                            WidgetPageRenderer.renderCombinedBitmap(
                                context, widgetId, data, cfg.loeGroup, isRefreshingOverlayActive
                            )
                        )
                        views.setOnClickPendingIntent(R.id.a0_w_01_root, refreshPi)
                        views.setOnClickPendingIntent(R.id.a0_w_33_header_refresh, refreshPi)
                        views.setOnClickPendingIntent(R.id.a0_w_21_combined_settings, settingsPi)
                        manager.updateAppWidget(widgetId, views)
                    }
                    MODE_PAGER -> {
                        val currentPage = getSavedPage(context, widgetId)
                        savePage(context, widgetId, currentPage)
                        val token = issueNewSensorToken(context, widgetId, markBindTime = true)

                        views.setViewVisibility(R.id.a0_w_22_flipper_box, View.VISIBLE)
                        views.setViewVisibility(R.id.a0_w_21_combined_settings, View.VISIBLE)
                        views.setViewVisibility(R.id.a0_w_33_header_refresh, View.VISIBLE)
                        setFlipperPageBitmaps(
                            context = context,
                            views = views,
                            widgetId = widgetId,
                            data = data,
                            loeGroup = cfg.loeGroup,
                            isRefreshing = isRefreshingOverlayActive
                        )

                        views.setViewVisibility(
                            R.id.a0_w_23_flipper_up,
                            if (currentPage == 0) View.VISIBLE else View.GONE
                        )
                        views.setViewVisibility(
                            R.id.a0_w_26_flipper_down,
                            if (currentPage == 1) View.VISIBLE else View.GONE
                        )
                        views.setDisplayedChild(R.id.a0_w_23_flipper_up, currentPage)
                        views.setDisplayedChild(R.id.a0_w_26_flipper_down, currentPage)

                        applyFixedDotsColors(views, activePage = currentPage)
                        views.setOnClickPendingIntent(
                            R.id.a0_w_29_fixed_dots_box,
                            buildDotsTogglePendingIntent(context, widgetId)
                        )
                        views.setOnClickPendingIntent(R.id.a0_w_21_combined_settings, settingsPi)
                        views.setOnClickPendingIntent(R.id.a0_w_33_header_refresh, refreshPi)

                        bindActiveSwipeSensor(
                            context = context,
                            views = views,
                            widgetId = widgetId,
                            activePage = currentPage,
                            token = token
                        )
                        manager.updateAppWidget(widgetId, views)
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
                            views.setViewVisibility(R.id.a0_w_33_header_refresh, View.VISIBLE)
                            views.setOnClickPendingIntent(R.id.a0_w_33_header_refresh, refreshPi)
                        }
                        views.setOnClickPendingIntent(R.id.a0_w_08_btn_settings, settingsPi)
                        manager.updateAppWidget(widgetId, views)
                    }
                }
                saveMode(context, widgetId, targetMode)
            }
        }

        private fun showRefreshingState(context: Context) {
            val cfg = StatusRepository.loadSettings(context)
            if (cfg.serverUrl.isEmpty()) return

            val ids = getActiveWidgetIds(context)
            if (ids.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)
            val prevData = latestRenderedStatus ?: StatusRepository.loadCachedStatus(context, markStale = false)

            isRefreshingOverlayActive = true
            for (widgetId in ids) {
                when (getSavedMode(context, widgetId)) {
                    MODE_PAGER -> {
                        if (prevData != null) {
                            val rv = RemoteViews(context.packageName, R.layout.a0_widget_card)
                            setFlipperPageBitmaps(
                                context = context,
                                views = rv,
                                widgetId = widgetId,
                                data = prevData,
                                loeGroup = cfg.loeGroup,
                                isRefreshing = true
                            )
                            manager.partiallyUpdateAppWidget(widgetId, rv)
                        }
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
            clearAllSavedModes(context)
            cachedFlipperBitmaps.clear()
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
