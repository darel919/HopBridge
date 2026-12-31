package com.github.darel919.hopbridge.hotspot

import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WifiDirectGroupCredentialsStoreTest {
    @Test
    fun credentialsStayStableAcrossStoreInstances() {
        val context = InstrumentationRegistry.getInstrumentation().context.applicationContext
        val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))
        file.delete()
        clearKey()
        try {
            val first = read(WifiDirectGroupCredentialsStore(context, FILE_NAME, KEY_ALIAS, CREDENTIALS_AAD))
            val second = read(WifiDirectGroupCredentialsStore(context, FILE_NAME, KEY_ALIAS, CREDENTIALS_AAD))

            assertEquals(first, second)
        } finally {
            file.delete()
            clearKey()
        }
    }

    private fun clearKey() {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
    }

    private fun read(store: WifiDirectGroupCredentialsStore): WifiDirectGroupCredentials {
        val latch = CountDownLatch(1)
        val result = AtomicReference<WifiDirectGroupCredentialsResult>()
        store.getOrCreateAsync {
            result.set(it)
            latch.countDown()
        }
        assertTrue("Credential storage did not respond.", latch.await(STORE_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        return when (val stored = checkNotNull(result.get())) {
            is WifiDirectGroupCredentialsResult.Ready -> stored.credentials
            WifiDirectGroupCredentialsResult.Unavailable -> throw AssertionError("Android Keystore credential storage was unavailable.")
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val FILE_NAME = "wifi_direct_credentials_store_test.bin"
        const val KEY_ALIAS = "HopBridge.wifi-direct.credentials.test.v1"
        val CREDENTIALS_AAD = "HopBridge.wifi-direct.credentials.test.v1".toByteArray(Charsets.UTF_8)
        const val STORE_TIMEOUT_SECONDS = 20L
    }
}
