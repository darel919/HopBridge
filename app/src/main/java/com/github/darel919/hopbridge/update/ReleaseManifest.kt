package com.github.darel919.hopbridge.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import com.github.darel919.hopbridge.BuildConfig
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Locale

internal data class ReleaseManifest(
    val applicationId: String,
    val versionCode: Long,
    val versionName: String,
    val minSdk: Int,
    val assetName: String,
    val size: Long,
    val sha256: String,
    val commitSha: String,
)

internal object ReleaseManifestVerifier {
    fun verifySignedManifest(bytes: ByteArray, encodedSignature: String): ReleaseManifest {
        val publicKeyBytes = BuildConfig.UPDATE_MANIFEST_PUBLIC_KEY_X509_B64
        require(publicKeyBytes.isNotBlank()) { "This build has no release verification key configured." }
        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.decode(publicKeyBytes, Base64.DEFAULT)),
        )
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKey)
        verifier.update(bytes)
        val signatureBytes = Base64.decode(encodedSignature.trim(), Base64.DEFAULT)
        require(verifier.verify(signatureBytes)) { "The release manifest signature is invalid." }
        return parseAndValidate(bytes)
    }

    fun parseAndValidate(bytes: ByteArray): ReleaseManifest {
        val json = JSONObject(String(bytes, Charsets.UTF_8))
        val manifest = ReleaseManifest(
            applicationId = json.getString("applicationId"),
            versionCode = json.getLong("versionCode"),
            versionName = json.getString("versionName"),
            minSdk = json.getInt("minSdk"),
            assetName = json.getString("assetName"),
            size = json.getLong("size"),
            sha256 = json.getString("sha256").lowercase(Locale.ROOT),
            commitSha = json.getString("commitSha"),
        )
        require(manifest.applicationId == BuildConfig.APPLICATION_ID) { "The release is for a different application." }
        require(manifest.versionCode > 0L) { "The release version code is invalid." }
        require(manifest.versionName.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+"))) { "The release version name is invalid." }
        require(manifest.assetName == "hopbridge-${manifest.versionName}.apk") { "The release APK name does not match its version." }
        require(manifest.minSdk in 1..Build.VERSION.SDK_INT) { "This update requires a newer Android version." }
        require(manifest.size in 1L..MAX_APK_SIZE_BYTES) { "The release APK size is outside the allowed range." }
        require(manifest.sha256.matches(Regex("[0-9a-f]{64}"))) { "The release APK checksum is invalid." }
        require(manifest.commitSha.matches(Regex("[0-9a-f]{40}"))) { "The release commit is invalid." }
        return manifest
    }

    fun verifyApk(context: Context, file: File, manifest: ReleaseManifest) {
        require(file.isFile && file.length() == manifest.size) { "The downloaded APK size does not match the signed manifest." }
        require(sha256(file) == manifest.sha256) { "The downloaded APK checksum does not match the signed manifest." }
        val expectedSigner = normalizeFingerprint(BuildConfig.ANDROID_SIGNER_CERT_SHA256)
        require(expectedSigner.matches(Regex("[0-9a-f]{64}"))) { "This build has no release signer configured." }
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw IllegalArgumentException("Android could not read the downloaded APK.")
        require(info.packageName == manifest.applicationId) { "The APK package name does not match the signed manifest." }
        require(info.longVersionCode == manifest.versionCode) { "The APK version code does not match the signed manifest." }
        require(info.versionName == manifest.versionName) { "The APK version name does not match the signed manifest." }
        require(info.applicationInfo?.minSdkVersion == manifest.minSdk) { "The APK minimum SDK does not match the signed manifest." }
        val signingInfo = info.signingInfo ?: throw IllegalArgumentException("Android could not verify the APK signer.")
        val signers = signingInfo.apkContentsSigners
        require(signers.size == 1 && !signingInfo.hasMultipleSigners()) { "The APK must have one stable signer." }
        val actualSigner = MessageDigest.getInstance("SHA-256")
            .digest(signers.single().toByteArray())
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
        require(actualSigner == expectedSigner) { "The APK signer does not match the installed release identity." }
        val installedInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        require(manifest.versionCode > installedInfo.longVersionCode) { "The release is not newer than the installed version." }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    private fun normalizeFingerprint(value: String): String = value.lowercase(Locale.ROOT).replace(":", "").trim()

    private const val MAX_APK_SIZE_BYTES = 150L * 1024L * 1024L
}
