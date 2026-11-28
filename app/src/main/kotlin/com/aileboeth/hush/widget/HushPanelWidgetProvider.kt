package com.aileboeth.hush.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent

/**
 * 4x2 Apple-clean dashboard widget displaying live daemon status, available RAM, today's freed
 * memory, rule-managed app count, manual refresh button, and a full-width one-tap cleanup CTA.
 */
class HushPanelWidgetProvider : AppWidgetProvider() {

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
        HushWidgetUpdater.renderPanelWidgets(context, appWidgetIds)
        val job = HushWidgetUpdater.triggerSilentSync(context)
        HushWidgetUpdater.bindBroadcastToJob(this, job)
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        HushWidgetUpdater.renderPanelWidgets(context)
    }
}
