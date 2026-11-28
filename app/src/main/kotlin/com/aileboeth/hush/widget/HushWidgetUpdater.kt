package com.aileboeth.hush.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import com.aileboeth.hush.HushApplication
import com.aileboeth.hush.MainActivity
import com.aileboeth.hush.R
import com.aileboeth.hush.contract.HushLog
import com.aileboeth.hush.contract.RuleCleanupResult
import com.aileboeth.hush.design.formatMemoryKb
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Central state cache, RemoteViews renderer, and external-trigger coordinator for Hush home screen
 * widgets, Quick Settings Tile, and launcher shortcut.
 */
object HushWidgetUpdater {

    const val ACTION_CLEAN_NOW: String = "com.aileboeth.hush.widget.ACTION_CLEAN_NOW"
    const val ACTION_REFRESH: String = "com.aileboeth.hush.widget.ACTION_REFRESH"

    private const val PREFS_NAME = "hush_widget_snapshot"
    private const val KEY_IS_ONLINE = "is_online"
    private const val KEY_MEM_AVAILABLE_KB = "mem_available_kb"
    private const val KEY_MEM_TOTAL_KB = "mem_total_kb"
    private const val KEY_TODAY_FREED_KB = "today_freed_kb"
    private const val KEY_MANAGED_COUNT = "managed_count"
    private const val KEY_STATUS_HINT = "status_hint"
    private const val KEY_STATUS_HINT_AT_MS = "status_hint_at_ms"
    private const val KEY_UPDATED_AT_MS = "updated_at_ms"

    private const val STATUS_HINT_TTL_MS = 60_000L
    private const val BROADCAST_MAX_WAIT_MS = 8_500L

    private const val REQ_OPEN_APP = 1001
    private const val REQ_COMPACT_CLEAN = 1002
    private const val REQ_PANEL_CLEAN = 1003
    private const val REQ_PANEL_REFRESH = 1004

    private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isCleaning = AtomicBoolean(false)
    private val isRefreshing = AtomicBoolean(false)
    private val isSilentSyncing = AtomicBoolean(false)

    @Volatile
    private var lastToast: Toast? = null

    internal data class WidgetSnapshot(
        val isOnline: Boolean = false,
        val memAvailableKb: Long = 0L,
        val memTotalKb: Long = 0L,
        val todayFreedKb: Long = 0L,
        val managedCount: Int = 0,
        val statusHint: String = "",
        val statusHintAtMs: Long = 0L,
        val updatedAtMs: Long = 0L,
    ) {
        fun activeHint(nowMs: Long = System.currentTimeMillis()): String {
            if (statusHint.isBlank()) return ""
            val age = nowMs - statusHintAtMs
            return if (age in 0L..STATUS_HINT_TTL_MS) statusHint else ""
        }
    }

    /**
     * Persists the latest daemon snapshot and pushes updated RemoteViews to every placed
     * Compact (2x1) and Panel (4x2) widget.
     */
    fun refreshAll(
        context: Context,
        isOnline: Boolean,
        memAvailableKb: Long,
        memTotalKb: Long,
        todayFreedKb: Long,
        managedCount: Int,
        statusHint: String? = null,
    ) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        val prev = readSnapshot(appContext)

        val resolvedHint: String
        val resolvedHintAt: Long
        if (!statusHint.isNullOrBlank()) {
            resolvedHint = statusHint.trim()
            resolvedHintAt = now
        } else if (isOnline && prev.activeHint(now).isNotBlank()) {
            // Preserve a recent cleanup hint briefly across periodic live RAM polls.
            resolvedHint = prev.statusHint
            resolvedHintAt = prev.statusHintAtMs
        } else {
            resolvedHint = ""
            resolvedHintAt = 0L
        }

        val snapshot = WidgetSnapshot(
            isOnline = isOnline,
            memAvailableKb = memAvailableKb.coerceAtLeast(0L),
            memTotalKb = memTotalKb.coerceAtLeast(0L),
            todayFreedKb = todayFreedKb.coerceAtLeast(0L),
            managedCount = managedCount.coerceAtLeast(0),
            statusHint = resolvedHint,
            statusHintAtMs = resolvedHintAt,
            updatedAtMs = now,
        )
        writeSnapshot(appContext, snapshot)
        renderAll(appContext, snapshot)

        if (prev.isOnline != isOnline) {
            requestTileRefresh(appContext)
        }
    }

    /**
     * Formats a concise Chinese summary suitable for Toast feedback and in-app notices.
     */
    fun formatRuleResultSummary(result: RuleCleanupResult): String {
        val total = result.totalAffectedCount
        if (total <= 0) {
            return if (result.skippedAudioCount > 0) {
                "后台已很干净（跳过 ${result.skippedAudioCount} 个音频）"
            } else {
                "当前没有需要清理的后台应用"
            }
        }
        return buildString {
            append("已清理 ")
            append(total)
            append(" 项")
            if (result.freedKb > 0L) {
                append(" · 释放 ")
                append(formatMemoryKb(result.freedKb))
            }
            if (result.skippedAudioCount > 0) {
                append("（跳过 ")
                append(result.skippedAudioCount)
                append(" 个音频）")
            }
        }
    }

    /**
     * Prompts the launcher (Android 8.0+) to pin the 2x1 compact cleanup widget.
     * Returns false if the launcher does not support programmatic pinning.
     */
    fun requestPinCompactWidget(context: Context): Boolean =
        requestPinWidget(context, HushQuickCleanWidgetProvider::class.java)

    /**
     * Prompts the launcher (Android 8.0+) to pin the 4x2 memory & quick-clean panel widget.
     * Returns false if the launcher does not support programmatic pinning.
     */
    fun requestPinPanelWidget(context: Context): Boolean =
        requestPinWidget(context, HushPanelWidgetProvider::class.java)

    private fun requestPinWidget(context: Context, providerClass: Class<*>): Boolean {
        return runCatching {
            val manager = AppWidgetManager.getInstance(context) ?: return false
            if (!manager.isRequestPinAppWidgetSupported) return false
            val provider = ComponentName(context, providerClass)
            manager.requestPinAppWidget(provider, null, null)
        }.getOrDefault(false)
    }

    /**
     * Ultra-compact summary tailored for narrow 2x1 widgets and Quick Settings Tile subtitles.
     */
    internal fun formatShortHint(result: RuleCleanupResult): String {
        val total = result.totalAffectedCount
        if (total <= 0) {
            return if (result.skippedAudioCount > 0) {
                "已干净 · 跳过 ${result.skippedAudioCount} 音频"
            } else {
                "后台已很干净"
            }
        }
        return if (result.freedKb > 0L) {
            "释放 ${formatMemoryKb(result.freedKb)} · $total 项"
        } else {
            "已清理 $total 项"
        }
    }

    internal fun isCleaningNow(): Boolean = isCleaning.get()

    internal fun readSnapshot(context: Context): WidgetSnapshot {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return WidgetSnapshot(
            isOnline = prefs.getBoolean(KEY_IS_ONLINE, false),
            memAvailableKb = prefs.getLong(KEY_MEM_AVAILABLE_KB, 0L),
            memTotalKb = prefs.getLong(KEY_MEM_TOTAL_KB, 0L),
            todayFreedKb = prefs.getLong(KEY_TODAY_FREED_KB, 0L),
            managedCount = prefs.getInt(KEY_MANAGED_COUNT, 0),
            statusHint = prefs.getString(KEY_STATUS_HINT, "").orEmpty(),
            statusHintAtMs = prefs.getLong(KEY_STATUS_HINT_AT_MS, 0L),
            updatedAtMs = prefs.getLong(KEY_UPDATED_AT_MS, 0L),
        )
    }

    private fun writeSnapshot(context: Context, snapshot: WidgetSnapshot) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_IS_ONLINE, snapshot.isOnline)
            .putLong(KEY_MEM_AVAILABLE_KB, snapshot.memAvailableKb)
            .putLong(KEY_MEM_TOTAL_KB, snapshot.memTotalKb)
            .putLong(KEY_TODAY_FREED_KB, snapshot.todayFreedKb)
            .putInt(KEY_MANAGED_COUNT, snapshot.managedCount)
            .putString(KEY_STATUS_HINT, snapshot.statusHint)
            .putLong(KEY_STATUS_HINT_AT_MS, snapshot.statusHintAtMs)
            .putLong(KEY_UPDATED_AT_MS, snapshot.updatedAtMs)
            .apply()
    }

    internal fun renderCompactWidgets(context: Context, appWidgetIds: IntArray? = null) {
        val appContext = context.applicationContext
        val manager = AppWidgetManager.getInstance(appContext) ?: return
        val ids = appWidgetIds ?: manager.getAppWidgetIds(
            ComponentName(appContext, HushQuickCleanWidgetProvider::class.java),
        )
        if (ids.isEmpty()) return
        val views = buildCompactRemoteViews(appContext, readSnapshot(appContext))
        runCatching { manager.updateAppWidget(ids, views) }
    }

    internal fun renderPanelWidgets(context: Context, appWidgetIds: IntArray? = null) {
        val appContext = context.applicationContext
        val manager = AppWidgetManager.getInstance(appContext) ?: return
        val ids = appWidgetIds ?: manager.getAppWidgetIds(
            ComponentName(appContext, HushPanelWidgetProvider::class.java),
        )
        if (ids.isEmpty()) return
        val views = buildPanelRemoteViews(appContext, readSnapshot(appContext))
        runCatching { manager.updateAppWidget(ids, views) }
    }

    internal fun renderAllFromCache(context: Context) {
        val appContext = context.applicationContext
        renderAll(appContext, readSnapshot(appContext))
    }

    private fun renderAll(context: Context, snapshot: WidgetSnapshot) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val compactIds = manager.getAppWidgetIds(
            ComponentName(context, HushQuickCleanWidgetProvider::class.java),
        )
        if (compactIds.isNotEmpty()) {
            val compactViews = buildCompactRemoteViews(context, snapshot)
            runCatching { manager.updateAppWidget(compactIds, compactViews) }
        }
        val panelIds = manager.getAppWidgetIds(
            ComponentName(context, HushPanelWidgetProvider::class.java),
        )
        if (panelIds.isNotEmpty()) {
            val panelViews = buildPanelRemoteViews(context, snapshot)
            runCatching { manager.updateAppWidget(panelIds, panelViews) }
        }
    }

    private fun buildCompactRemoteViews(context: Context, snapshot: WidgetSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_hush_compact)
        val cleaning = isCleaning.get()

        views.setImageViewResource(
            R.id.widget_compact_dot,
            if (snapshot.isOnline) R.drawable.widget_dot_green else R.drawable.widget_dot_gray,
        )

        val ramText = when {
            snapshot.isOnline && snapshot.memAvailableKb > 0L -> formatMemoryKb(snapshot.memAvailableKb)
            snapshot.isOnline -> context.getString(R.string.widget_status_online)
            else -> context.getString(R.string.widget_pending_activation)
        }
        views.setTextViewText(R.id.widget_compact_ram, ramText)

        val hintText = when {
            cleaning -> context.getString(R.string.widget_cleaning)
            else -> snapshot.activeHint()
        }
        if (hintText.isNotBlank()) {
            views.setViewVisibility(R.id.widget_compact_hint, View.VISIBLE)
            views.setTextViewText(R.id.widget_compact_hint, hintText)
        } else {
            views.setViewVisibility(R.id.widget_compact_hint, View.GONE)
        }

        if (cleaning) {
            views.setTextViewText(
                R.id.widget_compact_clean_btn,
                context.getString(R.string.widget_cleaning),
            )
            views.setInt(
                R.id.widget_compact_clean_btn,
                "setBackgroundResource",
                R.drawable.widget_btn_muted_bg,
            )
            views.setColor(
                R.id.widget_compact_clean_btn,
                "setTextColor",
                R.color.widget_btn_muted_text,
            )
        } else {
            views.setTextViewText(
                R.id.widget_compact_clean_btn,
                context.getString(R.string.widget_clean_now_short),
            )
            views.setInt(
                R.id.widget_compact_clean_btn,
                "setBackgroundResource",
                R.drawable.widget_btn_bg,
            )
            views.setColor(
                R.id.widget_compact_clean_btn,
                "setTextColor",
                R.color.widget_accent_blue_text,
            )
        }

        views.setOnClickPendingIntent(R.id.widget_compact_info, openAppPendingIntent(context))
        views.setOnClickPendingIntent(
            R.id.widget_compact_clean_btn,
            actionPendingIntent(
                context = context,
                providerClass = HushQuickCleanWidgetProvider::class.java,
                action = ACTION_CLEAN_NOW,
                requestCode = REQ_COMPACT_CLEAN,
            ),
        )
        return views
    }

    private fun buildPanelRemoteViews(context: Context, snapshot: WidgetSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_hush_panel)
        val cleaning = isCleaning.get()
        val refreshing = isRefreshing.get()

        views.setImageViewResource(
            R.id.widget_panel_dot,
            if (snapshot.isOnline) R.drawable.widget_dot_green else R.drawable.widget_dot_gray,
        )

        when {
            refreshing -> {
                views.setTextViewText(
                    R.id.widget_panel_status_pill,
                    context.getString(R.string.widget_refreshing),
                )
                views.setInt(
                    R.id.widget_panel_status_pill,
                    "setBackgroundResource",
                    R.drawable.widget_pill_offline_bg,
                )
                views.setColor(
                    R.id.widget_panel_status_pill,
                    "setTextColor",
                    R.color.widget_pill_offline_text,
                )
            }
            snapshot.isOnline -> {
                views.setTextViewText(
                    R.id.widget_panel_status_pill,
                    context.getString(R.string.widget_status_online),
                )
                views.setInt(
                    R.id.widget_panel_status_pill,
                    "setBackgroundResource",
                    R.drawable.widget_pill_online_bg,
                )
                views.setColor(
                    R.id.widget_panel_status_pill,
                    "setTextColor",
                    R.color.widget_pill_online_text,
                )
            }
            else -> {
                views.setTextViewText(
                    R.id.widget_panel_status_pill,
                    context.getString(R.string.widget_status_offline),
                )
                views.setInt(
                    R.id.widget_panel_status_pill,
                    "setBackgroundResource",
                    R.drawable.widget_pill_offline_bg,
                )
                views.setColor(
                    R.id.widget_panel_status_pill,
                    "setTextColor",
                    R.color.widget_pill_offline_text,
                )
            }
        }

        val ramText = if (snapshot.isOnline && snapshot.memAvailableKb > 0L) {
            formatMemoryKb(snapshot.memAvailableKb)
        } else {
            context.getString(R.string.widget_placeholder_dash)
        }
        views.setTextViewText(R.id.widget_panel_ram_value, ramText)

        val activeHint = snapshot.activeHint()
        when {
            cleaning -> {
                views.setViewVisibility(R.id.widget_panel_sub_hint, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_panel_sub_hint,
                    context.getString(R.string.widget_cleaning),
                )
                views.setColor(
                    R.id.widget_panel_sub_hint,
                    "setTextColor",
                    R.color.widget_hint_text,
                )
            }
            activeHint.isNotBlank() -> {
                views.setViewVisibility(R.id.widget_panel_sub_hint, View.VISIBLE)
                views.setTextViewText(R.id.widget_panel_sub_hint, activeHint)
                views.setColor(
                    R.id.widget_panel_sub_hint,
                    "setTextColor",
                    R.color.widget_hint_text,
                )
            }
            snapshot.isOnline && snapshot.memTotalKb > 0L -> {
                views.setViewVisibility(R.id.widget_panel_sub_hint, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_panel_sub_hint,
                    "共 ${formatMemoryKb(snapshot.memTotalKb)}",
                )
                views.setColor(
                    R.id.widget_panel_sub_hint,
                    "setTextColor",
                    R.color.widget_text_tertiary,
                )
            }
            !snapshot.isOnline -> {
                views.setViewVisibility(R.id.widget_panel_sub_hint, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_panel_sub_hint,
                    context.getString(R.string.widget_pending_activation),
                )
                views.setColor(
                    R.id.widget_panel_sub_hint,
                    "setTextColor",
                    R.color.widget_text_tertiary,
                )
            }
            else -> {
                views.setViewVisibility(R.id.widget_panel_sub_hint, View.GONE)
            }
        }

        val freedText = if (snapshot.todayFreedKb > 0L) {
            formatMemoryKb(snapshot.todayFreedKb)
        } else {
            context.getString(R.string.widget_placeholder_zero_mb)
        }
        views.setTextViewText(R.id.widget_panel_freed_value, freedText)
        views.setTextViewText(
            R.id.widget_panel_managed_value,
            "${snapshot.managedCount.coerceAtLeast(0)} 个",
        )

        if (cleaning) {
            views.setTextViewText(
                R.id.widget_panel_clean_btn,
                context.getString(R.string.widget_cleaning),
            )
            views.setInt(
                R.id.widget_panel_clean_btn,
                "setBackgroundResource",
                R.drawable.widget_btn_muted_bg,
            )
            views.setColor(
                R.id.widget_panel_clean_btn,
                "setTextColor",
                R.color.widget_btn_muted_text,
            )
        } else {
            views.setTextViewText(
                R.id.widget_panel_clean_btn,
                context.getString(R.string.widget_clean_now_full),
            )
            views.setInt(
                R.id.widget_panel_clean_btn,
                "setBackgroundResource",
                R.drawable.widget_btn_bg,
            )
            views.setColor(
                R.id.widget_panel_clean_btn,
                "setTextColor",
                R.color.widget_accent_blue_text,
            )
        }

        val openAppPi = openAppPendingIntent(context)
        views.setOnClickPendingIntent(R.id.widget_panel_header_info, openAppPi)
        views.setOnClickPendingIntent(R.id.widget_panel_metrics, openAppPi)
        views.setOnClickPendingIntent(
            R.id.widget_panel_refresh_btn,
            actionPendingIntent(
                context = context,
                providerClass = HushPanelWidgetProvider::class.java,
                action = ACTION_REFRESH,
                requestCode = REQ_PANEL_REFRESH,
            ),
        )
        views.setOnClickPendingIntent(
            R.id.widget_panel_clean_btn,
            actionPendingIntent(
                context = context,
                providerClass = HushPanelWidgetProvider::class.java,
                action = ACTION_CLEAN_NOW,
                requestCode = REQ_PANEL_CLEAN,
            ),
        )
        return views
    }

    private fun openAppPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            REQ_OPEN_APP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun actionPendingIntent(
        context: Context,
        providerClass: Class<*>,
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(context, providerClass).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Executes rule-based background cleanup via [HushApplication.store] without launching the UI.
     * Shared across home widgets, Quick Settings Tile, and launcher shortcut.
     */
    internal fun triggerExternalClean(
        context: Context,
        showStartedToast: Boolean = false,
        onComplete: ((Result<RuleCleanupResult>) -> Unit)? = null,
    ): Job? {
        val appContext = context.applicationContext
        if (!isCleaning.compareAndSet(false, true)) {
            showToast(appContext, appContext.getString(R.string.widget_toast_already_cleaning))
            return null
        }

        renderAllFromCache(appContext)
        if (showStartedToast) {
            showToast(appContext, appContext.getString(R.string.widget_toast_cleaning_started))
        }

        return widgetScope.launch {
            val result = try {
                val app = appContext as? HushApplication
                if (app == null) {
                    Result.failure(IllegalStateException("无法获取 Hush 运行实例"))
                } else {
                    app.store.runRulesNowFromExternal()
                }
            } catch (t: Throwable) {
                HushLog.e("Widget", "External rule cleanup failed", t)
                Result.failure(t)
            } finally {
                isCleaning.set(false)
            }

            result.fold(
                onSuccess = { res ->
                    val summary = formatRuleResultSummary(res)
                    val shortHint = formatShortHint(res)
                    val updated = readSnapshot(appContext).copy(
                        isOnline = true,
                        statusHint = shortHint,
                        statusHintAtMs = System.currentTimeMillis(),
                    )
                    writeSnapshot(appContext, updated)
                    renderAll(appContext, updated)
                    requestTileRefresh(appContext)
                    showToast(appContext, summary)
                },
                onFailure = { err ->
                    val liveOnline = (appContext as? HushApplication)
                        ?.store?.uiState?.value?.daemonStatus is com.aileboeth.hush.contract.DaemonStatus.Running
                    if (!liveOnline) {
                        val offlineSnap = readSnapshot(appContext).copy(
                            isOnline = false,
                            statusHint = "",
                            statusHintAtMs = 0L,
                        )
                        writeSnapshot(appContext, offlineSnap)
                        renderAll(appContext, offlineSnap)
                    } else {
                        renderAllFromCache(appContext)
                    }
                    requestTileRefresh(appContext)
                    val message = err.message?.takeIf { it.isNotBlank() }
                        ?: appContext.getString(R.string.widget_toast_offline)
                    showToast(appContext, message, longDuration = true)
                },
            )

            onComplete?.invoke(result)
        }
    }

    /**
     * User-initiated refresh from the 4x2 panel widget's top-right refresh button.
     */
    internal fun triggerExternalRefresh(context: Context): Job? {
        val appContext = context.applicationContext
        if (isCleaning.get()) return null
        if (!isRefreshing.compareAndSet(false, true)) return null

        renderAllFromCache(appContext)
        return widgetScope.launch {
            val online = try {
                val app = appContext as? HushApplication
                app?.store?.refreshForWidget() ?: false
            } catch (t: Throwable) {
                HushLog.e("Widget", "Widget manual refresh failed", t)
                false
            } finally {
                isRefreshing.set(false)
            }

            if (!online) {
                val offlineSnap = readSnapshot(appContext).copy(
                    isOnline = false,
                    statusHint = "",
                    statusHintAtMs = 0L,
                )
                writeSnapshot(appContext, offlineSnap)
                renderAll(appContext, offlineSnap)
                requestTileRefresh(appContext)
                showToast(appContext, appContext.getString(R.string.widget_toast_offline))
            } else {
                renderAllFromCache(appContext)
                requestTileRefresh(appContext)
            }
        }
    }

    /**
     * Silent background sync triggered by periodic `onUpdate()` or Quick Settings tile listening.
     */
    internal fun triggerSilentSync(
        context: Context,
        onFinished: ((Boolean) -> Unit)? = null,
    ): Job? {
        val appContext = context.applicationContext
        if (isCleaning.get() || isRefreshing.get()) return null
        if (!isSilentSyncing.compareAndSet(false, true)) return null

        return widgetScope.launch {
            val online = try {
                val app = appContext as? HushApplication
                app?.store?.refreshForWidget() ?: false
            } catch (t: Throwable) {
                HushLog.e("Widget", "Widget silent sync failed", t)
                false
            } finally {
                isSilentSyncing.set(false)
            }
            onFinished?.invoke(online)
        }
    }

    /**
     * Keeps a BroadcastReceiver alive via [BroadcastReceiver.goAsync] while [job] runs,
     * guaranteeing [BroadcastReceiver.PendingResult.finish] is always called before Android's
     * broadcast ANR window expires.
     */
    internal fun bindBroadcastToJob(
        receiver: BroadcastReceiver,
        job: Job?,
        maxWaitMs: Long = BROADCAST_MAX_WAIT_MS,
    ) {
        if (job == null) return
        val pendingResult = receiver.goAsync() ?: return
        widgetScope.launch {
            try {
                withTimeoutOrNull(maxWaitMs) {
                    job.join()
                }
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    internal fun showToast(context: Context, message: String, longDuration: Boolean = false) {
        if (message.isBlank()) return
        val appContext = context.applicationContext
        mainHandler.post {
            runCatching {
                lastToast?.cancel()
                val duration = if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                Toast.makeText(appContext, message, duration).also {
                    lastToast = it
                    it.show()
                }
            }
        }
    }

    internal fun postOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun requestTileRefresh(context: Context) {
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, HushCleanTileService::class.java),
            )
        }
    }
}
