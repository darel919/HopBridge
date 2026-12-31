package com.github.darel919.net2share.hotspot

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import com.github.darel919.net2share.MainActivity
import com.github.darel919.net2share.R
import com.github.darel919.net2share.enhanced.EnhancedSessionCoordinator
import com.github.darel919.net2share.enhanced.EnhancedSessionState
import com.github.darel919.net2share.update.UpdateOperationGate
import com.github.darel919.net2share.usage.TrafficHistoryAccess
import java.util.concurrent.Executor
import java.util.concurrent.Executors

class LocalOnlyHotspotService : Service() {
    private val binder = HotspotBinder()
    private val observers = linkedSetOf<HotspotSnapshotObserver>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val historyExecutor = Executors.newSingleThreadExecutor()
    private var lastHistoryFlush = 0L
    private val trafficHistory by lazy { TrafficHistoryAccess.get(this) }
    private val refreshTask = Runnable { refreshSession() }
    private val wakeLeaseRenewal = Runnable { renewWakeLease() }
    private lateinit var session: LocalOnlyHotspotSession
    private var foreground = false
    private var stopRequested = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockStartedAtElapsed = 0L
    private var publishedSnapshot: HotspotSnapshot = HotspotSnapshot.Idle
    private var enhancedCoordinator: EnhancedSessionCoordinator? = null

    inner class HotspotBinder : Binder() {
        fun service(): LocalOnlyHotspotService = this@LocalOnlyHotspotService
    }

    override fun onCreate() {
        super.onCreate()
        val connectivityManager = checkNotNull(getSystemService(ConnectivityManager::class.java))
        val wifiManager = checkNotNull(getSystemService(WifiManager::class.java))
        val wifiDirectManager = getSystemService(WifiP2pManager::class.java)
        val callbackExecutor = Executor { command -> mainHandler.post(command) }
        val hotspotAdapter = HotspotAdapter(
            LocalOnlyHotspotAdapter(wifiManager, callbackExecutor),
            WifiDirectGroupOwnerAdapter(this, wifiDirectManager, wifiManager, connectivityManager, mainHandler),
        )
        session = LocalOnlyHotspotSession(
            hotspotAdapter,
            wifiManager,
            connectivityManager,
            mainHandler,
            ::onSnapshotChanged,
            trafficHistory::record,
            trafficHistory::recordFailure,
        )
        val interrupted = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_UNCLEAN_EXIT, false)
        if (interrupted) {
            getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY_UNCLEAN_EXIT, false).commit()
            publishedSnapshot = HotspotSnapshot.Failed("A previous sharing session ended unexpectedly. net2share returned to Idle and did not restore access.")
            UpdateOperationGate.publishSessionSnapshot(this, publishedSnapshot)
        }
        prepareNotifications(this)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startHotspotSession(
                intent.getBooleanExtra(EXTRA_ALLOW_METERED, false),
                intent.getLongExtra(EXTRA_BYTE_LIMIT, 0L).takeIf { it > 0L },
                intent.getStringExtra(EXTRA_VERIFICATION_ENDPOINT),
                intent.getBooleanExtra(EXTRA_REQUIRE_GUEST_APPROVAL, false),
                HotspotSettings(
                    intent.getStringExtra(EXTRA_SSID).orEmpty(),
                    intent.getStringExtra(EXTRA_PASSPHRASE).orEmpty(),
                    sharingMode = intent.getStringExtra(EXTRA_SHARING_MODE)?.let { runCatching { SharingMode.valueOf(it) }.getOrDefault(SharingMode.AUTOMATIC) } ?: SharingMode.AUTOMATIC,
                    upstreamPolicy = intent.getStringExtra(EXTRA_UPSTREAM_POLICY)?.let { runCatching { UpstreamPolicy.valueOf(it) }.getOrDefault(UpstreamPolicy.VPN_REQUIRED) } ?: UpstreamPolicy.VPN_REQUIRED,
                ),
            )
            ACTION_STOP -> stopHotspotSession()
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    internal fun addObserver(observer: HotspotSnapshotObserver) {
        observers += observer
        observer(publishedSnapshot)
    }

    internal fun snapshot(): HotspotSnapshot = publishedSnapshot

    internal fun removeObserver(observer: HotspotSnapshotObserver) {
        observers -= observer
    }

    fun approvePendingPeer(): Boolean = session.approvePendingPeer()

    fun rejectPendingPeer(): Boolean = session.rejectPendingPeer()

    fun isPacEnabled(): Boolean = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getBoolean(KEY_PAC_ENABLED, PAC_ENABLED_BY_DEFAULT)

    fun setPacEnabled(enabled: Boolean) {
        getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PAC_ENABLED, enabled)
            .apply()
        session.setPacEnabled(enabled)
    }

    fun setPlainHttpForwardingEnabled(enabled: Boolean) {
        getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PLAIN_HTTP_FORWARDING_ENABLED, enabled)
            .apply()
        session.setPlainHttpForwardingEnabled(enabled)
    }

    fun setSocks5ForwardingEnabled(enabled: Boolean) {
        getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SOCKS5_FORWARDING_ENABLED, enabled)
            .apply()
        session.setSocks5ForwardingEnabled(enabled)
    }

    fun beginUpdateInstall(versionCode: Long): Boolean = UpdateOperationGate.beginInstall(this, publishedSnapshot, versionCode)

    fun resumeSharing(allowMetered: Boolean) {
        if (publishedSnapshot !is HotspotSnapshot.Paused) return
        if (!ensureWakeLease()) {
            session.failBeforeStart("Android could not keep the CPU available for this session. Check power manager availability, then retry.")
            return
        }
        session.resume(allowMetered)
    }

    fun stopHotspotSession() {
        stopEnhancedGate()
        if (!::session.isInitialized) return
        stopRequested = true
        session.stop()
        releaseWakeLease()
        finishStopRequestIfReady()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(refreshTask)
        stopEnhancedGate()
        releaseWakeLease()
        if (::session.isInitialized) {
            session.stop()
            if (session.snapshot() is HotspotSnapshot.Idle || session.snapshot() is HotspotSnapshot.Finished) {
                setUncleanExit(false)
            }
        }
        historyExecutor.execute(::flushTrafficHistory)
        historyExecutor.shutdown()
        super.onDestroy()
    }

    private fun startHotspotSession(
        allowMetered: Boolean,
        byteLimit: Long?,
        verificationEndpoint: String?,
        requireGuestApproval: Boolean,
        settings: HotspotSettings,
    ) {
        if (UpdateOperationGate.installPhase(this) != null) return
        if (publishedSnapshot == HotspotSnapshot.Starting || publishedSnapshot is HotspotSnapshot.Active) return
        if (!ensureWakeLease()) {
            session.failBeforeStart("Android could not keep the CPU available for this session. Check power manager availability, then retry.")
            return
        }
        setUncleanExit(true)
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(HotspotSnapshot.Starting),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
            foreground = true
        } catch (failure: RuntimeException) {
            releaseWakeLease()
            setUncleanExit(false)
            session.failBeforeStart("Android could not show the sharing notification. Enable notifications and retry.")
            return
        }
        if (settings.sharingMode == SharingMode.ENHANCED) {
            startEnhancedGate(settings)
            return
        }
        session.start(
            prerequisiteFailure(settings),
            settings,
            allowMetered,
            byteLimit,
            verificationEndpoint,
            isPacEnabled(),
            isPlainHttpForwardingEnabled(),
            requireGuestApproval,
            isSocks5ForwardingEnabled(),
        )
    }

    private fun startEnhancedGate(settings: HotspotSettings) {
        enhancedCoordinator?.close()
        val coordinator = EnhancedSessionCoordinator(applicationContext)
        enhancedCoordinator = coordinator
        coordinator.setListener { state, message ->
            if (state != EnhancedSessionState.ERROR) return@setListener
            mainHandler.post {
                if (enhancedCoordinator !== coordinator) return@post
                session.failBeforeStart(message ?: ENHANCED_SHARING_UNAVAILABLE_MESSAGE)
                coordinator.close()
                enhancedCoordinator = null
            }
        }
        coordinator.start(settings.upstreamPolicy)
    }

    private fun stopEnhancedGate() {
        enhancedCoordinator?.let { coordinator ->
            coordinator.stop()
            coordinator.close()
        }
        enhancedCoordinator = null
    }

    private fun prerequisiteFailure(settings: HotspotSettings): String? {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return "Allow precise location permission before starting a local hotspot or Wi-Fi Direct group."
        }
        if (!checkNotNull(getSystemService(LocationManager::class.java)).isLocationEnabled) {
            return "Turn on Location in Android settings before starting a local hotspot or Wi-Fi Direct group."
        }
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)) {
            return "This device does not report Wi-Fi hardware."
        }
        if (!checkNotNull(getSystemService(NotificationManager::class.java)).areNotificationsEnabled()) {
            return "Enable net2share notifications so the hotspot can be stopped from its notification."
        }
        if (settings.customCredentialsRequested && HotspotCustomizationAvailability.current().available &&
            checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED
        ) {
            return "Allow nearby-device access before applying a custom Wi-Fi name and password."
        }
        return null
    }

    private fun isPlainHttpForwardingEnabled(): Boolean = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getBoolean(KEY_PLAIN_HTTP_FORWARDING_ENABLED, PLAIN_HTTP_FORWARDING_DISABLED_BY_DEFAULT)

    private fun isSocks5ForwardingEnabled(): Boolean = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        .getBoolean(KEY_SOCKS5_FORWARDING_ENABLED, SOCKS5_FORWARDING_DISABLED_BY_DEFAULT)

    private fun onSnapshotChanged(snapshot: HotspotSnapshot) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onSnapshotChanged(snapshot) }
            return
        }
        val wasActive = publishedSnapshot is HotspotSnapshot.Active
        publishedSnapshot = snapshot
        if (wasActive && snapshot !is HotspotSnapshot.Active) scheduleHistoryFlush()
        UpdateOperationGate.publishSessionSnapshot(this, snapshot)
        observers.toList().forEach { it(snapshot) }
        if (snapshot is HotspotSnapshot.Active) {
            mainHandler.removeCallbacks(refreshTask)
            mainHandler.postDelayed(refreshTask, REFRESH_INTERVAL_MILLIS)
        } else {
            mainHandler.removeCallbacks(refreshTask)
        }
        if (snapshot == HotspotSnapshot.Idle || snapshot is HotspotSnapshot.Paused ||
            snapshot is HotspotSnapshot.Failed || snapshot is HotspotSnapshot.Finished
        ) {
            releaseWakeLease()
        }
        if (snapshot is HotspotSnapshot.Failed && !session.hasOwnedHotspotResources()) setUncleanExit(false)
        if (foreground) {
            checkNotNull(getSystemService(NotificationManager::class.java)).notify(NOTIFICATION_ID, buildNotification(snapshot))
        }
        finishStopRequestIfReady()
    }

    private fun finishStopRequestIfReady() {
        if (!stopRequested || (publishedSnapshot != HotspotSnapshot.Idle && publishedSnapshot !is HotspotSnapshot.Finished)) return
        stopRequested = false
        setUncleanExit(false)
        foreground = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun refreshSession() {
        if (publishedSnapshot is HotspotSnapshot.Active) {
            session.refresh(sampleBandwidth = true)
            val now = SystemClock.elapsedRealtime()
            if (now - lastHistoryFlush >= 5_000L) {
                lastHistoryFlush = now
                scheduleHistoryFlush()
            }
        }
    }

    private fun scheduleHistoryFlush() {
        if (!historyExecutor.isShutdown) {
            runCatching { historyExecutor.execute(::flushTrafficHistory) }
        }
    }

    private fun flushTrafficHistory() {
        runCatching { trafficHistory.flush() }
            .onFailure { Log.w("net2share", "Could not save traffic history", it) }
    }

    private fun buildNotification(snapshot: HotspotSnapshot): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            Intent(this, LocalOnlyHotspotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            OPEN_REQUEST_CODE,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = when (snapshot) {
            HotspotSnapshot.Idle -> "Sharing is off"
            HotspotSnapshot.Starting -> "Starting local Wi-Fi and proxy"
            is HotspotSnapshot.Active -> {
                val total = snapshot.bytesToInternet + snapshot.bytesFromInternet
                if (snapshot.byteLimit != null && total.toDouble() >= snapshot.byteLimit.toDouble() * 0.8) {
                    "Near session data limit"
                } else if (snapshot.hasExchangedBytes) {
                    if (snapshot.setup.requireGuestApproval) "Sharing with approved guest address" else "Sharing with guest devices"
                } else if (snapshot.peerApproved && snapshot.activeStreams > 0) {
                    "Proxy tunnel open; waiting for data"
                } else if (snapshot.peerApproved) {
                    "Guest address approved; waiting for proxy traffic"
                } else if (!snapshot.setup.requireGuestApproval) {
                    "Ready for guest proxy traffic"
                } else {
                    "Waiting for guest approval"
                }
            }
            is HotspotSnapshot.Paused -> "Sharing paused. ${snapshot.reason}"
            is HotspotSnapshot.Failed -> snapshot.message
            is HotspotSnapshot.Finished -> "Sharing is off"
        }
        val traffic = (snapshot as? HotspotSnapshot.Active)?.let(::notificationTraffic)
        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(traffic ?: text.take(150))
            .setOnlyAlertOnce(true)
            .apply {
                if (traffic != null) {
                    setStyle(Notification.BigTextStyle().bigText("$traffic\n$text"))
                }
            }
            .setContentIntent(openIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(snapshot != HotspotSnapshot.Idle && snapshot !is HotspotSnapshot.Finished)
            .addAction(0, getString(R.string.notification_stop), stopIntent)
            .build()
    }

    private fun notificationTraffic(snapshot: HotspotSnapshot.Active): String {
        val uploaded = snapshot.bytesToInternet.coerceAtLeast(0L)
        val downloaded = snapshot.bytesFromInternet.coerceAtLeast(0L)
        val total = uploaded + downloaded.coerceAtMost(Long.MAX_VALUE - uploaded)
        val moved = Formatter.formatShortFileSize(this, total)
        val down = Formatter.formatShortFileSize(this, snapshot.downloadBytesPerSecond.toLong().coerceAtLeast(0L))
        val up = Formatter.formatShortFileSize(this, snapshot.uploadBytesPerSecond.toLong().coerceAtLeast(0L))
        val limitWarning = if (snapshot.byteLimit != null && total.toDouble() >= snapshot.byteLimit.toDouble() * 0.8) " · Near limit" else ""
        return "$moved total · ↓ $down/s · ↑ $up/s$limitWarning"
    }

    private fun ensureWakeLease(): Boolean {
        return try {
            val existing = wakeLock
            if (existing == null) {
                wakeLock = checkNotNull(getSystemService(PowerManager::class.java))
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    .apply { setReferenceCounted(false) }
            }
            val lock = checkNotNull(wakeLock)
            if (!lock.isHeld) {
                lock.acquire(WAKE_LOCK_LEASE_MILLIS)
                wakeLockStartedAtElapsed = android.os.SystemClock.elapsedRealtime()
            } else {
                lock.acquire(WAKE_LOCK_LEASE_MILLIS)
            }
            mainHandler.removeCallbacks(wakeLeaseRenewal)
            mainHandler.postDelayed(wakeLeaseRenewal, WAKE_LOCK_RENEW_MILLIS)
            true
        } catch (failure: RuntimeException) {
            releaseWakeLease()
            false
        }
    }

    private fun renewWakeLease() {
        if (publishedSnapshot == HotspotSnapshot.Starting || publishedSnapshot is HotspotSnapshot.Active) {
            try {
                val lock = checkNotNull(wakeLock)
                lock.acquire(WAKE_LOCK_LEASE_MILLIS)
                mainHandler.postDelayed(wakeLeaseRenewal, WAKE_LOCK_RENEW_MILLIS)
            } catch (failure: RuntimeException) {
                stopHotspotSession()
            }
        }
    }

    private fun releaseWakeLease() {
        mainHandler.removeCallbacks(wakeLeaseRenewal)
        val lock = wakeLock ?: return
        if (!lock.isHeld) {
            wakeLockStartedAtElapsed = 0L
            return
        }
        val elapsedMillis = (android.os.SystemClock.elapsedRealtime() - wakeLockStartedAtElapsed).coerceAtLeast(0L)
        runCatching { lock.release() }.onSuccess {
            Log.i(WAKE_LOCK_TAG, "released elapsed_ms=$elapsedMillis")
            wakeLockStartedAtElapsed = 0L
        }
    }

    private fun setUncleanExit(value: Boolean) {
        getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY_UNCLEAN_EXIT, value).commit()
    }

    companion object {
        private const val ACTION_START = "com.github.darel919.net2share.action.START_HOTSPOT"
        private const val ACTION_STOP = "com.github.darel919.net2share.action.STOP_HOTSPOT"
        private const val EXTRA_ALLOW_METERED = "com.github.darel919.net2share.extra.ALLOW_METERED"
        private const val EXTRA_BYTE_LIMIT = "com.github.darel919.net2share.extra.BYTE_LIMIT"
        private const val EXTRA_VERIFICATION_ENDPOINT = "com.github.darel919.net2share.extra.VERIFICATION_ENDPOINT"
        private const val EXTRA_REQUIRE_GUEST_APPROVAL = "com.github.darel919.net2share.extra.REQUIRE_GUEST_APPROVAL"
        private const val EXTRA_SSID = "com.github.darel919.net2share.extra.HOTSPOT_SSID"
        private const val EXTRA_PASSPHRASE = "com.github.darel919.net2share.extra.HOTSPOT_PASSPHRASE"
        private const val EXTRA_SHARING_MODE = "com.github.darel919.net2share.extra.SHARING_MODE"
        private const val EXTRA_UPSTREAM_POLICY = "com.github.darel919.net2share.extra.UPSTREAM_POLICY"
        private const val NOTIFICATION_CHANNEL_ID = "sharing_session"
        private const val NOTIFICATION_ID = 1
        private const val STOP_REQUEST_CODE = 1
        private const val OPEN_REQUEST_CODE = 2
        private const val PREFERENCES = "session_recovery"
        private const val KEY_UNCLEAN_EXIT = "unclean_exit"
        private const val KEY_PAC_ENABLED = "pac_enabled"
        private const val KEY_PLAIN_HTTP_FORWARDING_ENABLED = "plain_http_forwarding_enabled"
        private const val KEY_SOCKS5_FORWARDING_ENABLED = "socks5_forwarding_enabled"
        private const val KEY_REQUIRE_GUEST_APPROVAL = "require_guest_approval"
        private const val PAC_ENABLED_BY_DEFAULT = true
        private const val PLAIN_HTTP_FORWARDING_DISABLED_BY_DEFAULT = false
        private const val SOCKS5_FORWARDING_DISABLED_BY_DEFAULT = false
        private const val REQUIRE_GUEST_APPROVAL_BY_DEFAULT = false
        private const val WAKE_LOCK_TAG = "net2share:sharing-session"
        private const val WAKE_LOCK_LEASE_MILLIS = 10 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_MILLIS = 8 * 60 * 1000L
        private const val REFRESH_INTERVAL_MILLIS = 1_000L

        fun prepareNotifications(context: Context) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                context.getString(R.string.hotspot_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = context.getString(R.string.hotspot_channel_description) }
            checkNotNull(context.getSystemService(NotificationManager::class.java)).createNotificationChannel(channel)
        }

        internal fun start(
            context: Context,
            settings: HotspotSettings = HotspotSettings(),
            allowMetered: Boolean,
            byteLimit: Long?,
            verificationEndpoint: String?,
            requireGuestApproval: Boolean,
        ) {
            val intent = Intent(context, LocalOnlyHotspotService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_ALLOW_METERED, allowMetered)
                    .putExtra(EXTRA_BYTE_LIMIT, byteLimit ?: 0L)
                    .putExtra(EXTRA_REQUIRE_GUEST_APPROVAL, requireGuestApproval)
            if (verificationEndpoint != null) intent.putExtra(EXTRA_VERIFICATION_ENDPOINT, verificationEndpoint)
            if (settings.ssid.isNotEmpty()) intent.putExtra(EXTRA_SSID, settings.ssid)
            if (settings.passphrase.isNotEmpty()) intent.putExtra(EXTRA_PASSPHRASE, settings.passphrase)
            intent.putExtra(EXTRA_SHARING_MODE, settings.sharingMode.name)
            intent.putExtra(EXTRA_UPSTREAM_POLICY, settings.upstreamPolicy.name)
            context.startForegroundService(intent)
        }

        fun readRequireGuestApproval(context: Context): Boolean = context
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(KEY_REQUIRE_GUEST_APPROVAL, REQUIRE_GUEST_APPROVAL_BY_DEFAULT)

        fun saveRequireGuestApproval(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_REQUIRE_GUEST_APPROVAL, enabled)
                .apply()
        }

        fun stop(context: Context) {
            context.startService(Intent(context, LocalOnlyHotspotService::class.java).setAction(ACTION_STOP))
        }
    }
}
