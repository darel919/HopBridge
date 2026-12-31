package com.github.darel919.hopbridge.hotspot

import android.os.Handler

internal class SessionCleanupObserver(
    private val callbackHandler: Handler,
    private val hasOwnedResources: () -> Boolean,
) {
    private var task: Runnable? = null

    fun watch(isCurrent: () -> Boolean, onCleanupComplete: () -> Unit) {
        cancel()
        val observation = object : Runnable {
            private var remainingObservations = MAX_OBSERVATIONS

            override fun run() {
                task = null
                if (!isCurrent()) return
                if (!hasOwnedResources()) {
                    onCleanupComplete()
                    return
                }
                remainingObservations -= 1
                if (remainingObservations > 0) {
                    task = this
                    callbackHandler.postDelayed(this, OBSERVATION_INTERVAL_MILLIS)
                }
            }
        }
        task = observation
        callbackHandler.postDelayed(observation, OBSERVATION_INTERVAL_MILLIS)
    }

    fun cancel() {
        task?.let(callbackHandler::removeCallbacks)
        task = null
    }

    private companion object {
        const val OBSERVATION_INTERVAL_MILLIS = 500L
        const val MAX_OBSERVATIONS = 50
    }
}
