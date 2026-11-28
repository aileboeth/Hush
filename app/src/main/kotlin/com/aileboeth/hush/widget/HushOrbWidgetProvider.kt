package com.aileboeth.hush.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent

/**
 * 1x1 single-cell desktop widget providing a tactile one-tap cleanup orb with live RAM readout,
 * native indeterminate spinning animation while cleaning, and a 10-second celebratory result view.
 */
class HushOrbWidgetProvider : AppWidgetProvider() {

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
        HushWidgetUpdater.renderOrbWidgets(context, appWidgetIds)
        val job = HushWidgetUpdater.triggerSilentSync(context)
        HushWidgetUpdater.bindBroadcastToJob(this, job)
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        HushWidgetUpdater.renderOrbWidgets(context)
    }
}
