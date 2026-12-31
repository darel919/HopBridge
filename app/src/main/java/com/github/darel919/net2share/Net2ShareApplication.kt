package com.github.darel919.net2share

import android.app.Application
import com.github.darel919.net2share.enhanced.ShizukuAccess
import com.github.darel919.net2share.update.UpdateOperationGate
import com.github.darel919.net2share.update.UpdateRepository
import com.github.darel919.net2share.update.UpdateScheduler

class Net2ShareApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ShizukuAccess.init(this)
        UpdateOperationGate.recover(this)
        val installedVersion = packageManager.getPackageInfo(packageName, 0).longVersionCode
        UpdateRepository.markInstalled(this, installedVersion)
        UpdateScheduler.schedulePeriodic(this)
    }
}
