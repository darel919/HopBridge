package com.github.darel919.hopbridge.hotspot

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

internal sealed interface RememberedHotspotCredentialsRead {
    data object Empty : RememberedHotspotCredentialsRead

    class Saved(val credentials: HotspotCredentials) : RememberedHotspotCredentialsRead {
        override fun toString(): String = "Saved(<redacted>)"
    }

    data object Corrupt : RememberedHotspotCredentialsRead
    data object Unavailable : RememberedHotspotCredentialsRead
}

internal enum class RememberedHotspotCredentialsWrite {
    Saved,
    FailedAndCleared,
    FailedAndUnavailable,
}

internal class RememberedHotspotCredentialsStore(context: Context) {
    private val credentialFile = AndroidKeystoreCredentialFile(
        context,
        FILE_NAME,
        KEY_ALIAS,
        CREDENTIALS_AAD,
    )

    fun readAsync(onResult: (RememberedHotspotCredentialsRead) -> Unit) {
        executeAsync(RememberedHotspotCredentialsRead.Unavailable, {
            readStored()
        }, { result ->
            if (result == RememberedHotspotCredentialsRead.Unavailable) true else null
        }, onResult)
    }

    fun saveAsync(credentials: HotspotCredentials, onResult: (RememberedHotspotCredentialsWrite) -> Unit) {
        executeAsync(RememberedHotspotCredentialsWrite.FailedAndUnavailable, {
            if (saveStored(credentials)) {
                RememberedHotspotCredentialsWrite.Saved
            } else if (clearStored()) {
                RememberedHotspotCredentialsWrite.FailedAndCleared
            } else {
                RememberedHotspotCredentialsWrite.FailedAndUnavailable
            }
        }, { result -> result != RememberedHotspotCredentialsWrite.Saved }, onResult)
    }

    fun clearAsync(onResult: (Boolean) -> Unit) {
        executeAsync(false, ::clearStored, { cleared -> !cleared }, onResult)
    }

    fun hasLatchedFailure(): Boolean = failureLatched

    fun beginExplicitRetry() {
        explicitRetryGeneration.incrementAndGet()
        failureLatched = false
    }

    private fun readStored(): RememberedHotspotCredentialsRead = when (val stored = credentialFile.read()) {
        EncryptedCredentialPayloadRead.Empty -> RememberedHotspotCredentialsRead.Empty
        EncryptedCredentialPayloadRead.Corrupt -> RememberedHotspotCredentialsRead.Corrupt
        EncryptedCredentialPayloadRead.Unavailable -> RememberedHotspotCredentialsRead.Unavailable
        is EncryptedCredentialPayloadRead.Saved -> readCredentials(stored.plaintext)
    }

    private fun readCredentials(plaintext: ByteArray): RememberedHotspotCredentialsRead {
        val credentials = try {
            decodeCredentials(plaintext)
        } catch (_: Exception) {
            return discardCorruptRecord()
        } finally {
            plaintext.fill(0)
        }
        return when (HotspotSettingsValidator.validate(HotspotSettings(credentials.ssid, credentials.passphrase))) {
            is HotspotSettingsValidation.Custom -> RememberedHotspotCredentialsRead.Saved(credentials)
            else -> discardCorruptRecord()
        }
    }

    private fun saveStored(credentials: HotspotCredentials): Boolean {
        if (HotspotSettingsValidator.validate(HotspotSettings(credentials.ssid, credentials.passphrase)) !is HotspotSettingsValidation.Custom) {
            return false
        }
        val plaintext = encodeCredentials(credentials)
        return try {
            credentialFile.write(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    private fun clearStored(): Boolean = credentialFile.clear()

    private fun discardCorruptRecord(): RememberedHotspotCredentialsRead = if (clearStored()) {
        RememberedHotspotCredentialsRead.Corrupt
    } else {
        RememberedHotspotCredentialsRead.Unavailable
    }

    private fun encodeCredentials(credentials: HotspotCredentials): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeUTF(credentials.ssid)
            output.writeUTF(credentials.passphrase)
        }
        bytes.toByteArray()
    }

    private fun decodeCredentials(bytes: ByteArray): HotspotCredentials =
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val credentials = HotspotCredentials(input.readUTF(), input.readUTF())
            if (input.available() != 0) throw IOException("Saved credential data is invalid.")
            credentials
        }

    private fun <T> executeAsync(
        fallback: T,
        operation: () -> T,
        failureState: (T) -> Boolean?,
        onResult: (T) -> Unit,
    ) {
        val retryGeneration = explicitRetryGeneration.get()
        CredentialStorageDispatcher.execute {
            val result = try {
                operation()
            } catch (_: Exception) {
                fallback
            }
            failureState(result)?.let { failed ->
                if (explicitRetryGeneration.get() == retryGeneration) failureLatched = failed
            }
            CredentialStorageDispatcher.postResult { onResult(result) }
        }
    }

    private companion object {
        val CREDENTIALS_AAD = "HopBridge.hotspot.credentials.v1".toByteArray(Charsets.UTF_8)
        const val FILE_NAME = "remembered_hotspot_credentials.bin"
        const val KEY_ALIAS = "HopBridge.hotspot.credentials.v1"
        val explicitRetryGeneration = AtomicLong()
        @Volatile
        var failureLatched = false
    }
}
