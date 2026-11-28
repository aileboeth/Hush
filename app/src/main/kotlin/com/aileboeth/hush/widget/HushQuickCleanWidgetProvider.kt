package com.aileboeth.hush.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent

/**
 * 2x1 compact home screen widget showing live daemon dot, available RAM, and a direct
 * one-tap rule cleanup button that runs in the background without opening the app.
 */
class HushQuickCleanWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            HushWidgetUpdater.ACTION_CLEAN_NOW -> {
                val job = HushWidgetUpdater.triggerExternalClean(context)
                HushWidgetUpdater.bindBroadcastToJob(this, job)
            }
            HushWidgetUpdater.ACTION_REFRESH -> {
                val job = HushWidgetUpdater.triggerExternalRefresh(context)
                HushWidgetUpdater.bindBroadcastToJob(this, job)
            }
            else -> super.onReceive(context, intent)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        HushWidgetUpdater.renderCompactWidgets(context, appWidgetIds)
        val job = HushWidgetUpdater.triggerSilentSync(context)
        HushWidgetUpdater.bindBroadcastToJob(this, job)
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        HushWidgetUpdater.renderCompactWidgets(context)
    }
}
