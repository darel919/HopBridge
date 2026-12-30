package com.github.darel919.net2share.hotspot

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

internal object WifiDirectGroupCredentialsCodec {
    fun encode(credentials: WifiDirectGroupCredentials): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeUTF(credentials.networkName)
            output.writeUTF(credentials.passphrase)
        }
        bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): WifiDirectGroupCredentials = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val credentials = WifiDirectGroupCredentials(input.readUTF(), input.readUTF())
        if (input.available() != 0 || !credentials.isValid()) {
            throw IOException("Saved Wi-Fi Direct credential data is invalid.")
        }
        credentials
    }
}
