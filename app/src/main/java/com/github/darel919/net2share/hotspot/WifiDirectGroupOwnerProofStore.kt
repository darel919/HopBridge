package com.github.darel919.net2share.hotspot

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal data class WifiDirectGroupOwnershipProof(
    val networkName: String,
    val passphraseDigest: String,
    val verified: Boolean = false,
) {
    override fun toString(): String = "WifiDirectGroupOwnershipProof(<redacted>)"

    fun matchesCredentials(candidateNetworkName: String?, candidatePassphrase: String?): Boolean {
        if (!isValid() || candidateNetworkName != networkName || candidatePassphrase.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            passphraseDigest.hexBytes(),
            digest(candidatePassphrase),
        )
    }

    fun isValid(): Boolean = NETWORK_NAME.matches(networkName) && DIGEST.matches(passphraseDigest)

    fun hasSameCredentials(other: WifiDirectGroupOwnershipProof): Boolean =
        networkName == other.networkName && passphraseDigest == other.passphraseDigest

    companion object {
        fun from(reservation: WifiDirectGroupReservation): WifiDirectGroupOwnershipProof? {
            val proof = WifiDirectGroupOwnershipProof(
                networkName = reservation.networkName,
                passphraseDigest = digest(reservation.passphrase).toHex(),
            )
            return if (proof.isValid()) proof else null
        }

        private fun digest(passphrase: String): ByteArray = MessageDigest.getInstance(SHA_256)
            .digest(passphrase.toByteArray(StandardCharsets.UTF_8))

        private fun String.hexBytes(): ByteArray = ByteArray(length / 2) { index ->
            substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

        private fun ByteArray.toHex(): String = buildString(size * 2) {
            for (byte in this@toHex) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0x0f])
            }
        }

        private val NETWORK_NAME = Regex("DIRECT-[A-Za-z0-9]{2}-net2share-[A-Za-z0-9]{8}")
        private val DIGEST = Regex("[a-f0-9]{64}")
        private const val HEX = "0123456789abcdef"
        private const val SHA_256 = "SHA-256"
    }
}

internal object WifiDirectGroupOwnershipProofCodec {
    fun encode(proof: WifiDirectGroupOwnershipProof): ByteArray {
        require(proof.isValid())
        return ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(FORMAT_VERSION)
                output.writeUTF(proof.networkName)
                output.writeUTF(proof.passphraseDigest)
                output.writeBoolean(proof.verified)
            }
            bytes.toByteArray()
        }
    }

    fun decode(bytes: ByteArray): WifiDirectGroupOwnershipProof? {
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != FORMAT_VERSION) null else {
                    val proof = WifiDirectGroupOwnershipProof(
                        networkName = input.readUTF(),
                        passphraseDigest = input.readUTF(),
                        verified = input.readBoolean(),
                    )
                    if (input.available() != 0 || !proof.isValid()) null else proof
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private const val FORMAT_VERSION = 2
}

internal class WifiDirectGroupOwnerProofStore(context: Context) {
    private val atomicFile = AtomicFile(
        File(context.applicationContext.noBackupFilesDir, FILE_NAME),
    )

    fun read(): WifiDirectGroupOwnershipProof? {
        val bytes = try {
            atomicFile.openRead().use { input ->
                if (input.channel.size() > MAX_RECORD_BYTES) return discard()
                input.readBytes()
            }
        } catch (_: FileNotFoundException) {
            return null
        } catch (_: Exception) {
            return null
        }
        return WifiDirectGroupOwnershipProofCodec.decode(bytes) ?: discard()
    }

    fun write(proof: WifiDirectGroupOwnershipProof): Boolean {
        if (!proof.isValid()) return false
        var output: FileOutputStream? = null
        return try {
            output = atomicFile.startWrite()
            output.write(WifiDirectGroupOwnershipProofCodec.encode(proof))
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

    private fun discard(): WifiDirectGroupOwnershipProof? {
        clear()
        return null
    }

    private companion object {
        const val FILE_NAME = "wifi_direct_group_owner_proof.bin"
        const val MAX_RECORD_BYTES = 512L
    }
}
