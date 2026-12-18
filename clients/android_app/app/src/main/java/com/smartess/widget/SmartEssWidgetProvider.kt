package com.smartess.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import java.util.Locale
import java.util.concurrent.Executors

class SmartEssWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync())
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_REFRESH -> {
                showRefreshingState(context)
                refreshAllWidgetsAsync(context, forceRefresh = true, pendingResult = goAsync())
                return
            }
            ACTION_PIN_SUCCESS -> {
                notifyPinConfirmed(context)
                refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync())
                return
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync())
                return
            }
        }
        super.onReceive(context, intent)
    }

    companion object {
        const val ACTION_REFRESH = "com.smartess.widget.ACTION_REFRESH"
        const val ACTION_PIN_SUCCESS = "com.smartess.widget.ACTION_PIN_SUCCESS"

        @Volatile
        var lastPinCallbackAtMs: Long = 0L

        private val executor = Executors.newSingleThreadExecutor()

        fun getActiveWidgetIds(context: Context): IntArray {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, SmartEssWidgetProvider::class.java)
            return manager.getAppWidgetIds(component)
        }

        private fun notifyPinConfirmed(context: Context) {
            lastPinCallbackAtMs = System.currentTimeMillis()
        }

        private fun buildSettingsPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                2001,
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
                2002,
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
                2003,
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
            val ids = getActiveWidgetIds(context)
            if (ids.isEmpty()) return

            val manager = AppWidgetManager.getInstance(context)
            val settingsPi = buildSettingsPendingIntent(context)
            val refreshPi = buildRefreshPendingIntent(context)
            val isUnconfigured = data.status == "UNCONFIGURED"
            val dotColor = parseSafeColor(data.colorHex)

            val gridText = "🔌 ${String.format(Locale.US, "%.1f", data.gridV)} В"

            for (widgetId in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_smartess_v2)
                views.setInt(R.id.v2_dot_glow, "setColorFilter", dotColor)
                views.setInt(R.id.v2_dot_core, "setColorFilter", dotColor)
                views.setTextViewText(R.id.v2_status_label, data.label)
                views.setViewVisibility(
                    R.id.v2_stale_badge,
                    if (data.isStale) View.VISIBLE else View.GONE
                )

                if (isUnconfigured) {
                    views.setTextViewText(R.id.v2_updated_time, "")
                    views.setTextViewText(R.id.v2_tile_load, "⚡ — Вт")
                    views.setTextViewText(R.id.v2_tile_battery, "🔋 —")
                    views.setTextViewText(R.id.v2_tile_grid, "🔌 — В")
                    views.setTextViewText(R.id.v2_tile_pv, "☀️ — Вт")
                    views.setOnClickPendingIntent(R.id.v2_widget_root, settingsPi)
                } else {
                    views.setTextViewText(
                        R.id.v2_updated_time,
                        if (data.updatedTimeShort != "--:--") data.updatedTimeShort else ""
                    )
                    views.setTextViewText(R.id.v2_tile_load, "⚡ ${data.loadW} Вт")
                    views.setTextViewText(R.id.v2_tile_battery, data.formatBatteryText())
                    views.setTextViewText(R.id.v2_tile_grid, gridText)
                    views.setTextViewText(R.id.v2_tile_pv, "☀️ ${data.pvW} Вт")
                    views.setOnClickPendingIntent(R.id.v2_widget_root, refreshPi)
                }

                views.setOnClickPendingIntent(R.id.v2_btn_settings, settingsPi)
                manager.updateAppWidget(widgetId, views)
            }
        }

        private fun showRefreshingState(context: Context) {
            val cfg = StatusRepository.loadSettings(context)
            if (cfg.serverUrl.isEmpty()) return

            val ids = getActiveWidgetIds(context)
            if (ids.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)

            for (widgetId in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_smartess_v2)
                views.setTextViewText(R.id.v2_status_label, "Оновлення...")
                manager.partiallyUpdateAppWidget(widgetId, views)
            }
        }

        fun triggerImmediateUpdate(context: Context, forceRefresh: Boolean = true) {
            refreshAllWidgetsAsync(context.applicationContext, forceRefresh, pendingResult = null)
        }

        private fun refreshAllWidgetsAsync(
            context: Context,
            forceRefresh: Boolean,
            pendingResult: BroadcastReceiver.PendingResult?
        ) {
            executor.execute {
                try {
                    val status = StatusRepository.fetchStatus(context, forceRefresh = forceRefresh)
                    renderStatusToWidgets(context, status)
                } finally {
                    pendingResult?.finish()
                }
            }
        }
    }
}
