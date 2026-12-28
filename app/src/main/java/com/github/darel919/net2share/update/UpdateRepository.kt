package com.github.darel919.net2share.update

import android.content.Context
import java.io.File

internal enum class UpdateStatus {
    IDLE,
    CHECKING,
    DOWNLOADING,
    AVAILABLE,
    METERED_CONSENT,
    READY,
    UP_TO_DATE,
    FAILED,
}

internal data class UpdateCandidateRecord(
    val manifestBytes: ByteArray,
    val signature: String,
    val downloadUrl: String,
    val releaseNotes: String,
)

internal data class UpdateUiState(
    val status: UpdateStatus,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val size: Long? = null,
    val releaseNotes: String = "",
    val apkPath: String? = null,
    val message: String? = null,
) {
    val downloadedFile: File?
        get() = apkPath?.let(::File)?.takeIf(File::isFile)
}

internal object UpdateRepository {
    fun state(context: Context): UpdateUiState {
        val store = store(context)
        val status = runCatching { UpdateStatus.valueOf(store.getString(KEY_STATUS, UpdateStatus.IDLE.name).orEmpty()) }
            .getOrDefault(UpdateStatus.IDLE)
        val manifest = store.getString(KEY_MANIFEST, null)?.toByteArray(Charsets.UTF_8)?.let {
            runCatching { ReleaseManifestVerifier.parseAndValidate(it) }.getOrNull()
        }
        return UpdateUiState(
            status = status,
            versionName = manifest?.versionName,
            versionCode = manifest?.versionCode,
            size = manifest?.size,
            releaseNotes = store.getString(KEY_RELEASE_NOTES, "").orEmpty(),
            apkPath = store.getString(KEY_APK_PATH, null),
            message = store.getString(KEY_MESSAGE, null),
        )
    }

    fun candidate(context: Context): UpdateCandidateRecord? {
        val store = store(context)
        val manifest = store.getString(KEY_MANIFEST, null) ?: return null
        val signature = store.getString(KEY_SIGNATURE, null) ?: return null
        val downloadUrl = store.getString(KEY_DOWNLOAD_URL, null) ?: return null
        return UpdateCandidateRecord(
            manifestBytes = manifest.toByteArray(Charsets.UTF_8),
            signature = signature,
            downloadUrl = downloadUrl,
            releaseNotes = store.getString(KEY_RELEASE_NOTES, "").orEmpty(),
        )
    }

    fun saveCandidate(context: Context, candidate: UpdateCandidateRecord, etag: String?) {
        store(context).edit()
            .putString(KEY_STATUS, UpdateStatus.AVAILABLE.name)
            .putString(KEY_MANIFEST, String(candidate.manifestBytes, Charsets.UTF_8))
            .putString(KEY_SIGNATURE, candidate.signature)
            .putString(KEY_DOWNLOAD_URL, candidate.downloadUrl)
            .putString(KEY_RELEASE_NOTES, candidate.releaseNotes)
            .putString(KEY_ETAG, etag)
            .remove(KEY_APK_PATH)
            .remove(KEY_MESSAGE)
            .commit()
    }

    fun setStatus(context: Context, status: UpdateStatus, message: String? = null) {
        store(context).edit()
            .putString(KEY_STATUS, status.name)
            .putString(KEY_MESSAGE, message)
            .apply()
    }

    fun setReady(context: Context, file: File) {
        store(context).edit()
            .putString(KEY_STATUS, UpdateStatus.READY.name)
            .putString(KEY_APK_PATH, file.absolutePath)
            .remove(KEY_MESSAGE)
            .apply()
    }

    fun etag(context: Context): String? = store(context).getString(KEY_ETAG, null)

    fun setEtag(context: Context, value: String?) {
        store(context).edit().putString(KEY_ETAG, value).apply()
    }

    fun markInstalled(context: Context, installedVersionCode: Long) {
        val state = state(context)
        if ((state.versionCode ?: Long.MAX_VALUE) > installedVersionCode) return
        state.downloadedFile?.delete()
        store(context).edit()
            .putString(KEY_STATUS, UpdateStatus.UP_TO_DATE.name)
            .remove(KEY_APK_PATH)
            .remove(KEY_MESSAGE)
            .apply()
    }

    private fun store(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private const val PREFERENCES = "release_updates"
    private const val KEY_STATUS = "status"
    private const val KEY_MANIFEST = "manifest"
    private const val KEY_SIGNATURE = "signature"
    private const val KEY_DOWNLOAD_URL = "download_url"
    private const val KEY_RELEASE_NOTES = "release_notes"
    private const val KEY_ETAG = "etag"
    private const val KEY_APK_PATH = "apk_path"
    private const val KEY_MESSAGE = "message"
}
