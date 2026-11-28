package com.aileboeth.hush.widget

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.aileboeth.hush.HushApplication
import com.aileboeth.hush.R
import com.aileboeth.hush.contract.DaemonStatus

/**
 * System Quick Settings Tile ("静默清理") that runs Hush's configured cleanup rules directly from
 * the notification shade without opening or collapsing into the app.
 */
class HushCleanTileService : TileService() {

    @Volatile
    private var isListening: Boolean = false

    override fun onTileAdded() {
        super.onTileAdded()
        renderTileState()
    }

    override fun onStartListening() {
        super.onStartListening()
        isListening = true
        renderTileState()
        if (!HushWidgetUpdater.isCleaningNow()) {
            HushWidgetUpdater.triggerSilentSync(applicationContext) {
                HushWidgetUpdater.postOnMain {
                    if (isListening) {
                        renderTileState()
                    }
                }
            }
        }
    }

    override fun onStopListening() {
        isListening = false
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (HushWidgetUpdater.isCleaningNow()) {
            HushWidgetUpdater.showToast(
                applicationContext,
                getString(R.string.widget_toast_already_cleaning),
            )
            renderBusyTile()
            return
        }

        renderBusyTile()
        HushWidgetUpdater.triggerExternalClean(
            context = applicationContext,
            showStartedToast = false,
        ) { result ->
            result.fold(
                onSuccess = { res ->
                    lastResultSubtitle = HushWidgetUpdater.formatCleanedDetailHint(res)
                    lastResultAtMs = System.currentTimeMillis()
                },
                onFailure = {
                    lastResultSubtitle = null
                    lastResultAtMs = 0L
                },
            )
            HushWidgetUpdater.postOnMain {
                if (isListening) {
                    renderTileState()
                }
            }
        }
    }

    private fun renderBusyTile() {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_hush_clean_label)
        tile.state = Tile.STATE_ACTIVE
        tile.subtitle = getString(R.string.widget_cleaning)
        runCatching { tile.updateTile() }
    }

    private fun renderTileState() {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_hush_clean_label)

        if (HushWidgetUpdater.isCleaningNow()) {
            tile.state = Tile.STATE_ACTIVE
            tile.subtitle = getString(R.string.widget_cleaning)
            runCatching { tile.updateTile() }
            return
        }

        val app = applicationContext as? HushApplication
        val uiState = app?.store?.uiState?.value
        val isOnline = when {
            uiState == null -> HushWidgetUpdater.readSnapshot(applicationContext).isOnline
            uiState.daemonStatus is DaemonStatus.Running -> true
            uiState.isReconnecting -> HushWidgetUpdater.readSnapshot(applicationContext).isOnline
            else -> false
        }

        if (isOnline) {
            tile.state = Tile.STATE_ACTIVE
            tile.subtitle = activeResultSubtitle() ?: getString(R.string.tile_subtitle_ready)
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.subtitle = getString(R.string.tile_subtitle_offline)
        }
        runCatching { tile.updateTile() }
    }

    private fun activeResultSubtitle(): String? {
        val text = lastResultSubtitle ?: return null
        val age = System.currentTimeMillis() - lastResultAtMs
        return if (age in 0L..TILE_RESULT_TTL_MS) text else null
    }

    companion object {
        private const val TILE_RESULT_TTL_MS = 30_000L

        @Volatile
        private var lastResultSubtitle: String? = null

        @Volatile
        private var lastResultAtMs: Long = 0L
    }
}
