package com.github.darel919.net2share.update

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

internal data class GitHubReleaseAsset(
    val name: String,
    val size: Long,
    val downloadUrl: String,
)

internal data class GitHubRelease(
    val tagName: String,
    val releaseNotes: String,
    val draft: Boolean,
    val prerelease: Boolean,
    val assets: List<GitHubReleaseAsset>,
    val etag: String?,
)

internal sealed interface LatestReleaseResponse {
    data class Found(val release: GitHubRelease) : LatestReleaseResponse
    data object NotModified : LatestReleaseResponse
    data object NoPublicRelease : LatestReleaseResponse
}

internal class GitHubReleaseClient {
    fun latest(etag: String?): LatestReleaseResponse {
        val connection = openConnection(LATEST_RELEASE_URL, etag)
        try {
            return when (connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> LatestReleaseResponse.NotModified
                HttpURLConnection.HTTP_NOT_FOUND -> LatestReleaseResponse.NoPublicRelease
                HttpURLConnection.HTTP_OK -> LatestReleaseResponse.Found(
                    parseRelease(readBounded(connection.inputStream, MAX_RELEASE_BYTES), connection.getHeaderField("ETag")),
                )
                403, 429 -> throw RateLimitedUpdateException()
                in 500..599 -> throw IOException("GitHub Releases is temporarily unavailable.")
                else -> throw IOException("GitHub Releases returned an unexpected response.")
            }
        } finally {
            connection.disconnect()
        }
    }

    fun downloadAsset(url: String, maximumBytes: Long): ByteArray {
        var nextUrl = url
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            requireTrustedUrl(nextUrl)
            val connection = openConnection(nextUrl, null)
            try {
                when (connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> return readBounded(connection.inputStream, maximumBytes)
                    in 300..399 -> {
                        if (redirectCount == MAX_REDIRECTS) throw IOException("The release asset redirected too many times.")
                        val location = connection.getHeaderField("Location") ?: throw IOException("The release asset redirect was incomplete.")
                        nextUrl = URL(URL(nextUrl), location).toString()
                    }
                    403, 429 -> throw RateLimitedUpdateException()
                    in 500..599 -> throw IOException("The release asset host is temporarily unavailable.")
                    else -> throw IOException("The release asset could not be downloaded.")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("The release asset could not be downloaded.")
    }

    fun downloadAssetToFile(url: String, target: File, expectedSize: Long, expectedSha256: String, shouldCancel: () -> Boolean) {
        val directory = checkNotNull(target.parentFile)
        if (!directory.exists() && !directory.mkdirs()) throw IOException("The update staging directory could not be created.")
        val partial = File(directory, "${target.name}.part")
        partial.delete()
        try {
            streamAsset(url, expectedSize, expectedSha256, partial, shouldCancel)
            if (partial.length() != expectedSize) throw IOException("The downloaded APK size did not match the release manifest.")
            try {
                Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            partial.delete()
        }
    }

    private fun streamAsset(url: String, expectedSize: Long, expectedSha256: String, target: File, shouldCancel: () -> Boolean) {
        var nextUrl = url
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            requireTrustedUrl(nextUrl)
            val connection = openConnection(nextUrl, null)
            try {
                when (connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> {
                        val contentLength = connection.contentLengthLong
                        if (contentLength > 0L && contentLength != expectedSize) throw IOException("The release asset size changed during download.")
                        copyBoundedAsset(connection.inputStream, target, expectedSize, expectedSha256, shouldCancel)
                        return
                    }
                    in 300..399 -> {
                        if (redirectCount == MAX_REDIRECTS) throw IOException("The release asset redirected too many times.")
                        val location = connection.getHeaderField("Location") ?: throw IOException("The release asset redirect was incomplete.")
                        nextUrl = URL(URL(nextUrl), location).toString()
                    }
                    403, 429 -> throw RateLimitedUpdateException()
                    in 500..599 -> throw IOException("The release asset host is temporarily unavailable.")
                    else -> throw IOException("The release asset could not be downloaded.")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("The release asset could not be downloaded.")
    }

    private fun copyBoundedAsset(input: java.io.InputStream, target: File, expectedSize: Long, expectedSha256: String, shouldCancel: () -> Boolean) {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        input.use { source ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    if (shouldCancel()) throw UpdateDownloadCancelledException()
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > expectedSize) throw IOException("The release asset exceeded its signed size.")
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
        }
        if (total != expectedSize) throw IOException("The downloaded APK size did not match the release manifest.")
        val actualHash = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
        if (actualHash != expectedSha256) throw IOException("The downloaded APK checksum does not match the signed manifest.")
    }

    private fun openConnection(url: String, etag: String?): HttpURLConnection {
        requireTrustedUrl(url)
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MILLIS
            readTimeout = READ_TIMEOUT_MILLIS
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "net2share-android-updater")
            if (etag != null) setRequestProperty("If-None-Match", etag)
        }
    }

    private fun parseRelease(bytes: ByteArray, etag: String?): GitHubRelease {
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        val assetArray = json.getJSONArray("assets")
        return GitHubRelease(
            tagName = json.getString("tag_name"),
            releaseNotes = json.optString("body").take(MAX_RELEASE_NOTES_CHARS),
            draft = json.optBoolean("draft"),
            prerelease = json.optBoolean("prerelease"),
            assets = assetArray.toAssetList(),
            etag = etag,
        )
    }

    private fun JSONArray.toAssetList(): List<GitHubReleaseAsset> = List(length()) { index ->
        val asset = getJSONObject(index)
        GitHubReleaseAsset(
            name = asset.getString("name"),
            size = asset.getLong("size"),
            downloadUrl = asset.getString("browser_download_url"),
        )
    }

    private fun readBounded(input: java.io.InputStream, maximumBytes: Long): ByteArray {
        input.use { source ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                total += count
                if (total > maximumBytes) throw IOException("A release response exceeded the allowed size.")
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }

    private fun requireTrustedUrl(value: String) {
        val uri = Uri.parse(value)
        val host = uri.host?.lowercase(Locale.ROOT)
        require(
            uri.scheme == "https" && host in TRUSTED_HOSTS && uri.userInfo == null &&
                uri.fragment == null && (uri.port == -1 || uri.port == 443),
        ) { "The release contains an untrusted download URL." }
    }

    companion object {
        const val LATEST_RELEASE_URL = "https://api.github.com/repos/darel919/net2share/releases/latest"
        private const val CONNECT_TIMEOUT_MILLIS = 10_000
        private const val READ_TIMEOUT_MILLIS = 30_000
        private const val MAX_RELEASE_BYTES = 2L * 1024L * 1024L
        private const val MAX_RELEASE_NOTES_CHARS = 8_000
        private const val MAX_REDIRECTS = 4
        private val TRUSTED_HOSTS = setOf(
            "api.github.com",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )
    }
}

internal class RateLimitedUpdateException : IOException("GitHub Releases is rate limited. The check will retry later.")

internal class UpdateDownloadCancelledException : IOException("The update download was cancelled.")
