package com.github.darel919.net2share.update

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

internal object UpdateScheduler {
    fun schedulePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<ReleaseUpdateWorker>(24, TimeUnit.HOURS)
            .setConstraints(networkConstraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun checkNow(context: Context, allowMeteredDownload: Boolean = false) {
        if (UpdateOperationGate.installPhase(context) == null) {
            UpdateRepository.setStatus(context, UpdateStatus.CHECKING, "Waiting for a network connection if needed.")
        }
        val request = OneTimeWorkRequestBuilder<ReleaseUpdateWorker>()
            .setConstraints(networkConstraints())
            .setInputData(workDataOf(ReleaseUpdateWorker.INPUT_ALLOW_METERED to allowMeteredDownload))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            CHECK_WORK_NAME,
            if (allowMeteredDownload) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request,
        )
    }

    fun downloadAvailableAfterSession(context: Context) {
        val state = UpdateRepository.state(context)
        if (state.status != UpdateStatus.AVAILABLE || state.versionCode == null) return
        checkNow(context)
    }

    private fun networkConstraints() = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    private const val PERIODIC_WORK_NAME = "github-stable-release-check"
    private const val CHECK_WORK_NAME = "github-stable-release-check-now"
    private const val RETRY_BACKOFF_MINUTES = 15L
}
