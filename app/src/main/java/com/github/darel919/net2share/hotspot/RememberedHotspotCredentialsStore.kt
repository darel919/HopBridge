package com.github.darel919.net2share.hotspot

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
    private val applicationContext = context.applicationContext
    private val atomicFile by lazy { AtomicFile(File(applicationContext.noBackupFilesDir, FILE_NAME)) }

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

    private fun readStored(): RememberedHotspotCredentialsRead {
        val bytes = try {
            atomicFile.openRead().use {
                if (it.channel.size() > MAX_RECORD_BYTES) throw InvalidHotspotCredentialRecordException()
                it.readBytes()
            }
        } catch (_: FileNotFoundException) {
            return if (atomicFile.baseFile.exists()) {
                RememberedHotspotCredentialsRead.Unavailable
            } else {
                RememberedHotspotCredentialsRead.Empty
            }
        } catch (_: InvalidHotspotCredentialRecordException) {
            return discardCorruptRecord()
        } catch (_: Exception) {
            return RememberedHotspotCredentialsRead.Unavailable
        }
        val record = try {
            HotspotCredentialRecordCodec.decode(bytes)
        } catch (_: InvalidHotspotCredentialRecordException) {
            return discardCorruptRecord()
        }
        val plaintext = try {
            decrypt(record)
        } catch (_: BadPaddingException) {
            return discardCorruptRecord()
        } catch (_: Exception) {
            return RememberedHotspotCredentialsRead.Unavailable
        }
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
        val output = try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyForEncryption())
            cipher.updateAAD(CREDENTIALS_AAD)
            val plaintext = encodeCredentials(credentials)
            try {
                HotspotCredentialRecordCodec.encode(cipher.iv, cipher.doFinal(plaintext))
            } finally {
                plaintext.fill(0)
            }
        } catch (_: Exception) {
            return false
        }
        var stream: java.io.FileOutputStream? = null
        return try {
            stream = atomicFile.startWrite()
            stream.write(output)
            stream.fd.sync()
            atomicFile.finishWrite(stream)
            true
        } catch (_: Exception) {
            stream?.let { runCatching { atomicFile.failWrite(it) } }
            false
        }
    }

    private fun clearStored(): Boolean = try {
        atomicFile.delete()
        try {
            atomicFile.openRead().use { false }
        } catch (_: FileNotFoundException) {
            true
        }
    } catch (_: Exception) {
        false
    }

    private fun discardCorruptRecord(): RememberedHotspotCredentialsRead {
        return if (clearStored()) {
            RememberedHotspotCredentialsRead.Corrupt
        } else {
            RememberedHotspotCredentialsRead.Unavailable
        }
    }

    private fun decrypt(record: EncryptedHotspotCredentialRecord): ByteArray {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, existingKey(), GCMParameterSpec(GCM_TAG_BITS, record.nonce))
        cipher.updateAAD(CREDENTIALS_AAD)
        return cipher.doFinal(record.ciphertext)
    }

    private fun keyForEncryption(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .build(),
        )
        return generator.generateKey()
    }

    private fun existingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey ?: throw IOException("Saved credential key is unavailable.")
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
        storageExecutor.execute {
            val result = try {
                operation()
            } catch (_: Exception) {
                fallback
            }
            failureState(result)?.let { failed ->
                if (explicitRetryGeneration.get() == retryGeneration) failureLatched = failed
            }
            mainHandler.post { onResult(result) }
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        val CREDENTIALS_AAD = "net2share.hotspot.credentials.v1".toByteArray(Charsets.UTF_8)
        const val FILE_NAME = "remembered_hotspot_credentials.bin"
        const val GCM_TAG_BITS = 128
        const val KEY_ALIAS = "net2share.hotspot.credentials.v1"
        const val KEY_SIZE_BITS = 256
        const val MAX_RECORD_BYTES = 512L
        val storageExecutor: ExecutorService = Executors.newSingleThreadExecutor { task ->
            Thread(task, "hotspot-credential-store").apply { isDaemon = true }
        }
        val mainHandler = Handler(Looper.getMainLooper())
        val explicitRetryGeneration = AtomicLong()
        @Volatile
        var failureLatched = false
    }
}

internal data class EncryptedHotspotCredentialRecord(
    val nonce: ByteArray,
    val ciphertext: ByteArray,
)

internal object HotspotCredentialRecordCodec {
    fun encode(nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        if (nonce.size != NONCE_BYTES || ciphertext.size !in MIN_CIPHERTEXT_BYTES..MAX_CIPHERTEXT_BYTES) {
            throw InvalidHotspotCredentialRecordException()
        }
        return ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                output.writeByte(nonce.size)
                output.write(nonce)
                output.writeInt(ciphertext.size)
                output.write(ciphertext)
            }
            bytes.toByteArray()
        }
    }

    fun decode(bytes: ByteArray): EncryptedHotspotCredentialRecord = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC || input.readInt() != VERSION) throw InvalidHotspotCredentialRecordException()
            val nonceLength = input.readUnsignedByte()
            if (nonceLength != NONCE_BYTES) throw InvalidHotspotCredentialRecordException()
            val nonce = ByteArray(nonceLength)
            input.readFully(nonce)
            val ciphertextLength = input.readInt()
            if (ciphertextLength !in MIN_CIPHERTEXT_BYTES..MAX_CIPHERTEXT_BYTES) {
                throw InvalidHotspotCredentialRecordException()
            }
            val ciphertext = ByteArray(ciphertextLength)
            input.readFully(ciphertext)
            if (input.available() != 0) throw InvalidHotspotCredentialRecordException()
            EncryptedHotspotCredentialRecord(nonce, ciphertext)
        }
    } catch (_: EOFException) {
        throw InvalidHotspotCredentialRecordException()
    }

    private const val MAGIC = 0x4e325343
    private const val VERSION = 1
    private const val NONCE_BYTES = 12
    private const val MIN_CIPHERTEXT_BYTES = 16
    private const val MAX_CIPHERTEXT_BYTES = 256
}

internal class InvalidHotspotCredentialRecordException : Exception()
