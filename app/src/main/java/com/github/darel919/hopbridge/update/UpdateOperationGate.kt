package com.github.darel919.hopbridge.update

import android.content.Context
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot

internal object UpdateOperationGate {
    @Synchronized
    fun beginSession(context: Context): Boolean {
        val store = store(context)
        if (store.getString(KEY_OPERATION, "").orEmpty() == OPERATION_INSTALL) return false
        if (store.getString(KEY_SESSION_STATE, SESSION_IDLE) in setOf(SESSION_STARTING, SESSION_ACTIVE, SESSION_PAUSED)) return false
        return store.edit()
            .putString(KEY_OPERATION, OPERATION_SESSION)
            .commit()
    }

    @Synchronized
    fun cancelSessionStart(context: Context) {
        val store = store(context)
        if (store.getString(KEY_OPERATION, "").orEmpty() == OPERATION_SESSION) clearOperation(store)
    }

    @Synchronized
    fun publishSessionSnapshot(context: Context, snapshot: HotspotSnapshot) {
        val state = when (snapshot) {
            HotspotSnapshot.Idle -> SESSION_IDLE
            HotspotSnapshot.Starting -> SESSION_STARTING
            is HotspotSnapshot.Active -> SESSION_ACTIVE
            is HotspotSnapshot.Paused -> SESSION_PAUSED
            is HotspotSnapshot.Failed -> SESSION_FAILED
            is HotspotSnapshot.Finished -> SESSION_FINISHED
        }
        val store = store(context)
        store.edit().putString(KEY_SESSION_STATE, state).commit()
        if (state == SESSION_IDLE || state == SESSION_FINISHED || state == SESSION_FAILED) {
            if (store.getString(KEY_OPERATION, "").orEmpty() == OPERATION_SESSION) clearOperation(store)
        }
    }

    @Synchronized
    fun isSessionStopped(context: Context): Boolean {
        val store = store(context)
        val operation = store.getString(KEY_OPERATION, "").orEmpty()
        val state = store.getString(KEY_SESSION_STATE, SESSION_IDLE).orEmpty()
        return operation != OPERATION_SESSION && operation != OPERATION_INSTALL &&
            (state == SESSION_IDLE || state == SESSION_FINISHED)
    }

    @Synchronized
    fun beginInstall(context: Context, snapshot: HotspotSnapshot, versionCode: Long): Boolean {
        if (snapshot != HotspotSnapshot.Idle && snapshot !is HotspotSnapshot.Finished) return false
        val store = store(context)
        if (!isSessionStopped(context) || versionCode <= 0L) return false
        return store.edit()
            .putString(KEY_OPERATION, OPERATION_INSTALL)
            .putString(KEY_INSTALL_PHASE, INSTALL_PHASE_CLAIMED)
            .putLong(KEY_INSTALL_VERSION, versionCode)
            .putLong(KEY_INSTALL_SESSION_ID, NO_INSTALL_SESSION)
            .putLong(KEY_OPERATION_STARTED_AT, System.currentTimeMillis())
            .commit()
    }

    @Synchronized
    fun awaitingInstallPermission(context: Context) {
        store(context).edit().putString(KEY_INSTALL_PHASE, INSTALL_PHASE_PERMISSION).commit()
    }

    @Synchronized
    fun markInstallSession(context: Context, sessionId: Int) {
        store(context).edit()
            .putString(KEY_INSTALL_PHASE, INSTALL_PHASE_COMMITTING)
            .putLong(KEY_INSTALL_SESSION_ID, sessionId.toLong())
            .commit()
    }

    @Synchronized
    fun finishInstall(context: Context) {
        val store = store(context)
        if (store.getString(KEY_OPERATION, "").orEmpty() == OPERATION_INSTALL) clearOperation(store)
    }

    @Synchronized
    fun installPhase(context: Context): String? {
        val store = store(context)
        return if (store.getString(KEY_OPERATION, "").orEmpty() == OPERATION_INSTALL) {
            store.getString(KEY_INSTALL_PHASE, null)
        } else {
            null
        }
    }

    @Synchronized
    fun recover(context: Context) {
        val store = store(context)
        val operation = store.getString(KEY_OPERATION, "").orEmpty()
        val startedAt = store.getLong(KEY_OPERATION_STARTED_AT, 0L)
        if (operation == OPERATION_INSTALL) {
            recoverInstall(context, store, startedAt)
        } else if (operation == OPERATION_SESSION) {
            clearOperation(store)
            store.edit().putString(KEY_SESSION_STATE, SESSION_IDLE).commit()
        }
    }

    private fun recoverInstall(context: Context, store: android.content.SharedPreferences, startedAt: Long) {
        val targetVersion = store.getLong(KEY_INSTALL_VERSION, Long.MAX_VALUE)
        val currentVersion = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        }.getOrDefault(0L)
        if (currentVersion >= targetVersion) {
            clearOperation(store)
            UpdateRepository.markInstalled(context, currentVersion)
            return
        }
        val sessionId = store.getLong(KEY_INSTALL_SESSION_ID, NO_INSTALL_SESSION).toInt()
        val sessionExists = sessionId >= 0 && context.packageManager.packageInstaller.mySessions.any { it.sessionId == sessionId }
        val phase = store.getString(KEY_INSTALL_PHASE, "").orEmpty()
        val maxAge = if (phase == INSTALL_PHASE_COMMITTING && sessionExists) STALE_COMMIT_MILLIS else STALE_INSTALL_MILLIS
        if (startedAt > 0L && System.currentTimeMillis() - startedAt > maxAge) clearOperation(store)
    }

    private fun clearOperation(store: android.content.SharedPreferences) {
        store.edit()
            .remove(KEY_OPERATION)
            .remove(KEY_INSTALL_PHASE)
            .remove(KEY_INSTALL_VERSION)
            .remove(KEY_INSTALL_SESSION_ID)
            .remove(KEY_OPERATION_STARTED_AT)
            .commit()
    }

    private fun store(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private const val PREFERENCES = "update_operation_gate"
    private const val KEY_OPERATION = "operation"
    private const val KEY_OPERATION_STARTED_AT = "operation_started_at"
    private const val KEY_SESSION_STATE = "session_state"
    private const val KEY_INSTALL_PHASE = "install_phase"
    private const val KEY_INSTALL_VERSION = "install_version"
    private const val KEY_INSTALL_SESSION_ID = "install_session_id"
    private const val OPERATION_SESSION = "session"
    private const val OPERATION_INSTALL = "install"
    private const val INSTALL_PHASE_CLAIMED = "claimed"
    private const val INSTALL_PHASE_PERMISSION = "permission"
    private const val INSTALL_PHASE_COMMITTING = "committing"
    private const val SESSION_IDLE = "idle"
    private const val SESSION_STARTING = "starting"
    private const val SESSION_ACTIVE = "active"
    private const val SESSION_PAUSED = "paused"
    private const val SESSION_FAILED = "failed"
    private const val SESSION_FINISHED = "finished"
    private const val NO_INSTALL_SESSION = -1L
    private const val STALE_INSTALL_MILLIS = 15 * 60_000L
    private const val STALE_COMMIT_MILLIS = 12 * 60 * 60_000L
}
