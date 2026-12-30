package com.github.darel919.net2share.hotspot

import android.content.Context

internal sealed interface WifiDirectGroupCredentialsResult {
    class Ready(val credentials: WifiDirectGroupCredentials) : WifiDirectGroupCredentialsResult {
        override fun toString(): String = "Ready(<redacted>)"
    }

    data object Unavailable : WifiDirectGroupCredentialsResult
}

internal class WifiDirectGroupCredentialsStore(
    context: Context,
    fileName: String = FILE_NAME,
    keyAlias: String = KEY_ALIAS,
    associatedData: ByteArray = CREDENTIALS_AAD,
) {
    private val credentialFile = AndroidKeystoreCredentialFile(
        context,
        fileName,
        keyAlias,
        associatedData,
    )

    fun getOrCreateAsync(onResult: (WifiDirectGroupCredentialsResult) -> Unit) {
        CredentialStorageDispatcher.execute {
            val result = try {
                getOrCreateStored()
            } catch (_: Exception) {
                WifiDirectGroupCredentialsResult.Unavailable
            }
            CredentialStorageDispatcher.postResult { onResult(result) }
        }
    }

    private fun getOrCreateStored(): WifiDirectGroupCredentialsResult = when (val stored = readStored()) {
        is StoredCredentialsRead.Saved -> WifiDirectGroupCredentialsResult.Ready(stored.credentials)
        StoredCredentialsRead.Empty, StoredCredentialsRead.Corrupt -> createAndSave()
        StoredCredentialsRead.Unavailable -> WifiDirectGroupCredentialsResult.Unavailable
    }

    private fun readStored(): StoredCredentialsRead = when (val stored = credentialFile.read()) {
        EncryptedCredentialPayloadRead.Empty -> StoredCredentialsRead.Empty
        EncryptedCredentialPayloadRead.Corrupt -> StoredCredentialsRead.Corrupt
        EncryptedCredentialPayloadRead.Unavailable -> StoredCredentialsRead.Unavailable
        is EncryptedCredentialPayloadRead.Saved -> readCredentials(stored.plaintext)
    }

    private fun readCredentials(plaintext: ByteArray): StoredCredentialsRead {
        val credentials = try {
            WifiDirectGroupCredentialsCodec.decode(plaintext)
        } catch (_: Exception) {
            return StoredCredentialsRead.Corrupt
        } finally {
            plaintext.fill(0)
        }
        return if (credentials.isValid()) StoredCredentialsRead.Saved(credentials) else StoredCredentialsRead.Corrupt
    }

    private fun createAndSave(): WifiDirectGroupCredentialsResult {
        val credentials = WifiDirectGroupCredentials.create()
        val plaintext = WifiDirectGroupCredentialsCodec.encode(credentials)
        val saved = try {
            credentialFile.write(plaintext)
        } finally {
            plaintext.fill(0)
        }
        return if (saved) {
            WifiDirectGroupCredentialsResult.Ready(credentials)
        } else {
            WifiDirectGroupCredentialsResult.Unavailable
        }
    }

    private sealed interface StoredCredentialsRead {
        class Saved(val credentials: WifiDirectGroupCredentials) : StoredCredentialsRead {
            override fun toString(): String = "Saved(<redacted>)"
        }

        data object Empty : StoredCredentialsRead
        data object Corrupt : StoredCredentialsRead
        data object Unavailable : StoredCredentialsRead
    }

    private companion object {
        val CREDENTIALS_AAD = "net2share.wifi-direct.credentials.v1".toByteArray(Charsets.UTF_8)
        const val FILE_NAME = "wifi_direct_credentials.bin"
        const val KEY_ALIAS = "net2share.wifi-direct.credentials.v1"
    }
}
