package com.github.darel919.hopbridge

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import com.github.darel919.hopbridge.hotspot.HotspotCustomizationAvailability
import com.github.darel919.hopbridge.hotspot.HotspotSettings
import com.github.darel919.hopbridge.hotspot.HotspotSettingsValidation
import com.github.darel919.hopbridge.hotspot.HotspotSettingsValidator
import com.github.darel919.hopbridge.hotspot.HotspotSnapshot
import com.github.darel919.hopbridge.hotspot.HotspotSnapshotObserver
import com.github.darel919.hopbridge.hotspot.LocalOnlyHotspotService
import com.github.darel919.hopbridge.hotspot.QuickSettingsRequestClaim
import com.github.darel919.hopbridge.hotspot.QuickSettingsTileRequestGate
import com.github.darel919.hopbridge.hotspot.RememberedHotspotCredentialsCoordinator
import com.github.darel919.hopbridge.hotspot.RememberedHotspotCredentialsNotice
import com.github.darel919.hopbridge.hotspot.RememberedHotspotCredentialsRead
import com.github.darel919.hopbridge.hotspot.RememberedHotspotCredentialsState
import com.github.darel919.hopbridge.proxy.ProxyDiagnosticReport
import com.github.darel919.hopbridge.ui.HotspotHomeScreen
import com.github.darel919.hopbridge.ui.HopBridgeTheme
import com.github.darel919.hopbridge.ui.SetupNotice
import com.github.darel919.hopbridge.ui.SetupNoticeAction
import com.github.darel919.hopbridge.update.UpdateInstallResult
import com.github.darel919.hopbridge.update.UpdateInstaller
import com.github.darel919.hopbridge.update.UpdateOperationGate
import com.github.darel919.hopbridge.update.UpdateRepository
import com.github.darel919.hopbridge.update.UpdateScheduler
import com.github.darel919.hopbridge.update.UpdateStatus
import com.github.darel919.hopbridge.update.UpdateUiState

class MainActivity : ComponentActivity() {
    private val snapshot = mutableStateOf<HotspotSnapshot>(HotspotSnapshot.Idle)
    private val updateState = mutableStateOf(UpdateUiState(UpdateStatus.IDLE))
    private val notice = mutableStateOf<SetupNotice?>(null)
    private val keepScreenOn = mutableStateOf(false)
    private val idleUplinkLabel = mutableStateOf("Checking network")
    private val hotspotSettings = mutableStateOf(HotspotSettings())
    private val requireGuestApproval = mutableStateOf(false)
    private val rememberedCredentialsState = mutableStateOf(RememberedHotspotCredentialsState())
    private var hotspotService: LocalOnlyHotspotService? = null
    private var serviceBound = false
    private var selectedByteLimit: Long? = null
    private var selectedVerificationEndpoint: String? = null
    private var selectedHotspotSettings = HotspotSettings()
    private val rememberedCredentialsCoordinator by lazy {
        RememberedHotspotCredentialsCoordinator(
            context = this,
            isActivityCurrent = ::isCredentialActivityCurrent,
            onStateChanged = { rememberedCredentialsState.value = it },
            onNotice = ::showRememberedCredentialNotice,
        )
    }
    private var pendingDiagnosticsExport: String? = null
    private val quickSettingsRequestGate by lazy { QuickSettingsTileRequestGate(this) }
    private lateinit var updatePreferences: android.content.SharedPreferences
    private val updatePreferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        updateState.value = UpdateRepository.state(this)
    }
    private val diagnosticsExportRequest = registerForActivityResult(CreateDocument("text/plain")) { uri ->
        val report = pendingDiagnosticsExport
        pendingDiagnosticsExport = null
        if (uri != null && report != null) {
            runCatching {
                val output = contentResolver.openOutputStream(uri) ?: error("Android could not open the selected file.")
                output.use { it.write(report.toByteArray(Charsets.UTF_8)) }
            }.onFailure {
                notice.value = SetupNotice(
                    title = "Diagnostic report not saved",
                    message = "Android could not write the selected file. Choose another location and try again.",
                )
            }
        }
    }

    private val snapshotObserver: HotspotSnapshotObserver = { next ->
        snapshot.value = next
        rememberedCredentialsCoordinator.snapshotChanged(next)
        processPendingQuickSettingsToggle(next)
        if (next == HotspotSnapshot.Idle || next is HotspotSnapshot.Finished) {
            UpdateScheduler.downloadAvailableAfterSession(this)
        }
        if (next is HotspotSnapshot.Active || next is HotspotSnapshot.Paused) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val connectedService = (binder as? LocalOnlyHotspotService.HotspotBinder)?.service() ?: return
            hotspotService = connectedService
            connectedService.addObserver(snapshotObserver)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hotspotService = null
            if (snapshot.value != HotspotSnapshot.Idle && snapshot.value !is HotspotSnapshot.Finished) {
                snapshotObserver(HotspotSnapshot.Failed("The sharing service stopped. Start a new session to retry."))
            }
        }
    }

    private val locationPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            continueStartAfterPermission()
        } else {
            val message = if (result[Manifest.permission.ACCESS_COARSE_LOCATION] == true) {
                "Android granted approximate location only. Local hotspot and Wi-Fi Direct setup require precise location permission. Choose precise access in app settings."
            } else {
                "Android requires precise location permission to create a local hotspot or Wi-Fi Direct group."
            }
            notice.value = SetupNotice(
                title = "Precise location required",
                message = message,
                action = SetupNoticeAction.OpenAppSettings,
            )
        }
    }

    private val nearbyWifiPermissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            continueStartAfterPermission()
        } else {
            notice.value = SetupNotice(
                title = "Nearby-device access required",
                message = "Android needs nearby-device permission to apply a custom Wi-Fi name and password. Your entered values are still available in this screen.",
                action = SetupNoticeAction.OpenAppSettings,
            )
        }
    }

    private fun continueStartAfterPermission() {
        val setupNotice = missingPrerequisiteNotice()
        if (setupNotice != null) {
            notice.value = setupNotice
            return
        }
        if (selectedHotspotSettings.customCredentialsRequested &&
            HotspotCustomizationAvailability.current().available &&
            checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED
        ) {
            nearbyWifiPermissionRequest.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
            return
        }
        if (currentNetworkNeedsCostConsent()) {
            notice.value = SetupNotice(
                title = "Confirm upstream data use?",
                message = "The upstream may use metered data or hide its underlying cost through a VPN route. HopBridge estimates relayed bytes, but the estimate is not a carrier billing figure.",
                action = SetupNoticeAction.ConfirmMeteredStart,
            )
            return
        }
        startHotspotWhenReady(allowMetered = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedByteLimit = if (savedInstanceState?.getBoolean(STATE_HAS_BYTE_LIMIT) == true) {
            savedInstanceState.getLong(STATE_BYTE_LIMIT)
        } else {
            null
        }
        selectedVerificationEndpoint = savedInstanceState?.getString(STATE_VERIFICATION_ENDPOINT)
        restoreRememberedHotspotCredentials()
        selectedHotspotSettings = hotspotSettings.value
        pendingDiagnosticsExport = savedInstanceState?.getString(STATE_DIAGNOSTICS_EXPORT)
        quickSettingsRequestGate.restore(savedInstanceState)
        updatePreferences = getSharedPreferences("release_updates", Context.MODE_PRIVATE)
        requireGuestApproval.value = LocalOnlyHotspotService.readRequireGuestApproval(this)
        receiveQuickSettingsToggle(intent)
        updateState.value = UpdateRepository.state(this)
        LocalOnlyHotspotService.prepareNotifications(this)
        setContent {
            HopBridgeTheme {
                HotspotHomeScreen(
                    snapshot = snapshot.value,
                    updateState = updateState.value,
                    notice = notice.value,
                    keepScreenOn = keepScreenOn.value,
                    idleUplinkLabel = idleUplinkLabel.value,
                    hotspotSettings = hotspotSettings.value,
                    requireGuestApproval = requireGuestApproval.value,
                    rememberHotspotCredentials = rememberedCredentialsState.value.enabled,
                    rememberedHotspotCredentialsUnavailable = rememberedCredentialsState.value.unavailable,
                    customizationAvailability = HotspotCustomizationAvailability.current(),
                    onHotspotSettingsChange = {
                        rememberedCredentialsCoordinator.draftChanged()
                        hotspotSettings.value = it
                    },
                    onRememberHotspotCredentialsChange = ::setRememberHotspotCredentials,
                    onRequireGuestApprovalChange = ::setRequireGuestApproval,
                    onStart = { settings, byteLimit, verificationEndpoint, approvalRequired ->
                        requestHotspotStart(settings, byteLimit, verificationEndpoint, approvalRequired)
                    },
                    onStop = ::requestHotspotStop,
                    onApprove = ::approvePeer,
                    onReject = ::rejectPeer,
                    onResume = { requestResume(allowMetered = false) },
                    onPacEnabledChange = ::setPacEnabled,
                    onPlainHttpForwardingEnabledChange = ::setPlainHttpForwardingEnabled,
                    onSocks5ForwardingEnabledChange = ::setSocks5ForwardingEnabled,
                    onKeepScreenOn = ::setKeepScreenOn,
                    onDismissNotice = { notice.value = null },
                    onNoticeAction = ::performNoticeAction,
                    onCheckUpdates = { UpdateScheduler.checkNow(this) },
                    onDownloadMeteredUpdate = { UpdateScheduler.checkNow(this, allowMeteredDownload = true) },
                    onInstallUpdate = ::installUpdate,
                    onExportDiagnostics = ::exportDiagnostics,
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_HAS_BYTE_LIMIT, selectedByteLimit != null)
        selectedByteLimit?.let { outState.putLong(STATE_BYTE_LIMIT, it) }
        outState.putString(STATE_VERIFICATION_ENDPOINT, selectedVerificationEndpoint)
        outState.putString(STATE_DIAGNOSTICS_EXPORT, pendingDiagnosticsExport)
        quickSettingsRequestGate.save(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveQuickSettingsToggle(intent)
    }

    override fun onStart() {
        super.onStart()
        updatePreferences.registerOnSharedPreferenceChangeListener(updatePreferenceListener)
        updateState.value = UpdateRepository.state(this)
        refreshIdleUplinkLabel()
        applyScreenOnFlag()
        serviceBound = bindService(
            Intent(this, LocalOnlyHotspotService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE,
        )
        if (!serviceBound) {
            notice.value = SetupNotice(
                title = "Sharing service unavailable",
                message = "Android could not connect to the local sharing service. Close and reopen HopBridge, then retry.",
            )
        }
    }

    override fun onResume() {
        super.onResume()
        refreshIdleUplinkLabel()
        when (UpdateInstaller.resumeAfterPermission(this)) {
            UpdateInstallResult.FAILED -> notice.value = SetupNotice(
                title = "Update not installed",
                message = UpdateRepository.state(this).message ?: "Android did not start the update installer.",
            )
            else -> Unit
        }
    }

    override fun onStop() {
        updatePreferences.unregisterOnSharedPreferenceChangeListener(updatePreferenceListener)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (serviceBound) {
            hotspotService?.removeObserver(snapshotObserver)
            unbindService(serviceConnection)
            serviceBound = false
        }
        hotspotService = null
        super.onStop()
    }

    override fun onDestroy() {
        rememberedCredentialsCoordinator.destroy()
        super.onDestroy()
    }

    private fun requestHotspotStart(
        settings: HotspotSettings,
        byteLimit: Long?,
        verificationEndpoint: String?,
        approvalRequired: Boolean = requireGuestApproval.value,
    ) {
        if (snapshot.value == HotspotSnapshot.Starting || snapshot.value is HotspotSnapshot.Active) return
        if (rememberedCredentialsState.value.restorePending) {
            notice.value = SetupNotice(
                title = "Saved Wi-Fi details are loading",
                message = "Wait for the saved details to load, then start sharing again.",
            )
            return
        }
        val validation = HotspotSettingsValidator.validate(settings)
        if (validation is HotspotSettingsValidation.Invalid) {
            notice.value = SetupNotice("Check Wi-Fi details", validation.message)
            return
        }
        if (UpdateOperationGate.installPhase(this) != null) {
            notice.value = SetupNotice(
                title = "Update installation is in progress",
                message = "Wait for Android to finish the update installer, then start the hotspot again.",
            )
            return
        }
        selectedHotspotSettings = settings
        hotspotSettings.value = settings
        selectedByteLimit = byteLimit
        selectedVerificationEndpoint = verificationEndpoint
        requireGuestApproval.value = approvalRequired
        if (!hasPreciseLocationPermission()) {
            locationPermissionRequest.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
            )
            return
        }
        continueStartAfterPermission()
    }

    private fun startHotspotWhenReady(allowMetered: Boolean) {
        val setupNotice = missingPrerequisiteNotice()
        if (setupNotice != null) {
            notice.value = setupNotice
            return
        }
        if (!UpdateOperationGate.beginSession(this)) {
            notice.value = SetupNotice(
                title = "Update installation is in progress",
                message = "Android is installing an update. Wait for the installer to finish, then start the hotspot again.",
            )
            return
        }
        try {
            LocalOnlyHotspotService.start(
                this,
                selectedHotspotSettings,
                allowMetered,
                selectedByteLimit,
                selectedVerificationEndpoint,
                requireGuestApproval.value,
            )
        } catch (failure: SecurityException) {
            UpdateOperationGate.cancelSessionStart(this)
            notice.value = SetupNotice(
                title = "Permission changed",
                message = "Android denied sharing startup. Check precise location, nearby-device, and notification permissions, then retry.",
                action = SetupNoticeAction.OpenAppSettings,
            )
        } catch (failure: IllegalStateException) {
            UpdateOperationGate.cancelSessionStart(this)
            notice.value = SetupNotice(
                title = "Sharing could not start",
                message = "Android could not start the foreground service. Return to HopBridge and retry.",
            )
        }
    }

    private fun installUpdate(state: UpdateUiState) {
        val versionCode = state.versionCode
        val currentService = hotspotService
        val installClaimed = versionCode?.let { requestedVersionCode ->
            if (currentService == null) {
                UpdateOperationGate.beginInstall(this, snapshot.value, requestedVersionCode)
            } else {
                currentService.beginUpdateInstall(requestedVersionCode)
            }
        } == true
        if (!installClaimed) {
            notice.value = SetupNotice(
                title = "Stop sharing to install",
                message = "Updates can be installed only when the session is Idle or Finished. Stop or finish sharing, then choose Install update again.",
            )
            return
        }
        when (UpdateInstaller.start(this, state)) {
            UpdateInstallResult.FAILED -> notice.value = SetupNotice(
                title = "Update not installed",
                message = UpdateRepository.state(this).message ?: "The update did not pass verification.",
            )
            else -> Unit
        }
    }

    private fun requestHotspotStop() {
        val currentService = hotspotService
        if (currentService != null) currentService.stopHotspotSession() else LocalOnlyHotspotService.stop(this)
    }

    private fun receiveQuickSettingsToggle(intent: Intent?) {
        quickSettingsRequestGate.receive(intent)
        if (hotspotService != null) processPendingQuickSettingsToggle(snapshot.value)
    }

    private fun processPendingQuickSettingsToggle(currentSnapshot: HotspotSnapshot) {
        if (hotspotService == null) return
        when (quickSettingsRequestGate.claimPending()) {
            QuickSettingsRequestClaim.NONE -> return
            QuickSettingsRequestClaim.STORAGE_FAILED -> {
                notice.value = SetupNotice(
                    title = "Quick Settings action unavailable",
                    message = "Android could not record this tile action. Open HopBridge and start or stop sharing there.",
                )
                return
            }
            QuickSettingsRequestClaim.CLAIMED -> Unit
        }
        if (currentSnapshot.hasStoppableSession) {
            requestHotspotStop()
        } else {
            requestHotspotStart(hotspotSettings.value, byteLimit = null, verificationEndpoint = null)
        }
    }

    private fun requestResume(allowMetered: Boolean) {
        if (!allowMetered && currentNetworkNeedsCostConsent()) {
            notice.value = SetupNotice(
                title = "Confirm upstream data use?",
                message = "The upstream may use metered data or hide its underlying cost through a VPN route. Existing streams were closed when the network changed. Confirm before resuming the proxy.",
                action = SetupNoticeAction.ConfirmMeteredResume,
            )
            return
        }
        hotspotService?.resumeSharing(allowMetered) ?: run {
            notice.value = SetupNotice(
                title = "Sharing service unavailable",
                message = "Reconnect to HopBridge, then retry resume or stop the session.",
            )
        }
    }

    private fun approvePeer() {
        if (hotspotService?.approvePendingPeer() != true) {
            notice.value = SetupNotice(
                title = "No device is waiting",
                message = "The connection request expired. Ask the device to retry its proxy request.",
            )
        }
    }

    private fun rejectPeer() {
        hotspotService?.rejectPendingPeer()
    }

    private fun setPacEnabled(enabled: Boolean) {
        val service = hotspotService
        if (service == null) {
            notice.value = SetupNotice(
                title = "Sharing service unavailable",
                message = "Reconnect to HopBridge before changing automatic setup. Manual proxy settings remain available.",
            )
            return
        }
        service.setPacEnabled(enabled)
    }

    private fun setPlainHttpForwardingEnabled(enabled: Boolean) {
        val service = hotspotService
        if (service == null) {
            notice.value = SetupNotice(
                title = "Sharing service unavailable",
                message = "Reconnect to HopBridge before changing public HTTP forwarding.",
            )
            return
        }
        service.setPlainHttpForwardingEnabled(enabled)
    }

    private fun setSocks5ForwardingEnabled(enabled: Boolean) {
        val service = hotspotService
        if (service == null) {
            notice.value = SetupNotice(
                title = "Sharing service unavailable",
                message = "Reconnect to HopBridge before changing SOCKS5 forwarding.",
            )
            return
        }
        service.setSocks5ForwardingEnabled(enabled)
    }

    private fun setKeepScreenOn(enabled: Boolean) {
        keepScreenOn.value = enabled
        applyScreenOnFlag()
    }

    private fun restoreRememberedHotspotCredentials() {
        rememberedCredentialsCoordinator.restore { result ->
            when (result) {
                RememberedHotspotCredentialsRead.Empty -> {
                    hotspotSettings.value = hotspotSettings.value.copy(ssid = "", passphrase = "")
                    selectedHotspotSettings = hotspotSettings.value
                }
                is RememberedHotspotCredentialsRead.Saved -> {
                    if (HotspotCustomizationAvailability.current().available) {
                        hotspotSettings.value = hotspotSettings.value.copy(ssid = result.credentials.ssid, passphrase = result.credentials.passphrase)
                        selectedHotspotSettings = hotspotSettings.value
                        rememberedCredentialsCoordinator.snapshotChanged(snapshot.value)
                    }
                }
                RememberedHotspotCredentialsRead.Corrupt,
                RememberedHotspotCredentialsRead.Unavailable -> Unit
            }
        }
    }

    private fun setRememberHotspotCredentials(enabled: Boolean) {
        rememberedCredentialsCoordinator.setEnabled(enabled, hotspotSettings.value, snapshot.value)
    }

    private fun setRequireGuestApproval(enabled: Boolean) {
        if (snapshot.value.hasStoppableSession) {
            notice.value = SetupNotice(
                title = "Stop sharing to change approval",
                message = "Require guest approval applies to the next session. Stop the current session before changing this setting.",
            )
            return
        }
        LocalOnlyHotspotService.saveRequireGuestApproval(this, enabled)
        requireGuestApproval.value = enabled
    }

    private fun isCredentialActivityCurrent(): Boolean = !isFinishing && !isChangingConfigurations && !isDestroyed

    private fun showRememberedCredentialNotice(reason: RememberedHotspotCredentialsNotice) {
        notice.value = when (reason) {
            RememberedHotspotCredentialsNotice.CorruptRecord -> SetupNotice(
                title = "Saved Wi-Fi details could not be read",
                message = "The saved details failed their integrity check and were not used. Enter them again; sharing will not start automatically.",
            )
            RememberedHotspotCredentialsNotice.Unavailable -> SetupNotice(
                title = "Saved Wi-Fi details unavailable",
                message = "Android could not unlock the saved details. They were not used. Turn off remembering to remove them, or enter the details again.",
            )
            RememberedHotspotCredentialsNotice.Unsupported -> SetupNotice(
                title = "Saved Wi-Fi details unavailable",
                message = "Custom Wi-Fi details are not supported on this Android version. Android will provide protected network details instead.",
            )
            RememberedHotspotCredentialsNotice.InvalidOptIn -> SetupNotice(
                title = "Enter custom Wi-Fi details first",
                message = "Enter a valid Wi-Fi name and password before asking HopBridge to remember them.",
            )
            RememberedHotspotCredentialsNotice.ClearFailed -> SetupNotice(
                title = "Saved Wi-Fi details were not removed",
                message = "The active hotspot reservation was left unchanged. Check app storage, then turn remembering off again.",
            )
            RememberedHotspotCredentialsNotice.SaveFailedAndCleared -> SetupNotice(
                title = "Wi-Fi details not remembered",
                message = "Android started the current reservation, but HopBridge could not save its details. The active hotspot is unchanged. Turn Remember on again to retry.",
            )
            RememberedHotspotCredentialsNotice.SaveFailedAndUnavailable -> SetupNotice(
                title = "Wi-Fi details not remembered",
                message = "Android started the current reservation, but HopBridge could not save or clear remembered details. The active hotspot is unchanged. Turn Remember off to retry removing them.",
            )
        }
    }

    private fun exportDiagnostics(counts: Map<String, Long>) {
        pendingDiagnosticsExport = ProxyDiagnosticReport.render(counts)
        diagnosticsExportRequest.launch("hopbridge-diagnostics.txt")
    }

    private fun applyScreenOnFlag() {
        if (keepScreenOn.value && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun missingPrerequisiteNotice(): SetupNotice? {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)) {
            return SetupNotice("Wi-Fi hardware unavailable", "Android does not report Wi-Fi hardware on this device.")
        }
        if (!checkNotNull(getSystemService(LocationManager::class.java)).isLocationEnabled) {
            return SetupNotice(
                "Turn on Location",
                "Android requires Location Services before HopBridge can create a local hotspot or Wi-Fi Direct group.",
                SetupNoticeAction.OpenLocationSettings,
            )
        }
        if (!checkNotNull(getSystemService(NotificationManager::class.java)).areNotificationsEnabled()) {
            return SetupNotice(
                "Enable notifications",
                "HopBridge needs its ongoing notification so you can stop sharing while the screen is locked.",
                SetupNoticeAction.OpenNotificationSettings,
            )
        }
        return null
    }

    private fun performNoticeAction(action: SetupNoticeAction) {
        notice.value = null
        when (action) {
            SetupNoticeAction.OpenAppSettings -> startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:$packageName")),
            )
            SetupNoticeAction.OpenLocationSettings -> startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            SetupNoticeAction.OpenNotificationSettings -> startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
            SetupNoticeAction.ConfirmMeteredStart -> startHotspotWhenReady(allowMetered = true)
            SetupNoticeAction.ConfirmMeteredResume -> requestResume(allowMetered = true)
            SetupNoticeAction.OpenSource -> startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/darel919/HopBridge")),
            )
        }
    }

    private fun currentNetworkNeedsCostConsent(): Boolean {
        val connectivityManager = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun refreshIdleUplinkLabel() {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        val network = connectivityManager?.activeNetwork
        val capabilities = if (connectivityManager != null && network != null) {
            connectivityManager.getNetworkCapabilities(network)
        } else {
            null
        }
        idleUplinkLabel.value = when {
            capabilities == null -> "No active network"
            !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "Unvalidated network"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN route · underlying source unknown"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            else -> "Unknown network"
        }
    }

    private fun hasPreciseLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val STATE_HAS_BYTE_LIMIT = "HopBridge.pending_start.has_byte_limit"
        const val STATE_BYTE_LIMIT = "HopBridge.pending_start.byte_limit"
        const val STATE_VERIFICATION_ENDPOINT = "HopBridge.pending_start.verification_endpoint"
        const val STATE_DIAGNOSTICS_EXPORT = "HopBridge.pending_diagnostics_export"
    }
}
