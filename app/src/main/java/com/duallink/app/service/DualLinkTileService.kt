package com.duallink.app.service

import android.net.VpnService
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.duallink.app.vpn.DualLinkVpnService

class DualLinkTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val running = DualLinkVpnService.isRunning.value
        if (running) {
            DualLinkVpnService.stopService(this)
        } else {
            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent == null) {
                DualLinkVpnService.startService(this)
            }
        }
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val running = DualLinkVpnService.isRunning.value
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "DualLink"
        tile.subtitle = if (running) "Active" else "Off"
        tile.updateTile()
    }
}
