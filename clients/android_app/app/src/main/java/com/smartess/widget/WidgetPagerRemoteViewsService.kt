package com.smartess.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import android.widget.RemoteViewsService

/**
 * Прозорий сенсор вертикального свайпу для віджета:
 * - Для напрямку "up" (stackFromBottom="false", активна Сторінка 1):
 *   позиція 0 — прозорий спейсер відпочинку (тап = оновлення даних),
 *   позиція 1 — тригер за нижнім краєм (при свайпі вгору викликає SwipeSensorProvider -> flip на Сторінку 2).
 * - Для напрямку "down" (stackFromBottom="true", активна Сторінка 2):
 *   позиція 1 — прозорий спейсер відпочинку внизу (тап = оновлення даних),
 *   позиція 0 — тригер за верхнім краєм (при свайпі вниз викликає SwipeSensorProvider -> flip на Сторінку 1).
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
            val views = RemoteViews(context.packageName, R.layout.item_widget_page)
            val isUpSensor = direction != "down"
            val isRestItem = (isUpSensor && position == 0) || (!isUpSensor && position == 1)
            val activePage = if (isUpSensor) 0 else 1
            val targetPage = if (isUpSensor) 1 else 0
            val token = SmartEssWidgetProvider.getCurrentSensorToken(appWidgetId, initialToken)

            if (isRestItem) {
                views.setImageViewBitmap(
                    R.id.page_card_img,
                    WidgetPageRenderer.renderSensorRestSpacerBitmap(context, appWidgetId)
                )
                views.setImageViewBitmap(R.id.page_swipe_probe, null)
                views.setOnClickFillInIntent(
                    R.id.page_hotspot_refresh,
                    Intent()
                        .putExtra(SmartEssWidgetProvider.EXTRA_CLICK_TARGET, "refresh")
                        .putExtra(SmartEssWidgetProvider.EXTRA_ACTIVE_PAGE, activePage)
                )
            } else {
                views.setImageViewBitmap(
                    R.id.page_card_img,
                    WidgetPageRenderer.renderSensorTriggerSpacerBitmap()
                )
                val triggerUri = Uri.parse(
                    "content://${SwipeSensorProvider.AUTHORITY}/flip/$appWidgetId/$targetPage/$token"
                )
                SmartEssWidgetProvider.grantSwipeUriToLaunchers(context, triggerUri)
                views.setImageViewUri(R.id.page_swipe_probe, triggerUri)
                views.setOnClickFillInIntent(
                    R.id.page_hotspot_refresh,
                    Intent()
                        .putExtra(SmartEssWidgetProvider.EXTRA_CLICK_TARGET, "flip")
                        .putExtra(SmartEssWidgetProvider.EXTRA_NEXT_PAGE, targetPage)
                )
            }
            return views
        }

        override fun getLoadingView(): RemoteViews {
            // Високий 1200dp loading-speйсер гарантує, що під час ініціалізації ListView ніколи
            // не змонтує другий (тригерний) елемент і не запустить автоперегортання!
            return RemoteViews(context.packageName, R.layout.item_sensor_loading)
        }

        override fun getViewTypeCount(): Int = 1

        override fun getItemId(position: Int): Long = position.toLong()

        override fun hasStableIds(): Boolean = true
    }
}
