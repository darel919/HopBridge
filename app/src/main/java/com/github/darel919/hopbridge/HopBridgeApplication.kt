package com.github.darel919.hopbridge

import android.app.Application
import com.github.darel919.hopbridge.enhanced.ShizukuAccess
import com.github.darel919.hopbridge.update.UpdateOperationGate
import com.github.darel919.hopbridge.update.UpdateRepository
import com.github.darel919.hopbridge.update.UpdateScheduler

class HopBridgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ShizukuAccess.init(this)
        UpdateOperationGate.recover(this)
        val installedVersion = packageManager.getPackageInfo(packageName, 0).longVersionCode
        UpdateRepository.markInstalled(this, installedVersion)
        UpdateScheduler.schedulePeriodic(this)
    }
}
