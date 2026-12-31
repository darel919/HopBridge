package com.github.darel919.hopbridge.proxy.masque

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.cert.CertificateException
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.X509TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager

internal class MasqueTlsIdentity private constructor(
    val authority: MasqueAuthority,
    val sslContext: SSLContext,
    val certificate: X509Certificate,
    val certificateSha256: String,
) {
    fun createServerSocket(address: InetAddress, port: Int, backlog: Int): SSLServerSocket {
        require(port in 1..65535)
        require(backlog > 0)
        val server = sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket
        try {
            server.reuseAddress = true
            server.bind(java.net.InetSocketAddress(address, port), backlog)
            val protocols = server.supportedProtocols.filter { it == TLS_1_3 || it == TLS_1_2 }
            check(protocols.isNotEmpty())
            server.enabledProtocols = protocols.toTypedArray()
            server.useClientMode = false
            server.wantClientAuth = false
            server.needClientAuth = false
            val parameters = server.sslParameters
            parameters.protocols = protocols.toTypedArray()
            parameters.applicationProtocols = arrayOf(HTTP_1_1_ALPN)
            server.sslParameters = parameters
            return server
        } catch (failure: Throwable) {
            runCatching { server.close() }
            throw failure
        }
    }

    companion object {
        fun fromUserKeyStore(
            authority: MasqueAuthority,
            keyStore: KeyStore,
            alias: String,
            keyPassword: CharArray,
        ): MasqueTlsIdentity {
            require(alias.isNotBlank())
            require(keyStore.isKeyEntry(alias))
            val key = keyStore.getKey(alias, keyPassword) as? PrivateKey
                ?: throw IllegalArgumentException("The selected identity has no private key.")
            val chain = keyStore.getCertificateChain(alias)?.map { certificate ->
                certificate as? X509Certificate
                    ?: throw IllegalArgumentException("The selected identity has a non-X.509 certificate.")
            } ?: throw IllegalArgumentException("The selected identity has no certificate chain.")
            val leaf = chain.firstOrNull() ?: throw IllegalArgumentException("The selected identity has no leaf certificate.")
            leaf.checkValidity()
            require(certificateMatchesAuthority(leaf, authority))
            require(privateKeyMatchesCertificate(key, leaf))
            val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            val passwordCopy = keyPassword.copyOf()
            try {
                factory.init(keyStore, passwordCopy)
            } finally {
                passwordCopy.fill('\u0000')
            }
            val selectedManagers = factory.keyManagers.map { manager ->
                if (manager is X509KeyManager) AliasRestrictedKeyManager(manager, alias) else manager
            }.toTypedArray()
            val context = SSLContext.getInstance("TLS")
            context.init(selectedManagers, arrayOf(RejectingClientCertificateTrustManager), SecureRandom())
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
            return MasqueTlsIdentity(authority, context, leaf, fingerprint)
        }

        private fun certificateMatchesAuthority(certificate: X509Certificate, authority: MasqueAuthority): Boolean {
            val names = runCatching { certificate.subjectAlternativeNames }.getOrNull().orEmpty()
            val ipAddress = authority.host.takeIf { it.contains(':') || it.all { character -> character.isDigit() || character == '.' } }
                ?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }
            if (ipAddress != null) {
                return names.any { entry ->
                    entry.size >= 2 && entry[0] == 7 && sanIpMatches(entry[1], ipAddress)
                }
            }
            return names.any { entry ->
                entry.size >= 2 && entry[0] == 2 && entry[1] is String &&
                    dnsNameMatches(entry[1] as String, authority.host)
            }
        }

        private fun sanIpMatches(value: Any?, expected: InetAddress): Boolean = when (value) {
            is ByteArray -> value.contentEquals(expected.address)
            is String -> runCatching { InetAddress.getByName(value).address.contentEquals(expected.address) }.getOrDefault(false)
            else -> false
        }

        private fun dnsNameMatches(candidate: String, host: String): Boolean {
            val normalized = candidate.lowercase().removeSuffix(".")
            if (!normalized.startsWith("*.")) return normalized == host
            val suffix = normalized.drop(2)
            val prefix = host.removeSuffix(".$suffix")
            return host.endsWith(".$suffix") && prefix.isNotEmpty() && '.' !in prefix
        }

        private fun privateKeyMatchesCertificate(key: PrivateKey, certificate: X509Certificate): Boolean {
            val algorithm = when (key.algorithm.uppercase()) {
                "RSA", "RSASSA-PSS" -> "SHA256withRSA"
                "EC", "ECDSA" -> "SHA256withECDSA"
                "DSA" -> "SHA256withDSA"
                "ED25519" -> "Ed25519"
                else -> return false
            }
            val challenge = ByteArray(32).also(SecureRandom()::nextBytes)
            val signature = Signature.getInstance(algorithm)
            signature.initSign(key)
            signature.update(challenge)
            val signed = signature.sign()
            signature.initVerify(certificate.publicKey)
            signature.update(challenge)
            challenge.fill(0)
            return signature.verify(signed)
        }

        private const val TLS_1_3 = "TLSv1.3"
        private const val TLS_1_2 = "TLSv1.2"
        private const val HTTP_1_1_ALPN = "http/1.1"
    }
}

private object RejectingClientCertificateTrustManager : X509TrustManager {
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificates are not accepted.")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Server certificate validation is not used by the MASQUE listener.")
    }
}

private class AliasRestrictedKeyManager(
    private val delegate: X509KeyManager,
    private val alias: String,
) : X509ExtendedKeyManager() {
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
        delegate.getClientAliases(keyType, issuers)

    override fun chooseClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        socket: Socket?,
    ): String? = delegate.chooseClientAlias(keyType, issuers, socket)

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
        selectedAlias(keyType)?.let(::arrayOf)

    override fun chooseServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        socket: Socket?,
    ): String? = selectedAlias(keyType)

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == this.alias) delegate.getCertificateChain(alias) else null

    override fun getPrivateKey(alias: String?): PrivateKey? =
        if (alias == this.alias) delegate.getPrivateKey(alias) else null

    override fun chooseEngineClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        engine: SSLEngine?,
    ): String? = (delegate as? X509ExtendedKeyManager)?.chooseEngineClientAlias(keyType, issuers, engine)
        ?: delegate.chooseClientAlias(keyType, issuers, null)

    override fun chooseEngineServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        engine: SSLEngine?,
    ): String? = selectedAlias(keyType)

    private fun selectedAlias(keyType: String?): String? {
        val key = delegate.getPrivateKey(alias) ?: return null
        val certificate = delegate.getCertificateChain(alias)?.firstOrNull() ?: return null
        val requested = keyType?.substringBefore('_') ?: return null
        return alias.takeIf {
            requested.equals(key.algorithm, ignoreCase = true) ||
                requested.equals(certificate.publicKey.algorithm, ignoreCase = true) ||
                requested.equals("ECDSA", ignoreCase = true) && key.algorithm.equals("EC", ignoreCase = true) ||
                requested == "RSASSA-PSS" && key.algorithm.equals("RSA", ignoreCase = true)
        }
    }
}
