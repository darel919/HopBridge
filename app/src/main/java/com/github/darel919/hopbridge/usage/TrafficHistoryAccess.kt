package com.github.darel919.hopbridge.usage

import android.content.Context

internal object TrafficHistoryAccess {
    private var history: TrafficHistory? = null

    @Synchronized
    fun get(context: Context): TrafficHistory =
        history ?: TrafficHistory(context.applicationContext).also { history = it }
}
