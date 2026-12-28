package com.github.darel919.net2share.hotspot

import android.content.Context
import android.content.Intent
import android.os.Bundle
import java.util.UUID

internal enum class QuickSettingsRequestClaim {
    NONE,
    CLAIMED,
    STORAGE_FAILED,
}

internal class QuickSettingsTileRequestGate(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private var pendingRequestId: String? = null

    fun restore(savedInstanceState: Bundle?) {
        pendingRequestId = savedInstanceState?.getString(STATE_PENDING_REQUEST)
    }

    fun save(outState: Bundle) {
        outState.putString(STATE_PENDING_REQUEST, pendingRequestId)
    }

    fun receive(intent: Intent?) {
        if (intent?.action != QuickSettingsTileContract.ACTION_TOGGLE) return
        val requestId = intent.getStringExtra(QuickSettingsTileContract.EXTRA_REQUEST_ID) ?: return
        if (requestId !in issuedRequestIds() || requestId == pendingRequestId) return
        pendingRequestId = requestId
    }

    fun claimPending(): QuickSettingsRequestClaim {
        val requestId = pendingRequestId ?: return QuickSettingsRequestClaim.NONE
        val issuedRequestIds = issuedRequestIds()
        if (requestId !in issuedRequestIds) {
            pendingRequestId = null
            return QuickSettingsRequestClaim.NONE
        }
        issuedRequestIds.remove(requestId)
        val saved = preferences.edit().putStringSet(KEY_ISSUED_REQUESTS, issuedRequestIds).commit()
        pendingRequestId = null
        return if (saved) QuickSettingsRequestClaim.CLAIMED else QuickSettingsRequestClaim.STORAGE_FAILED
    }

    private fun issuedRequestIds(): MutableSet<String> =
        preferences.getStringSet(KEY_ISSUED_REQUESTS, emptySet()).orEmpty().toMutableSet()

    companion object {
        private const val STATE_PENDING_REQUEST = "net2share.pending_quick_settings_request"
        private const val PREFERENCES = "quick_settings_tile"
        private const val KEY_ISSUED_REQUESTS = "issued_request_ids"
        private const val MAX_ISSUED_REQUESTS = 8

        fun issue(context: Context): String? {
            val requestId = UUID.randomUUID().toString()
            val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            val issuedRequestIds = preferences.getStringSet(KEY_ISSUED_REQUESTS, emptySet()).orEmpty().toMutableSet()
            issuedRequestIds += requestId
            while (issuedRequestIds.size > MAX_ISSUED_REQUESTS) {
                issuedRequestIds.remove(issuedRequestIds.first())
            }
            val saved = preferences.edit().putStringSet(KEY_ISSUED_REQUESTS, issuedRequestIds).commit()
            return requestId.takeIf { saved }
        }
    }
}
