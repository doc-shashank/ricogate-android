package com.ricogate.mcp.service

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.ricogate.mcp.R
import com.ricogate.mcp.state.RicogateAppStore

/**
 * Quick Settings Tile allowing 1-tap start/stop of McpForegroundService directly
 * from the Android notification shade while using Gemini Android @ connectors.
 */
class RicogateTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileUi()
    }

    override fun onClick() {
        super.onClick()
        val running = RicogateAppStore.shared.state.value.serverRunning
        if (running) {
            McpForegroundService.sendAction(this, McpForegroundService.ACTION_STOP)
        } else {
            McpForegroundService.startService(this)
        }
        syncTileUi(overrideRunning = !running)
    }

    private fun syncTileUi(overrideRunning: Boolean? = null) {
        val tile = qsTile ?: return
        val st = RicogateAppStore.shared.state.value
        val running = overrideRunning ?: st.serverRunning
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                running && st.readOnlyMode -> "Live · Read-Only"
                running -> st.tunnelStatusText
                st.standbyPaused -> "Paused"
                else -> "Stopped"
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestSync(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, RicogateTileService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
