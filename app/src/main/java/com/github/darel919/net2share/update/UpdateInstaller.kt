package com.github.darel919.net2share.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import android.app.PendingIntent
import androidx.activity.ComponentActivity
import com.github.darel919.net2share.BuildConfig
import java.io.File

internal enum class UpdateInstallResult {
    STARTED,
    WAITING_FOR_PERMISSION,
    NOT_WAITING_FOR_PERMISSION,
    FAILED,
}

internal object UpdateInstaller {
    fun start(activity: ComponentActivity, state: UpdateUiState): UpdateInstallResult {
        val file = state.downloadedFile ?: return fail(activity, "The verified APK is no longer available. Check for updates and download it again.")
        return try {
            verifyCandidate(activity, file, state)
            if (!activity.packageManager.canRequestPackageInstalls()) {
                UpdateOperationGate.awaitingInstallPermission(activity)
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).setData(Uri.parse("package:${activity.packageName}")),
                )
                UpdateInstallResult.WAITING_FOR_PERMISSION
            } else {
                commit(activity, file, state)
            }
        } catch (failure: RuntimeException) {
            fail(activity, failure.message ?: "Android could not start the update installer.")
        }
    }

    fun resumeAfterPermission(activity: ComponentActivity): UpdateInstallResult {
        if (UpdateOperationGate.installPhase(activity) != INSTALL_PHASE_PERMISSION) {
            return UpdateInstallResult.NOT_WAITING_FOR_PERMISSION
        }
        if (!activity.packageManager.canRequestPackageInstalls()) {
            UpdateOperationGate.finishInstall(activity)
            return fail(activity, "Install unknown apps permission was not enabled. Sharing remains available.")
        }
        val state = UpdateRepository.state(activity)
        val file = state.downloadedFile
            ?: return fail(activity, "The staged APK is no longer available. Check for updates and download it again.")
        return try {
            commit(activity, file, state)
        } catch (failure: RuntimeException) {
            fail(activity, failure.message ?: "Android could not start the update installer.")
        }
    }

    private fun commit(activity: ComponentActivity, file: File, state: UpdateUiState): UpdateInstallResult {
        val manifest = verifyCandidate(activity, file, state)
        val installer = activity.packageManager.packageInstaller
        val parameters = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(BuildConfig.APPLICATION_ID)
            setSize(manifest.size)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val sessionId = installer.createSession(parameters)
        UpdateOperationGate.markInstallSession(activity, sessionId)
        try {
            installer.openSession(sessionId).use { session ->
                file.inputStream().buffered().use { input ->
                    session.openWrite("net2share.apk", 0L, manifest.size).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val statusIntent = Intent(activity, UpdateInstallReceiver::class.java)
                val statusPendingIntent = PendingIntent.getBroadcast(
                    activity,
                    sessionId,
                    statusIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(statusPendingIntent.intentSender)
            }
            return UpdateInstallResult.STARTED
        } catch (failure: RuntimeException) {
            runCatching { installer.abandonSession(sessionId) }
            throw failure
        }
    }

    private fun verifyCandidate(activity: Context, file: File, state: UpdateUiState): ReleaseManifest {
        val candidate = UpdateRepository.candidate(activity)
            ?: throw IllegalArgumentException("The signed release information is no longer available.")
        val manifest = ReleaseManifestVerifier.verifySignedManifest(candidate.manifestBytes, candidate.signature)
        require(manifest.versionCode == state.versionCode) { "The staged update version changed. Check for updates again." }
        ReleaseManifestVerifier.verifyApk(activity, file, manifest)
        return manifest
    }

    private fun fail(activity: Context, message: String): UpdateInstallResult {
        UpdateOperationGate.finishInstall(activity)
        UpdateRepository.setStatus(activity, UpdateStatus.READY, message)
        return UpdateInstallResult.FAILED
    }

    private const val INSTALL_PHASE_PERMISSION = "permission"
}
