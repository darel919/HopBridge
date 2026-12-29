package com.github.darel919.net2share.hotspot

import android.content.Context

internal data class RememberedHotspotCredentialsState(
    val enabled: Boolean = false,
    val unavailable: Boolean = false,
    val restorePending: Boolean = true,
)

internal enum class RememberedHotspotCredentialsNotice {
    CorruptRecord,
    Unavailable,
    Unsupported,
    InvalidOptIn,
    ClearFailed,
    SaveFailedAndCleared,
    SaveFailedAndUnavailable,
}

internal class RememberedHotspotCredentialsCoordinator(
    context: Context,
    private val isActivityCurrent: () -> Boolean,
    private val onStateChanged: (RememberedHotspotCredentialsState) -> Unit,
    private val onNotice: (RememberedHotspotCredentialsNotice) -> Unit,
) {
    private val store = RememberedHotspotCredentialsStore(context)
    private var state = RememberedHotspotCredentialsState()
    private var operationVersion = 0L
    private var rememberedSessionId: Long? = null
    private var queuedSaveSessionId: Long? = null
    private var destroyed = false

    fun restore(onResult: (RememberedHotspotCredentialsRead) -> Unit) {
        val version = operationVersion
        store.readAsync { result ->
            if (!isCurrent(version)) return@readAsync
            state = when (result) {
                RememberedHotspotCredentialsRead.Empty,
                RememberedHotspotCredentialsRead.Corrupt -> RememberedHotspotCredentialsState(restorePending = false)
                is RememberedHotspotCredentialsRead.Saved -> RememberedHotspotCredentialsState(
                    enabled = true,
                    unavailable = store.hasLatchedFailure(),
                    restorePending = false,
                )
                RememberedHotspotCredentialsRead.Unavailable -> RememberedHotspotCredentialsState(
                    enabled = true,
                    unavailable = true,
                    restorePending = false,
                )
            }
            onStateChanged(state)
            when (result) {
                RememberedHotspotCredentialsRead.Corrupt -> onNotice(RememberedHotspotCredentialsNotice.CorruptRecord)
                RememberedHotspotCredentialsRead.Unavailable -> onNotice(RememberedHotspotCredentialsNotice.Unavailable)
                is RememberedHotspotCredentialsRead.Saved -> {
                    if (!HotspotCustomizationAvailability.current().available) {
                        state = state.copy(unavailable = true)
                        onStateChanged(state)
                        onNotice(RememberedHotspotCredentialsNotice.Unsupported)
                    } else if (state.unavailable) {
                        onNotice(RememberedHotspotCredentialsNotice.Unavailable)
                    }
                }
                RememberedHotspotCredentialsRead.Empty -> Unit
            }
            onResult(result)
        }
    }

    fun draftChanged() {
        operationVersion += 1
        if (state.restorePending) {
            state = state.copy(restorePending = false)
            onStateChanged(state)
        }
    }

    fun setEnabled(enabled: Boolean, draft: HotspotSettings, snapshot: HotspotSnapshot) {
        if (!enabled) {
            clearRememberedCredentials()
            return
        }
        enableRememberedCredentials(draft, snapshot)
    }

    fun snapshotChanged(snapshot: HotspotSnapshot) {
        rememberConfirmedCredentials(snapshot)
    }

    fun destroy() {
        destroyed = true
        operationVersion += 1
    }

    private fun clearRememberedCredentials() {
        val version = ++operationVersion
        queuedSaveSessionId = null
        rememberedSessionId = null
        state = state.copy(enabled = false, restorePending = false)
        onStateChanged(state)
        store.beginExplicitRetry()
        store.clearAsync { cleared ->
            if (!isCurrent(version)) return@clearAsync
            state = if (cleared) {
                state.copy(enabled = false, unavailable = false)
            } else {
                state.copy(enabled = true, unavailable = true)
            }
            onStateChanged(state)
            if (!cleared) onNotice(RememberedHotspotCredentialsNotice.ClearFailed)
        }
    }

    private fun enableRememberedCredentials(draft: HotspotSettings, snapshot: HotspotSnapshot) {
        val hasConfirmedSession = confirmedCustomCredentials(snapshot) != null
        val hasValidDraft = HotspotSettingsValidator.validate(draft) is HotspotSettingsValidation.Custom
        if (!hasConfirmedSession && !hasValidDraft) {
            onNotice(RememberedHotspotCredentialsNotice.InvalidOptIn)
            return
        }
        operationVersion += 1
        store.beginExplicitRetry()
        queuedSaveSessionId = null
        state = state.copy(enabled = true, unavailable = false, restorePending = false)
        onStateChanged(state)
        rememberConfirmedCredentials(snapshot)
    }

    private fun rememberConfirmedCredentials(snapshot: HotspotSnapshot) {
        if (!state.enabled || store.hasLatchedFailure()) return
        val (sessionId, credentials) = confirmedCustomCredentials(snapshot) ?: return
        if (rememberedSessionId == sessionId || queuedSaveSessionId == sessionId) return
        queuedSaveSessionId = sessionId
        val version = ++operationVersion
        store.saveAsync(credentials) { result ->
            if (!isCurrent(version)) return@saveAsync
            queuedSaveSessionId = null
            when (result) {
                RememberedHotspotCredentialsWrite.Saved -> {
                    rememberedSessionId = sessionId
                    state = state.copy(unavailable = false)
                }
                RememberedHotspotCredentialsWrite.FailedAndCleared -> {
                    rememberedSessionId = null
                    state = state.copy(enabled = false, unavailable = false)
                    onNotice(RememberedHotspotCredentialsNotice.SaveFailedAndCleared)
                }
                RememberedHotspotCredentialsWrite.FailedAndUnavailable -> {
                    state = state.copy(enabled = true, unavailable = true)
                    onNotice(RememberedHotspotCredentialsNotice.SaveFailedAndUnavailable)
                }
            }
            onStateChanged(state)
        }
    }

    private fun confirmedCustomCredentials(snapshot: HotspotSnapshot): Pair<Long, HotspotCredentials>? = when (snapshot) {
        is HotspotSnapshot.Active -> if (snapshot.customCredentialsConfirmed) {
            snapshot.sessionId to HotspotCredentials(snapshot.ssid, snapshot.passphrase)
        } else {
            null
        }
        is HotspotSnapshot.Paused -> if (snapshot.customCredentialsConfirmed) {
            snapshot.sessionId to HotspotCredentials(snapshot.ssid, snapshot.passphrase)
        } else {
            null
        }
        else -> null
    }

    private fun isCurrent(version: Long): Boolean =
        !destroyed && version == operationVersion && isActivityCurrent()
}
