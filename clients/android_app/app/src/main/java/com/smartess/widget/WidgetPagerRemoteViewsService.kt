package com.smartess.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import android.widget.RemoteViewsService

class WidgetPagerRemoteViewsService : RemoteViewsService() {

    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        return PagerViewsFactory(applicationContext, intent)
    }

    private class PagerViewsFactory(
        private val context: Context,
        intent: Intent
    ) : RemoteViewsFactory {

        private val appWidgetId: Int = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        )

        @Volatile
        private var cachedStatus: InverterStatus? = null

        @Volatile
        private var loeGroup: String = ""

        override fun onCreate() {
            reloadFromLocalState()
        }

        override fun onDataSetChanged() {
            reloadFromLocalState()
        }

        private fun reloadFromLocalState() {
            val cfg = StatusRepository.loadSettings(context)
            loeGroup = cfg.loeGroup
            cachedStatus = SmartEssWidgetProvider.latestRenderedStatus
                ?: StatusRepository.loadCachedStatus(context, markStale = false)
                ?: StatusRepository.fetchStatus(context, forceRefresh = false)
        }

        override fun onDestroy() {
            cachedStatus = null
        }

        override fun getCount(): Int {
            return if (loeGroup.isNotEmpty()) 2 else 1
        }

        override fun getViewAt(position: Int): RemoteViews {
            val data = cachedStatus ?: StatusRepository.fetchStatus(context, forceRefresh = false)
            val isRefreshing = SmartEssWidgetProvider.isRefreshingOverlayActive

            val bitmap = WidgetPageRenderer.renderPageBitmap(
                context = context,
                appWidgetId = appWidgetId,
                pageIndex = position,
                data = data,
                loeGroup = loeGroup,
                isRefreshing = isRefreshing
            )

            val views = RemoteViews(context.packageName, R.layout.item_widget_page)
            views.setImageViewBitmap(R.id.page_card_img, bitmap)

            views.setOnClickFillInIntent(
                R.id.page_hotspot_refresh,
                Intent()
                    .putExtra(SmartEssWidgetProvider.EXTRA_CLICK_TARGET, "refresh")
                    .putExtra(SmartEssWidgetProvider.EXTRA_ACTIVE_PAGE, position)
            )
            views.setOnClickFillInIntent(
                R.id.page_hotspot_settings,
                Intent().putExtra(SmartEssWidgetProvider.EXTRA_CLICK_TARGET, "settings")
            )
            views.setOnClickFillInIntent(
                R.id.page_hotspot_dots,
                Intent()
                    .putExtra(SmartEssWidgetProvider.EXTRA_CLICK_TARGET, "flip")
                    .putExtra(SmartEssWidgetProvider.EXTRA_NEXT_PAGE, if (position == 0) 1 else 0)
            )
            return views
        }

        override fun getLoadingView(): RemoteViews {
            // Повертаємо порожній прозорий фрейм без тексту "Loading...", щоб при свайпі не було мерехтіння
            return RemoteViews(context.packageName, R.layout.item_widget_page)
        }

        override fun getViewTypeCount(): Int = 1

        override fun getItemId(position: Int): Long = position.toLong()

        override fun hasStableIds(): Boolean = true
    }
}
