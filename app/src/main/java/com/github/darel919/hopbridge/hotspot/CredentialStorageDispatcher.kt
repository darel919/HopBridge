package com.github.darel919.hopbridge.hotspot

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal object CredentialStorageDispatcher {
    private val storageExecutor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "credential-storage").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun execute(operation: () -> Unit) {
        storageExecutor.execute { operation() }
    }

    fun postResult(callback: () -> Unit) {
        mainHandler.post { callback() }
    }
}
