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
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                refreshAllWidgetsAsync(context, forceRefresh = false, pendingResult = goAsync())
                return
            }
        }
        super.onReceive(context, intent)
    }

    companion object {
        const val ACTION_REFRESH = "com.smartess.widget.ACTION_REFRESH"
        private val executor = Executors.newSingleThreadExecutor()

        fun getActiveWidgetIds(context: Context): IntArray {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, SmartEssWidgetProvider::class.java)
            return manager.getAppWidgetIds(component)
        }

        private fun buildSettingsPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context,
                1001,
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
                1002,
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

            val gridText = "${String.format(Locale.US, "%.1f", data.gridV)} В"
            val batVoltageText = "${String.format(Locale.US, "%.1f", data.batV)} В"

            for (widgetId in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_smartess)
                views.setInt(R.id.iv_dot_glow, "setColorFilter", dotColor)
                views.setInt(R.id.iv_dot_core, "setColorFilter", dotColor)
                views.setTextViewText(R.id.tv_status_label, data.label)
                views.setViewVisibility(
                    R.id.tv_stale_badge,
                    if (data.isStale) View.VISIBLE else View.GONE
                )

                if (isUnconfigured) {
                    views.setTextViewText(R.id.tv_updated_time, "")
                    views.setTextViewText(R.id.tv_pv_power, "☀️ — Вт")
                    views.setTextViewText(R.id.tv_tile_load, "⚡ — Вт")
                    views.setTextViewText(R.id.tv_tile_battery, "🔋 —")
                    views.setTextViewText(R.id.tv_tile_grid, "— В")
                    views.setTextViewText(R.id.tv_tile_batv, "— В")
                    views.setOnClickPendingIntent(R.id.widget_root, settingsPi)
                } else {
                    views.setTextViewText(
                        R.id.tv_updated_time,
                        if (data.updatedTimeShort != "--:--") data.updatedTimeShort else ""
                    )
                    views.setTextViewText(R.id.tv_pv_power, "☀️ ${data.pvW} Вт")
                    views.setTextViewText(R.id.tv_tile_load, "⚡ ${data.loadW} Вт")
                    views.setTextViewText(R.id.tv_tile_battery, data.formatBatteryText())
                    views.setTextViewText(R.id.tv_tile_grid, gridText)
                    views.setTextViewText(R.id.tv_tile_batv, batVoltageText)
                    views.setOnClickPendingIntent(R.id.widget_root, refreshPi)
                }

                views.setOnClickPendingIntent(R.id.btn_settings, settingsPi)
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
                val views = RemoteViews(context.packageName, R.layout.widget_smartess)
                views.setTextViewText(R.id.tv_status_label, "Оновлення...")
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
