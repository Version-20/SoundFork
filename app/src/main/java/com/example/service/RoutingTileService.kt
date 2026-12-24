package com.example.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.example.SeparateSoundApp

/**
 * Quick Settings Tile letting users toggle Separate Sound routing directly from the shade.
 */
class RoutingTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val app = application as? SeparateSoundApp ?: return
        val active = app.routingManager.state.value.isRoutingActive
        AudioRoutingService.sendAction(
            this,
            if (active) AudioRoutingService.ACTION_STOP_ROUTING else AudioRoutingService.ACTION_START_ROUTING,
        )
        qsTile?.apply {
            state = if (active) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            updateTile()
        }
    }

    private fun refreshTile() {
        val app = application as? SeparateSoundApp ?: return
        val state = app.routingManager.state.value
        val tile = qsTile ?: return
        tile.state = when {
            state.isRoutingActive -> Tile.STATE_ACTIVE
            state.connectedExternalDevices.isNotEmpty() -> Tile.STATE_INACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                state.isRoutingActive -> state.targetDevice?.name ?: "Active"
                state.isPausedForDisconnect -> "Waiting…"
                else -> "${state.routedPackages.size} apps"
            }
        }
        tile.updateTile()
    }
}
