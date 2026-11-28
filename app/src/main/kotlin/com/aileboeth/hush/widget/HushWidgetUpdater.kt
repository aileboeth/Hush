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
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Central state cache, RemoteViews renderer, and external-trigger coordinator for Hush home screen
 * widgets (1x1 Orb, 2x1 Compact, 4x2 Panel), Quick Settings Tile, and launcher shortcut.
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
    private const val KEY_RESULT_UNTIL_MS = "result_until_ms"
    private const val KEY_RESULT_DETAIL_HINT = "result_detail_hint"
    private const val KEY_ORB_RESULT_LINE1 = "orb_result_line1"
    private const val KEY_ORB_RESULT_LINE2 = "orb_result_line2"

    private const val RESULT_CELEBRATION_MS = 10_000L
    private const val STATUS_HINT_TTL_MS = 60_000L
    private const val BROADCAST_MAX_WAIT_MS = 8_500L

    private const val REQ_OPEN_APP = 1001
    private const val REQ_COMPACT_CLEAN = 1002
    private const val REQ_PANEL_CLEAN = 1003
    private const val REQ_PANEL_REFRESH = 1004
    private const val REQ_ORB_CLEAN = 1005

    private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isCleaning = AtomicBoolean(false)
    private val isRefreshing = AtomicBoolean(false)
    private val isSilentSyncing = AtomicBoolean(false)

    private val celebrationLock = Any()
    private var clearCelebrationRunnable: Runnable? = null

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
        val resultUntilMs: Long = 0L,
        val resultDetailHint: String = "",
        val orbResultLine1: String = "",
        val orbResultLine2: String = "",
    ) {
        fun isShowingResult(nowMs: Long = System.currentTimeMillis()): Boolean =
            resultUntilMs > 0L && nowMs < resultUntilMs

        fun activeHint(nowMs: Long = System.currentTimeMillis()): String {
            if (isShowingResult(nowMs) && resultDetailHint.isNotBlank()) return resultDetailHint
            if (statusHint.isBlank()) return ""
            val age = nowMs - statusHintAtMs
            return if (age in 0L..STATUS_HINT_TTL_MS) statusHint else ""
        }
    }

    /**
     * Persists the latest daemon snapshot and pushes updated RemoteViews to every placed
     * Orb (1x1), Compact (2x1), and Panel (4x2) widget.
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
        val resolvedResultUntil: Long
        val resolvedDetailHint: String
        val resolvedOrbLine1: String
        val resolvedOrbLine2: String
        var shouldScheduleClear = false

        when {
            !isOnline -> {
                cancelCelebrationClear()
                resolvedHint = ""
                resolvedHintAt = 0L
                resolvedResultUntil = 0L
                resolvedDetailHint = ""
                resolvedOrbLine1 = ""
                resolvedOrbLine2 = ""
            }
            !statusHint.isNullOrBlank() -> {
                val trimmed = statusHint.trim()
                resolvedHint = trimmed
                resolvedHintAt = now
                resolvedResultUntil = now + RESULT_CELEBRATION_MS
                resolvedDetailHint = trimmed
                if (trimmed == prev.statusHint && prev.isShowingResult(now) && prev.orbResultLine1.isNotBlank()) {
                    resolvedOrbLine1 = prev.orbResultLine1
                    resolvedOrbLine2 = prev.orbResultLine2
                } else {
                    val (line1, line2) = deriveOrbResultFromHint(trimmed)
                    resolvedOrbLine1 = line1
                    resolvedOrbLine2 = line2
                }
                shouldScheduleClear = true
            }
            prev.isShowingResult(now) -> {
                // Preserve an active 10s cleanup celebration across live RAM updates.
                resolvedHint = prev.statusHint
                resolvedHintAt = prev.statusHintAtMs
                resolvedResultUntil = prev.resultUntilMs
                resolvedDetailHint = prev.resultDetailHint
                resolvedOrbLine1 = prev.orbResultLine1
                resolvedOrbLine2 = prev.orbResultLine2
            }
            prev.activeHint(now).isNotBlank() -> {
                resolvedHint = prev.statusHint
                resolvedHintAt = prev.statusHintAtMs
                resolvedResultUntil = 0L
                resolvedDetailHint = ""
                resolvedOrbLine1 = ""
                resolvedOrbLine2 = ""
            }
            else -> {
                resolvedHint = ""
                resolvedHintAt = 0L
                resolvedResultUntil = 0L
                resolvedDetailHint = ""
                resolvedOrbLine1 = ""
                resolvedOrbLine2 = ""
            }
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
            resultUntilMs = resolvedResultUntil,
            resultDetailHint = resolvedDetailHint,
            orbResultLine1 = resolvedOrbLine1,
            orbResultLine2 = resolvedOrbLine2,
        )
        writeSnapshot(appContext, snapshot)
        renderAll(appContext, snapshot)

        if (shouldScheduleClear) {
            scheduleCelebrationClear(appContext)
        }
        if (prev.isOnline != isOnline) {
            requestTileRefresh(appContext)
        }
    }

    /**
     * Formats a concise Chinese summary including cleaned app names suitable for Toast feedback
     * and in-app notices, e.g. `"已清理 抖音、淘宝、小红书 等 5 项 · 释放 1.24 GB"`.
     */
    fun formatRuleResultSummary(result: RuleCleanupResult): String {
        val total = result.totalAffectedCount
        if (total <= 0) {
            return if (result.skippedAudioCount > 0) {
                "后台已很干净（跳过 ${result.skippedAudioCount} 个音频）"
            } else {
                "后台已很干净"
            }
        }
        val labels = sanitizeLabels(result.cleanedLabels)
        return buildString {
            append("已清理 ")
            if (labels.isEmpty()) {
                append("$total 项")
            } else {
                val shown = labels.take(3)
                append(shown.joinToString("、"))
                if (total > shown.size) {
                    append(" 等 $total 项")
                }
            }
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
     * Prompts the launcher (Android 8.0+) to pin the 1x1 single-cell orb cleanup widget.
     * Returns false if the launcher does not support programmatic pinning.
     */
    fun requestPinOrbWidget(context: Context): Boolean =
        requestPinWidget(context, HushOrbWidgetProvider::class.java)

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
     * Compact cleaned-items banner text tailored for 2x1 / 4x2 widgets and Quick Settings Tile
     * subtitles, e.g. `"已清 抖音、淘宝 等 5 项 · +1.24 GB"`.
     */
    internal fun formatCleanedDetailHint(result: RuleCleanupResult): String {
        val total = result.totalAffectedCount
        if (total <= 0) {
            return if (result.skippedAudioCount > 0) {
                "后台已干净 · 跳过 ${result.skippedAudioCount} 音频"
            } else {
                "后台已很干净"
            }
        }
        val labels = sanitizeLabels(result.cleanedLabels)
        return buildString {
            append("已清 ")
            if (labels.isEmpty()) {
                append("$total 项")
            } else {
                val shown = labels.take(2)
                append(shown.joinToString("、"))
                if (total > shown.size) {
                    append(" 等 $total 项")
                }
            }
            if (result.freedKb > 0L) {
                append(" · +")
                append(formatMemoryKb(result.freedKb))
            }
        }
    }

    /**
     * Ultra-compact two-line result summary tailored for the 1x1 Orb widget celebration state:
     * line 1: `"+1.24G"` (or `"已清5项"` / `"已干净"`),
     * line 2: `"抖音等5项"` (or `"抖音"` / `"后台干净"`).
     */
    internal fun formatOrbResultLine(result: RuleCleanupResult): Pair<String, String> {
        val total = result.totalAffectedCount
        if (total <= 0) {
            val line2 = if (result.skippedAudioCount > 0) {
                "保${result.skippedAudioCount}音频"
            } else {
                "后台干净"
            }
            return "已干净" to line2
        }
        val line1 = if (result.freedKb > 0L) {
            "+${formatOrbFreedKb(result.freedKb)}"
        } else {
            "已清${total}项"
        }
        val firstLabel = sanitizeLabels(result.cleanedLabels).firstOrNull()
        val line2 = when {
            firstLabel != null && total > 1 -> "${trimOrbAppName(firstLabel, 4)}等${total}项"
            firstLabel != null -> trimOrbAppName(firstLabel, 6)
            else -> "已清${total}项"
        }
        return line1 to line2
    }

    internal fun formatShortHint(result: RuleCleanupResult): String = formatCleanedDetailHint(result)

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
            resultUntilMs = prefs.getLong(KEY_RESULT_UNTIL_MS, 0L),
            resultDetailHint = prefs.getString(KEY_RESULT_DETAIL_HINT, "").orEmpty(),
            orbResultLine1 = prefs.getString(KEY_ORB_RESULT_LINE1, "").orEmpty(),
            orbResultLine2 = prefs.getString(KEY_ORB_RESULT_LINE2, "").orEmpty(),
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
            .putLong(KEY_RESULT_UNTIL_MS, snapshot.resultUntilMs)
            .putString(KEY_RESULT_DETAIL_HINT, snapshot.resultDetailHint)
            .putString(KEY_ORB_RESULT_LINE1, snapshot.orbResultLine1)
            .putString(KEY_ORB_RESULT_LINE2, snapshot.orbResultLine2)
            .apply()
    }

    internal fun renderOrbWidgets(context: Context, appWidgetIds: IntArray? = null) {
        val appContext = context.applicationContext
        val manager = AppWidgetManager.getInstance(appContext) ?: return
        val ids = appWidgetIds ?: manager.getAppWidgetIds(
            ComponentName(appContext, HushOrbWidgetProvider::class.java),
        )
        if (ids.isEmpty()) return
        val views = buildOrbRemoteViews(appContext, readSnapshot(appContext))
        runCatching { manager.updateAppWidget(ids, views) }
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

        val orbIds = manager.getAppWidgetIds(
            ComponentName(context, HushOrbWidgetProvider::class.java),
        )
        if (orbIds.isNotEmpty()) {
            val orbViews = buildOrbRemoteViews(context, snapshot)
            runCatching { manager.updateAppWidget(orbIds, orbViews) }
        }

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

    private fun buildOrbRemoteViews(context: Context, snapshot: WidgetSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_hush_orb)
        val cleaning = isCleaning.get()
        val showingResult = !cleaning && snapshot.isShowingResult() && snapshot.orbResultLine1.isNotBlank()

        views.setImageViewResource(
            R.id.widget_orb_dot,
            if (snapshot.isOnline || showingResult) R.drawable.widget_dot_green else R.drawable.widget_dot_gray,
        )

        when {
            cleaning -> {
                views.setInt(R.id.widget_orb_root, "setBackgroundResource", R.drawable.widget_orb_card_bg)
                views.setInt(R.id.widget_orb_badge, "setBackgroundResource", R.drawable.widget_orb_cleaning_bg)
                views.setViewVisibility(R.id.widget_orb_icon, View.GONE)
                views.setViewVisibility(R.id.widget_orb_progress, View.VISIBLE)
                views.setTextViewText(R.id.widget_orb_primary, context.getString(R.string.widget_cleaning))
                views.setColor(R.id.widget_orb_primary, "setTextColor", R.color.widget_accent_blue)
                views.setViewVisibility(R.id.widget_orb_secondary, View.GONE)
            }
            showingResult -> {
                views.setInt(R.id.widget_orb_root, "setBackgroundResource", R.drawable.widget_orb_card_done_bg)
                views.setInt(R.id.widget_orb_badge, "setBackgroundResource", R.drawable.widget_orb_done_bg)
                views.setImageViewResource(R.id.widget_orb_icon, R.drawable.ic_widget_check)
                views.setViewVisibility(R.id.widget_orb_icon, View.VISIBLE)
                views.setViewVisibility(R.id.widget_orb_progress, View.GONE)
                views.setTextViewText(R.id.widget_orb_primary, snapshot.orbResultLine1)
                views.setColor(R.id.widget_orb_primary, "setTextColor", R.color.widget_done_green)
                if (snapshot.orbResultLine2.isNotBlank()) {
                    views.setViewVisibility(R.id.widget_orb_secondary, View.VISIBLE)
                    views.setTextViewText(R.id.widget_orb_secondary, snapshot.orbResultLine2)
                    views.setColor(R.id.widget_orb_secondary, "setTextColor", R.color.widget_text_secondary)
                } else {
                    views.setViewVisibility(R.id.widget_orb_secondary, View.GONE)
                }
            }
            else -> {
                views.setInt(R.id.widget_orb_root, "setBackgroundResource", R.drawable.widget_orb_card_bg)
                views.setInt(R.id.widget_orb_badge, "setBackgroundResource", R.drawable.widget_orb_circle_bg)
                views.setImageViewResource(R.id.widget_orb_icon, R.drawable.ic_tile_hush_clean)
                views.setViewVisibility(R.id.widget_orb_icon, View.VISIBLE)
                views.setViewVisibility(R.id.widget_orb_progress, View.GONE)

                val primaryText = when {
                    snapshot.isOnline && snapshot.memAvailableKb > 0L -> formatOrbRamKb(snapshot.memAvailableKb)
                    snapshot.isOnline -> context.getString(R.string.widget_status_online)
                    else -> context.getString(R.string.widget_pending_activation)
                }
                views.setTextViewText(R.id.widget_orb_primary, primaryText)
                views.setColor(R.id.widget_orb_primary, "setTextColor", R.color.widget_text_primary)
                views.setViewVisibility(R.id.widget_orb_secondary, View.VISIBLE)
                views.setTextViewText(R.id.widget_orb_secondary, context.getString(R.string.widget_clean_now_short))
                views.setColor(R.id.widget_orb_secondary, "setTextColor", R.color.widget_text_secondary)
            }
        }

        views.setOnClickPendingIntent(
            R.id.widget_orb_root,
            actionPendingIntent(
                context = context,
                providerClass = HushOrbWidgetProvider::class.java,
                action = ACTION_CLEAN_NOW,
                requestCode = REQ_ORB_CLEAN,
            ),
        )
        return views
    }

    private fun buildCompactRemoteViews(context: Context, snapshot: WidgetSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_hush_compact)
        val cleaning = isCleaning.get()
        val showingResult = !cleaning && snapshot.isShowingResult() && snapshot.resultDetailHint.isNotBlank()

        views.setInt(
            R.id.widget_compact_root,
            "setBackgroundResource",
            if (showingResult) R.drawable.widget_card_done_bg else R.drawable.widget_card_bg,
        )

        views.setImageViewResource(
            R.id.widget_compact_dot,
            if (snapshot.isOnline || showingResult) R.drawable.widget_dot_green else R.drawable.widget_dot_gray,
        )

        val ramText = when {
            snapshot.isOnline && snapshot.memAvailableKb > 0L -> formatMemoryKb(snapshot.memAvailableKb)
            snapshot.isOnline -> context.getString(R.string.widget_status_online)
            else -> context.getString(R.string.widget_pending_activation)
        }
        views.setTextViewText(R.id.widget_compact_ram, ramText)

        when {
            cleaning -> {
                views.setViewVisibility(R.id.widget_compact_hint, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_compact_hint,
                    context.getString(R.string.widget_cleaning_progress),
                )
                views.setColor(R.id.widget_compact_hint, "setTextColor", R.color.widget_hint_text)
            }
            showingResult -> {
                views.setViewVisibility(R.id.widget_compact_hint, View.VISIBLE)
                views.setTextViewText(R.id.widget_compact_hint, snapshot.resultDetailHint)
                views.setColor(R.id.widget_compact_hint, "setTextColor", R.color.widget_done_banner_text)
            }
            snapshot.activeHint().isNotBlank() -> {
                views.setViewVisibility(R.id.widget_compact_hint, View.VISIBLE)
                views.setTextViewText(R.id.widget_compact_hint, snapshot.activeHint())
                views.setColor(R.id.widget_compact_hint, "setTextColor", R.color.widget_hint_text)
            }
            else -> {
                views.setViewVisibility(R.id.widget_compact_hint, View.GONE)
            }
        }

        when {
            cleaning -> {
                views.setInt(
                    R.id.widget_compact_clean_btn,
                    "setBackgroundResource",
                    R.drawable.widget_btn_muted_bg,
                )
                views.setViewVisibility(R.id.widget_compact_progress, View.VISIBLE)
                views.setViewVisibility(R.id.widget_compact_done_icon, View.GONE)
                views.setTextViewText(
                    R.id.widget_compact_clean_label,
                    context.getString(R.string.widget_cleaning),
                )
                views.setColor(
                    R.id.widget_compact_clean_label,
                    "setTextColor",
                    R.color.widget_accent_blue,
                )
            }
            showingResult -> {
                views.setInt(
                    R.id.widget_compact_clean_btn,
                    "setBackgroundResource",
                    R.drawable.widget_btn_done_bg,
                )
                views.setViewVisibility(R.id.widget_compact_progress, View.GONE)
                views.setViewVisibility(R.id.widget_compact_done_icon, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_compact_clean_label,
                    context.getString(R.string.widget_clean_done_short),
                )
                views.setColor(
                    R.id.widget_compact_clean_label,
                    "setTextColor",
                    R.color.widget_done_btn_text,
                )
            }
            else -> {
                views.setInt(
                    R.id.widget_compact_clean_btn,
                    "setBackgroundResource",
                    R.drawable.widget_btn_bg,
                )
                views.setViewVisibility(R.id.widget_compact_progress, View.GONE)
                views.setViewVisibility(R.id.widget_compact_done_icon, View.GONE)
                views.setTextViewText(
                    R.id.widget_compact_clean_label,
                    context.getString(R.string.widget_clean_now_short),
                )
                views.setColor(
                    R.id.widget_compact_clean_label,
                    "setTextColor",
                    R.color.widget_accent_blue_text,
                )
            }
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
        val showingResult = !cleaning && snapshot.isShowingResult() && snapshot.resultDetailHint.isNotBlank()

        views.setInt(
            R.id.widget_panel_root,
            "setBackgroundResource",
            if (showingResult) R.drawable.widget_card_done_bg else R.drawable.widget_card_bg,
        )

        views.setImageViewResource(
            R.id.widget_panel_dot,
            if (snapshot.isOnline || showingResult) R.drawable.widget_dot_green else R.drawable.widget_dot_gray,
        )

        views.setViewVisibility(
            R.id.widget_panel_refresh_icon,
            if (refreshing) View.GONE else View.VISIBLE,
        )
        views.setViewVisibility(
            R.id.widget_panel_refresh_progress,
            if (refreshing) View.VISIBLE else View.GONE,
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
            snapshot.isOnline || showingResult -> {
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

        if (showingResult) {
            views.setViewVisibility(R.id.widget_panel_sub_hint, View.GONE)
            views.setViewVisibility(R.id.widget_panel_result_banner, View.VISIBLE)
            views.setTextViewText(R.id.widget_panel_result_text, snapshot.resultDetailHint)
        } else {
            views.setViewVisibility(R.id.widget_panel_result_banner, View.GONE)
            val activeHint = snapshot.activeHint()
            when {
                cleaning -> {
                    views.setViewVisibility(R.id.widget_panel_sub_hint, View.VISIBLE)
                    views.setTextViewText(
                        R.id.widget_panel_sub_hint,
                        context.getString(R.string.widget_cleaning_progress),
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

        when {
            cleaning -> {
                views.setInt(
                    R.id.widget_panel_clean_btn,
                    "setBackgroundResource",
                    R.drawable.widget_btn_muted_bg,
                )
                views.setViewVisibility(R.id.widget_panel_progress, View.VISIBLE)
                views.setViewVisibility(R.id.widget_panel_done_icon, View.GONE)
                views.setTextViewText(
                    R.id.widget_panel_clean_label,
                    context.getString(R.string.widget_cleaning_progress),
                )
                views.setColor(
                    R.id.widget_panel_clean_label,
                    "setTextColor",
                    R.color.widget_accent_blue,
                )
            }
            showingResult -> {
                views.setInt(
                    R.id.widget_panel_clean_btn,
                    "setBackgroundResource",
                    R.drawable.widget_btn_done_bg,
                )
                views.setViewVisibility(R.id.widget_panel_progress, View.GONE)
                views.setViewVisibility(R.id.widget_panel_done_icon, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_panel_clean_label,
                    context.getString(R.string.widget_clean_done_full),
                )
                views.setColor(
                    R.id.widget_panel_clean_label,
                    "setTextColor",
                    R.color.widget_done_btn_text,
                )
            }
            else -> {
                views.setInt(
                    R.id.widget_panel_clean_btn,
                    "setBackgroundResource",
                    R.drawable.widget_btn_bg,
                )
                views.setViewVisibility(R.id.widget_panel_progress, View.GONE)
                views.setViewVisibility(R.id.widget_panel_done_icon, View.GONE)
                views.setTextViewText(
                    R.id.widget_panel_clean_label,
                    context.getString(R.string.widget_clean_now_full),
                )
                views.setColor(
                    R.id.widget_panel_clean_label,
                    "setTextColor",
                    R.color.widget_accent_blue_text,
                )
            }
        }

        val openAppPi = openAppPendingIntent(context)
        views.setOnClickPendingIntent(R.id.widget_panel_header_info, openAppPi)
        views.setOnClickPendingIntent(R.id.widget_panel_metrics, openAppPi)
        views.setOnClickPendingIntent(R.id.widget_panel_result_banner, openAppPi)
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
     * Immediately triggers native ProgressBar spinning animations across all placed widgets, then
     * shows a 10-second celebratory result state detailing which apps were cleaned.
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

        cancelCelebrationClear()
        val startSnap = readSnapshot(appContext).copy(
            resultUntilMs = 0L,
            resultDetailHint = "",
            orbResultLine1 = "",
            orbResultLine2 = "",
        )
        writeSnapshot(appContext, startSnap)
        renderAll(appContext, startSnap)

        if (showStartedToast) {
            showToast(appContext, appContext.getString(R.string.widget_toast_cleaning_started))
        }

        return widgetScope.launch {
            var settled = false
            try {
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
                }

                result.fold(
                    onSuccess = { res ->
                        val now = System.currentTimeMillis()
                        val summary = formatRuleResultSummary(res)
                        val detailHint = formatCleanedDetailHint(res)
                        val (orbLine1, orbLine2) = formatOrbResultLine(res)
                        val updated = readSnapshot(appContext).copy(
                            isOnline = true,
                            statusHint = detailHint,
                            statusHintAtMs = now,
                            resultUntilMs = now + RESULT_CELEBRATION_MS,
                            resultDetailHint = detailHint,
                            orbResultLine1 = orbLine1,
                            orbResultLine2 = orbLine2,
                            updatedAtMs = now,
                        )
                        writeSnapshot(appContext, updated)
                        isCleaning.set(false)
                        settled = true
                        renderAll(appContext, updated)
                        scheduleCelebrationClear(appContext)
                        requestTileRefresh(appContext)
                        showToast(appContext, summary)
                    },
                    onFailure = { err ->
                        val liveOnline = (appContext as? HushApplication)
                            ?.store?.uiState?.value?.daemonStatus is com.aileboeth.hush.contract.DaemonStatus.Running
                        cancelCelebrationClear()
                        val nextSnap = if (!liveOnline) {
                            readSnapshot(appContext).copy(
                                isOnline = false,
                                statusHint = "",
                                statusHintAtMs = 0L,
                                resultUntilMs = 0L,
                                resultDetailHint = "",
                                orbResultLine1 = "",
                                orbResultLine2 = "",
                            )
                        } else {
                            readSnapshot(appContext).copy(
                                resultUntilMs = 0L,
                                resultDetailHint = "",
                                orbResultLine1 = "",
                                orbResultLine2 = "",
                            )
                        }
                        writeSnapshot(appContext, nextSnap)
                        isCleaning.set(false)
                        settled = true
                        renderAll(appContext, nextSnap)
                        requestTileRefresh(appContext)
                        val message = err.message?.takeIf { it.isNotBlank() }
                            ?: appContext.getString(R.string.widget_toast_offline)
                        showToast(appContext, message, longDuration = true)
                    },
                )

                onComplete?.invoke(result)
            } finally {
                if (!settled) {
                    isCleaning.set(false)
                    renderAllFromCache(appContext)
                }
            }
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
                cancelCelebrationClear()
                val offlineSnap = readSnapshot(appContext).copy(
                    isOnline = false,
                    statusHint = "",
                    statusHintAtMs = 0L,
                    resultUntilMs = 0L,
                    resultDetailHint = "",
                    orbResultLine1 = "",
                    orbResultLine2 = "",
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

    private fun scheduleCelebrationClear(appContext: Context) {
        synchronized(celebrationLock) {
            clearCelebrationRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                synchronized(celebrationLock) {
                    clearCelebrationRunnable = null
                }
                if (isCleaning.get()) return@Runnable
                val current = readSnapshot(appContext)
                if (current.resultUntilMs > 0L) {
                    val cleared = current.copy(
                        statusHint = "",
                        statusHintAtMs = 0L,
                        resultUntilMs = 0L,
                        resultDetailHint = "",
                        orbResultLine1 = "",
                        orbResultLine2 = "",
                    )
                    writeSnapshot(appContext, cleared)
                    renderAll(appContext, cleared)
                }
            }
            clearCelebrationRunnable = runnable
            mainHandler.postDelayed(runnable, RESULT_CELEBRATION_MS)
        }
    }

    private fun cancelCelebrationClear() {
        synchronized(celebrationLock) {
            clearCelebrationRunnable?.let { mainHandler.removeCallbacks(it) }
            clearCelebrationRunnable = null
        }
    }

    private fun sanitizeLabels(raw: List<String>): List<String> =
        raw.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

    private fun trimOrbAppName(label: String, maxChars: Int): String =
        if (label.length <= maxChars) label else label.take(maxChars)

    private fun formatOrbRamKb(kb: Long): String {
        if (kb <= 0L) return "0M"
        val mb = kb / 1024.0
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.1fG", mb / 1024.0)
        } else {
            "${mb.toLong().coerceAtLeast(1L)}M"
        }
    }

    private fun formatOrbFreedKb(kb: Long): String {
        if (kb <= 0L) return "0M"
        val mb = kb / 1024.0
        return if (mb >= 1024.0) {
            val gb = mb / 1024.0
            val formatted = if (gb >= 10.0) {
                String.format(Locale.US, "%.1f", gb)
            } else {
                String.format(Locale.US, "%.2f", gb).trimEnd('0').trimEnd('.')
            }
            "${formatted}G"
        } else {
            "${mb.toLong().coerceAtLeast(1L)}M"
        }
    }

    private fun deriveOrbResultFromHint(hint: String): Pair<String, String> {
        if (hint.contains("干净") || hint.contains("没有需要清理")) {
            val audioCount = Regex("跳过\\s*(\\d+)").find(hint)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val line2 = if (audioCount > 0) "保${audioCount}音频" else "后台干净"
            return "已干净" to line2
        }

        val body = hint
            .removePrefix("已清理")
            .removePrefix("已清")
            .substringBefore("·")
            .substringBefore("（")
            .substringBefore("(")
            .trim()

        val explicitCount = Regex("(\\d+)\\s*项").find(body)?.groupValues?.get(1)?.toIntOrNull()
        val countOnlyBody = body.matches(Regex("^\\d+\\s*项$"))
        val parsedLabels = if (countOnlyBody || body.isBlank()) {
            emptyList()
        } else {
            Regex("\\s*等\\s*\\d+\\s*项$").replace(body, "")
                .split('、', '，', ',')
                .map { it.trim(' ', '、', '，', ',', '·', '.', '。') }
                .filter { it.isNotEmpty() }
        }
        val firstLabel = parsedLabels.firstOrNull()
        val totalCount = explicitCount ?: parsedLabels.size

        val freedMatch = Regex("(\\d+(?:\\.\\d+)?)\\s*(GB|MB)").find(hint)
        val line1 = when {
            freedMatch != null -> {
                val rawNum = freedMatch.groupValues[1]
                val num = if ('.' in rawNum) rawNum.trimEnd('0').trimEnd('.') else rawNum
                val unit = if (freedMatch.groupValues[2] == "GB") "G" else "M"
                "+$num$unit"
            }
            totalCount > 0 -> "已清${totalCount}项"
            else -> "已完成"
        }

        val line2 = when {
            firstLabel != null && totalCount > 1 -> "${trimOrbAppName(firstLabel, 4)}等${totalCount}项"
            firstLabel != null -> trimOrbAppName(firstLabel, 6)
            totalCount > 0 -> "已清${totalCount}项"
            else -> "清理完成"
        }
        return line1 to line2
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
