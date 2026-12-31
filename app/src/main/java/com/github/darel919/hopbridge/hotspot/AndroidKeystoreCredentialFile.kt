package com.github.darel919.hopbridge.hotspot

import android.content.Context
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
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal sealed interface EncryptedCredentialPayloadRead {
    class Saved(val plaintext: ByteArray) : EncryptedCredentialPayloadRead {
        override fun toString(): String = "Saved(<redacted>)"
    }

    data object Empty : EncryptedCredentialPayloadRead
    data object Corrupt : EncryptedCredentialPayloadRead
    data object Unavailable : EncryptedCredentialPayloadRead
}

internal class AndroidKeystoreCredentialFile(
    context: Context,
    fileName: String,
    private val keyAlias: String,
    associatedData: ByteArray,
) {
    private val applicationContext = context.applicationContext
    private val atomicFile by lazy { AtomicFile(File(applicationContext.noBackupFilesDir, fileName)) }
    private val associatedData = associatedData.copyOf()

    fun read(): EncryptedCredentialPayloadRead {
        val bytes = try {
            atomicFile.openRead().use { input ->
                if (input.channel.size() > MAX_RECORD_BYTES) return discardCorruptRecord()
                input.readBytes()
            }
        } catch (_: FileNotFoundException) {
            return if (atomicFile.baseFile.exists()) {
                EncryptedCredentialPayloadRead.Unavailable
            } else {
                EncryptedCredentialPayloadRead.Empty
            }
        } catch (_: Exception) {
            return EncryptedCredentialPayloadRead.Unavailable
        }
        val record = try {
            EncryptedCredentialRecordCodec.decode(bytes)
        } catch (_: InvalidEncryptedCredentialRecordException) {
            return discardCorruptRecord()
        }
        val plaintext = try {
            decrypt(record)
        } catch (_: BadPaddingException) {
            return discardCorruptRecord()
        } catch (_: Exception) {
            return EncryptedCredentialPayloadRead.Unavailable
        }
        return EncryptedCredentialPayloadRead.Saved(plaintext)
    }

    fun write(plaintext: ByteArray): Boolean {
        val encryptedRecord = try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyForEncryption())
            cipher.updateAAD(associatedData)
            EncryptedCredentialRecordCodec.encode(cipher.iv, cipher.doFinal(plaintext))
        } catch (_: Exception) {
            return false
        }
        var output: FileOutputStream? = null
        return try {
            output = atomicFile.startWrite()
            output.write(encryptedRecord)
            output.fd.sync()
            atomicFile.finishWrite(output)
            true
        } catch (_: Exception) {
            output?.let { runCatching { atomicFile.failWrite(it) } }
            false
        }
    }

    fun clear(): Boolean = try {
        atomicFile.delete()
        try {
            atomicFile.openRead().use { false }
        } catch (_: FileNotFoundException) {
            true
        }
    } catch (_: Exception) {
        false
    }

    private fun discardCorruptRecord(): EncryptedCredentialPayloadRead = if (clear()) {
        EncryptedCredentialPayloadRead.Corrupt
    } else {
        EncryptedCredentialPayloadRead.Unavailable
    }

    private fun decrypt(record: EncryptedCredentialRecord): ByteArray {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, existingKey(), GCMParameterSpec(GCM_TAG_BITS, record.nonce))
        cipher.updateAAD(associatedData)
        return cipher.doFinal(record.ciphertext)
    }

    private fun keyForEncryption(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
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
        return keyStore.getKey(keyAlias, null) as? SecretKey ?: throw IOException("Saved credential key is unavailable.")
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val KEY_SIZE_BITS = 256
        const val MAX_RECORD_BYTES = 512L
    }
}

internal data class EncryptedCredentialRecord(
    val nonce: ByteArray,
    val ciphertext: ByteArray,
)

internal object EncryptedCredentialRecordCodec {
    fun encode(nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        if (nonce.size != NONCE_BYTES || ciphertext.size !in MIN_CIPHERTEXT_BYTES..MAX_CIPHERTEXT_BYTES) {
            throw InvalidEncryptedCredentialRecordException()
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

    fun decode(bytes: ByteArray): EncryptedCredentialRecord = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC || input.readInt() != VERSION) throw InvalidEncryptedCredentialRecordException()
            val nonceLength = input.readUnsignedByte()
            if (nonceLength != NONCE_BYTES) throw InvalidEncryptedCredentialRecordException()
            val nonce = ByteArray(nonceLength)
            input.readFully(nonce)
            val ciphertextLength = input.readInt()
            if (ciphertextLength !in MIN_CIPHERTEXT_BYTES..MAX_CIPHERTEXT_BYTES) {
                throw InvalidEncryptedCredentialRecordException()
            }
            val ciphertext = ByteArray(ciphertextLength)
            input.readFully(ciphertext)
            if (input.available() != 0) throw InvalidEncryptedCredentialRecordException()
            EncryptedCredentialRecord(nonce, ciphertext)
        }
    } catch (_: EOFException) {
        throw InvalidEncryptedCredentialRecordException()
    }

    private const val MAGIC = 0x4e325343
    private const val VERSION = 1
    private const val NONCE_BYTES = 12
    private const val MIN_CIPHERTEXT_BYTES = 16
    private const val MAX_CIPHERTEXT_BYTES = 256
}

internal class InvalidEncryptedCredentialRecordException : Exception()
