package com.smartess.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import android.widget.RemoteViewsService

/**
 * Резервний RemoteViewsService-сенсор свайпу для пристроїв із Android 8–11 (API 26–30).
 * На Android 12+ (API 31+, включно з Xiaomi HyperOS / MIUI 13+) використовується прямий
 * синхронний RemoteCollectionItems без сервісних з'єднань.
 */
class WidgetPagerRemoteViewsService : RemoteViewsService() {

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        return SwipeSensorViewsFactory(applicationContext, intent)
    }

    private class SwipeSensorViewsFactory(
        private val context: Context,
        intent: Intent
    ) : RemoteViewsFactory {

        private val appWidgetId: Int = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        )
        private val direction: String =
            intent.getStringExtra(SmartEssWidgetProvider.EXTRA_SENSOR_DIRECTION) ?: "up"
        private val initialToken: Long =
            intent.getLongExtra(SmartEssWidgetProvider.EXTRA_SENSOR_TOKEN, 1L)

        override fun onCreate() {}

        override fun onDataSetChanged() {}

        override fun onDestroy() {}

        override fun getCount(): Int = 2

        override fun getViewAt(position: Int): RemoteViews {
            val isUpSensor = direction != "down"
            val isRestItem = (isUpSensor && position == 0) || (!isUpSensor && position == 1)
            val activePage = if (isUpSensor) 0 else 1
            val targetPage = if (isUpSensor) 1 else 0
            val token = SmartEssWidgetProvider.getCurrentSensorToken(context, appWidgetId, initialToken)

            return if (isRestItem) {
                SmartEssWidgetProvider.buildRestSensorItemViews(context, appWidgetId, activePage)
            } else {
                SmartEssWidgetProvider.buildTriggerSensorItemViews(
                    context = context,
                    widgetId = appWidgetId,
                    targetPage = targetPage,
                    token = token
                )
            }
        }

        override fun getLoadingView(): RemoteViews {
            return RemoteViews(context.packageName, R.layout.item_sensor_loading)
        }

        override fun getViewTypeCount(): Int = 1

        override fun getItemId(position: Int): Long = position.toLong()

        override fun hasStableIds(): Boolean = true
    }
}
