package com.github.darel919.net2share.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

internal class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> showSystemConfirmation(context, intent)
            PackageInstaller.STATUS_SUCCESS -> finishSuccessfully(context)
            else -> finishWithFailure(context)
        }
    }

    private fun showSystemConfirmation(context: Context, statusIntent: Intent) {
        val confirmation = statusIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        if (confirmation == null) {
            finishWithFailure(context)
            return
        }
        confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(confirmation)
    }

    private fun finishSuccessfully(context: Context) {
        val installedVersion = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        }.getOrDefault(0L)
        UpdateOperationGate.finishInstall(context)
        UpdateRepository.markInstalled(context, installedVersion)
    }

    private fun finishWithFailure(context: Context) {
        UpdateOperationGate.finishInstall(context)
        UpdateRepository.setStatus(context, UpdateStatus.READY, "Android did not install the update. The verified download is still available to retry.")
    }
}
