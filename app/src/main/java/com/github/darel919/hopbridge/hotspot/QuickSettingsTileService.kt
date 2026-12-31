package com.github.darel919.hopbridge.hotspot

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.github.darel919.hopbridge.MainActivity
import com.github.darel919.hopbridge.R

internal object QuickSettingsTileContract {
    const val ACTION_TOGGLE = "com.github.darel919.hopbridge.action.QUICK_SETTINGS_TOGGLE"
    const val EXTRA_REQUEST_ID = "com.github.darel919.hopbridge.extra.QUICK_SETTINGS_REQUEST_ID"
}

class QuickSettingsTileService : TileService() {
    private var listening = false
    private var serviceBound = false
    private var hotspotService: LocalOnlyHotspotService? = null
    private var observedSnapshot: HotspotSnapshot = HotspotSnapshot.Idle

    private val snapshotObserver: HotspotSnapshotObserver = { snapshot ->
        observedSnapshot = snapshot
        updateTile(snapshot)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!listening) return
            hotspotService = (binder as? LocalOnlyHotspotService.HotspotBinder)?.service()
            hotspotService?.addObserver(snapshotObserver)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hotspotService = null
            observedSnapshot = HotspotSnapshot.Idle
            if (listening) updateTile(observedSnapshot)
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        observedSnapshot = HotspotSnapshot.Idle
        updateTile(observedSnapshot)
        val currentService = hotspotService
        if (serviceBound) {
            currentService?.let { snapshotObserver(it.snapshot()) }
        } else {
            serviceBound = bindService(
                Intent(this, LocalOnlyHotspotService::class.java),
                serviceConnection,
                Context.BIND_AUTO_CREATE,
            )
        }
    }

    override fun onStopListening() {
        listening = false
        disconnectFromService()
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (observedSnapshot.hasStoppableSession) {
            LocalOnlyHotspotService.stop(this)
            return
        }
        if (isLocked) {
            unlockAndRun { launchMainActivity() }
        } else {
            launchMainActivity()
        }
    }

    override fun onDestroy() {
        listening = false
        disconnectFromService()
        super.onDestroy()
    }

    private fun disconnectFromService() {
        hotspotService?.removeObserver(snapshotObserver)
        hotspotService = null
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    private fun updateTile(snapshot: HotspotSnapshot) {
        val tile = qsTile ?: return
        val status = when (snapshot) {
            HotspotSnapshot.Idle, is HotspotSnapshot.Failed, is HotspotSnapshot.Finished -> {
                getString(R.string.quick_settings_tile_off)
            }
            HotspotSnapshot.Starting -> getString(R.string.quick_settings_tile_starting)
            is HotspotSnapshot.Active -> getString(R.string.quick_settings_tile_sharing)
            is HotspotSnapshot.Paused -> getString(R.string.quick_settings_tile_paused)
        }
        tile.label = getString(R.string.quick_settings_tile_label)
        tile.subtitle = status
        tile.contentDescription = getString(
            R.string.quick_settings_tile_description,
            getString(R.string.quick_settings_tile_label),
            status,
        )
        tile.stateDescription = status
        tile.state = if (snapshot.hasStoppableSession) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }

    private fun launchMainActivity() {
        val requestId = QuickSettingsTileRequestGate.issue(this) ?: return
        val intent = Intent(this, MainActivity::class.java)
            .setAction(QuickSettingsTileContract.ACTION_TOGGLE)
            .setData(Uri.parse("HopBridge://quick-settings/$requestId"))
            .putExtra(QuickSettingsTileContract.EXTRA_REQUEST_ID, requestId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            startActivityAndCollapse(intent)
        }
    }
}
