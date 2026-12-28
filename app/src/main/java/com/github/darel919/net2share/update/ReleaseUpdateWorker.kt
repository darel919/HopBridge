package com.github.darel919.net2share.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.io.IOException

internal class ReleaseUpdateWorker(
    context: Context,
    parameters: WorkerParameters,
) : Worker(context, parameters) {
    private val releaseClient = GitHubReleaseClient()

    override fun doWork(): Result = synchronized(WORK_LOCK) {
        if (isStopped) Result.success() else performUpdate()
    }

    private fun performUpdate(): Result {
        if (UpdateOperationGate.installPhase(applicationContext) != null) return Result.success()
        removeIncompleteDownloads()
        UpdateRepository.setStatus(applicationContext, UpdateStatus.CHECKING)
        return try {
            val candidate = loadCandidate() ?: return Result.success()
            val manifest = ReleaseManifestVerifier.verifySignedManifest(candidate.manifestBytes, candidate.signature)
            val currentVersion = installedVersionCode()
            if (manifest.versionCode <= currentVersion) {
                UpdateRepository.markInstalled(applicationContext, currentVersion)
                UpdateRepository.setStatus(applicationContext, UpdateStatus.UP_TO_DATE)
                return Result.success()
            }
            UpdateRepository.saveCandidate(applicationContext, candidate, UpdateRepository.etag(applicationContext))
            if (!UpdateOperationGate.isSessionStopped(applicationContext)) {
                UpdateRepository.setStatus(applicationContext, UpdateStatus.AVAILABLE, "The download will start after sharing stops.")
                return Result.success()
            }
            if (isMetered() && !inputData.getBoolean(INPUT_ALLOW_METERED, false)) {
                UpdateRepository.setStatus(applicationContext, UpdateStatus.METERED_CONSENT)
                return Result.success()
            }
            downloadAndVerify(candidate, manifest)
            Result.success()
        } catch (failure: RateLimitedUpdateException) {
            UpdateRepository.setStatus(applicationContext, UpdateStatus.FAILED, failure.message)
            Result.retry()
        } catch (failure: UpdateDownloadCancelledException) {
            UpdateRepository.setStatus(applicationContext, UpdateStatus.AVAILABLE, "The download was cancelled. Check again to retry.")
            Result.success()
        } catch (failure: IOException) {
            UpdateRepository.setStatus(applicationContext, UpdateStatus.FAILED, failure.message ?: "GitHub Releases could not be reached.")
            Result.retry()
        } catch (failure: RuntimeException) {
            UpdateRepository.setStatus(applicationContext, UpdateStatus.FAILED, failure.message ?: "The release did not pass verification.")
            Result.success()
        }
    }

    private fun loadCandidate(): UpdateCandidateRecord? {
        return when (val response = releaseClient.latest(UpdateRepository.etag(applicationContext))) {
            LatestReleaseResponse.NotModified -> UpdateRepository.candidate(applicationContext)
                ?: loadCandidateWithoutEtag()
            LatestReleaseResponse.NoPublicRelease -> {
                UpdateRepository.setStatus(applicationContext, UpdateStatus.UP_TO_DATE, "No public stable release is available yet.")
                null
            }
            is LatestReleaseResponse.Found -> candidateFrom(response.release)
        }
    }

    private fun loadCandidateWithoutEtag(): UpdateCandidateRecord? {
        UpdateRepository.setEtag(applicationContext, null)
        val response = releaseClient.latest(null)
        return when (response) {
            is LatestReleaseResponse.Found -> candidateFrom(response.release)
            LatestReleaseResponse.NotModified -> null
            LatestReleaseResponse.NoPublicRelease -> {
                UpdateRepository.setStatus(applicationContext, UpdateStatus.UP_TO_DATE, "No public stable release is available yet.")
                null
            }
        }
    }

    private fun candidateFrom(release: GitHubRelease): UpdateCandidateRecord {
        require(!release.draft && !release.prerelease) { "The latest release is not stable." }
        val manifestAsset = release.findUniqueAsset("update.json")
        val signatureAsset = release.findUniqueAsset("update.json.sig")
        val manifestBytes = releaseClient.downloadAsset(manifestAsset.downloadUrl, MAX_MANIFEST_BYTES)
        val signature = String(releaseClient.downloadAsset(signatureAsset.downloadUrl, MAX_SIGNATURE_BYTES), Charsets.UTF_8)
        val manifest = ReleaseManifestVerifier.verifySignedManifest(manifestBytes, signature)
        require(release.tagName == "v${manifest.versionName}") { "The release tag does not match its signed version." }
        val apkAsset = release.findUniqueAsset(manifest.assetName)
        require(apkAsset.size == manifest.size) { "The APK asset size does not match its signed manifest." }
        UpdateRepository.setEtag(applicationContext, release.etag)
        return UpdateCandidateRecord(manifestBytes, signature, apkAsset.downloadUrl, release.releaseNotes)
    }

    private fun GitHubRelease.findUniqueAsset(name: String): GitHubReleaseAsset {
        val matches = assets.filter { it.name == name }
        require(matches.size == 1) { "The release is missing a unique $name asset." }
        return matches.single()
    }

    private fun downloadAndVerify(candidate: UpdateCandidateRecord, manifest: ReleaseManifest) {
        val directory = File(applicationContext.filesDir, STAGING_DIRECTORY)
        val target = File(directory, manifest.assetName)
        if (target.isFile && target.length() == manifest.size &&
            runCatching { ReleaseManifestVerifier.verifyApk(applicationContext, target, manifest) }.isSuccess
        ) {
            UpdateRepository.setReady(applicationContext, target)
            return
        }
        val availableBytes = StatFs(applicationContext.filesDir.absolutePath).availableBytes
        require(availableBytes >= manifest.size + FREE_SPACE_MARGIN_BYTES) { "There is not enough free space to stage this update." }
        UpdateRepository.setStatus(applicationContext, UpdateStatus.DOWNLOADING)
        releaseClient.downloadAssetToFile(candidate.downloadUrl, target, manifest.size, manifest.sha256) { isStopped }
        ReleaseManifestVerifier.verifyApk(applicationContext, target, manifest)
        UpdateRepository.setReady(applicationContext, target)
    }

    private fun installedVersionCode(): Long = applicationContext.packageManager
        .getPackageInfo(applicationContext.packageName, 0).longVersionCode

    private fun removeIncompleteDownloads() {
        File(applicationContext.filesDir, STAGING_DIRECTORY)
            .listFiles()
            .orEmpty()
            .filter { it.name.endsWith(".part") }
            .forEach(File::delete)
    }

    private fun isMetered(): Boolean {
        val manager = applicationContext.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = manager.activeNetwork ?: return true
        val capabilities = manager.getNetworkCapabilities(network) ?: return true
        return !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    companion object {
        const val INPUT_ALLOW_METERED = "allow_metered_download"
        private val WORK_LOCK = Any()
        private const val STAGING_DIRECTORY = "update-staging"
        private const val MAX_MANIFEST_BYTES = 64L * 1024L
        private const val MAX_SIGNATURE_BYTES = 4L * 1024L
        private const val FREE_SPACE_MARGIN_BYTES = 16L * 1024L * 1024L
    }
}
