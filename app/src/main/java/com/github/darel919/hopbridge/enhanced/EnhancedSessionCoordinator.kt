package com.github.darel919.hopbridge.enhanced

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.github.darel919.hopbridge.hotspot.UpstreamPolicy
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import rikka.shizuku.Shizuku

internal enum class EnhancedSessionState {
    IDLE,
    CHECKING,
    NEEDS_PERMISSION,
    PREPARING,
    VERIFYING,
    ACTIVE,
    PAUSED,
    RECOVERING,
    STOPPING,
    ERROR,
    CLEANUP_REQUIRED,
}

internal class EnhancedSessionCoordinator(
    private val context: Context? = null,
    private val probeAccessState: () -> ShizukuAccess.State = { ShizukuAccess.currentState() },
    private val requestPermission: () -> Boolean = { ShizukuAccess.requestPermission() },
    private val bindAndProbe: ((Int?) -> Unit) -> Unit = { callback -> bindAndProbePrivileged(context, callback) },
    private val actor: Executor = newActorExecutor(),
    private val scheduleDelayed: (Long, () -> Unit) -> Unit = { delayMillis, task ->
        (actor as? ScheduledExecutorService)?.schedule(task, delayMillis, TimeUnit.MILLISECONDS) ?: task()
    },
) {
    private val epoch = AtomicLong(0L)

    @Volatile
    var currentState: EnhancedSessionState = EnhancedSessionState.IDLE
        private set

    @Volatile
    private var listener: ((EnhancedSessionState, String?) -> Unit)? = null

    @Volatile
    private var upstreamPolicy: UpstreamPolicy = UpstreamPolicy.VPN_REQUIRED

    private val permissionListener: (ShizukuAccess.State) -> Unit = { accessState ->
        if (accessState == ShizukuAccess.State.READY) {
            actor.execute {
                if (currentState == EnhancedSessionState.NEEDS_PERMISSION) {
                    transition(EnhancedSessionState.CHECKING, null)
                    probePrivileged(epoch.get())
                }
            }
        }
    }

    private val permissionListenerRegistered = AtomicBoolean(false)

    fun setListener(listener: ((EnhancedSessionState, String?) -> Unit)?) {
        this.listener = listener
    }

    fun start(upstreamPolicy: UpstreamPolicy) {
        actor.execute {
            when (currentState) {
                EnhancedSessionState.CHECKING,
                EnhancedSessionState.PREPARING,
                EnhancedSessionState.VERIFYING,
                EnhancedSessionState.ACTIVE -> return@execute
                else -> Unit
            }
            this.upstreamPolicy = upstreamPolicy
            val currentEpoch = epoch.incrementAndGet()
            transition(EnhancedSessionState.CHECKING, null)
            when (probeAccessState()) {
                ShizukuAccess.State.NOT_INSTALLED -> fail(
                    currentEpoch,
                    "Shizuku is not installed. Install Shizuku and start it, then try enhanced mode again.",
                )
                ShizukuAccess.State.NOT_RUNNING -> fail(
                    currentEpoch,
                    "Shizuku is not running. Start Shizuku, then try enhanced mode again.",
                )
                ShizukuAccess.State.PERMISSION_REQUIRED -> {
                    transition(EnhancedSessionState.NEEDS_PERMISSION, null)
                    registerPermissionListener()
                    scheduleTimeout(currentEpoch, PERMISSION_TIMEOUT_MILLIS) {
                        if (currentState == EnhancedSessionState.NEEDS_PERMISSION) {
                            fail(
                                currentEpoch,
                                "Shizuku permission was not granted. Grant permission to HopBridge in Shizuku, then try again.",
                            )
                        }
                    }
                    if (!requestPermission()) {
                        fail(
                            currentEpoch,
                            "Shizuku permission could not be requested because the Shizuku service is unavailable.",
                        )
                    }
                }
                ShizukuAccess.State.READY -> probePrivileged(currentEpoch)
            }
        }
    }

    fun stop() {
        actor.execute {
            if (currentState == EnhancedSessionState.IDLE) return@execute
            epoch.incrementAndGet()
            transition(EnhancedSessionState.STOPPING, null)
            transition(EnhancedSessionState.IDLE, null)
        }
    }

    fun close() {
        runCatching { ShizukuAccess.removeListener(permissionListener) }
        permissionListenerRegistered.set(false)
        (actor as? ScheduledExecutorService)?.shutdown()
    }

    private fun probePrivileged(forEpoch: Long) {
        scheduleTimeout(forEpoch, BIND_TIMEOUT_MILLIS) {
            if (currentState == EnhancedSessionState.CHECKING) {
                fail(forEpoch, "Timed out contacting the Shizuku privileged service.")
            }
        }
        bindAndProbe { mask ->
            actor.execute {
                if (epoch.get() != forEpoch) return@execute
                if (currentState != EnhancedSessionState.CHECKING) return@execute
                if (mask == null) {
                    fail(forEpoch, "The Shizuku privileged service is unavailable.")
                    return@execute
                }
                when (CapabilityProbe.verdictFor(mask)) {
                    CapabilityProbe.Verdict.READY -> {
                        transition(EnhancedSessionState.PREPARING, null)
                        fail(
                            forEpoch,
                            "This device passes the Shizuku capability probe, but transparent tethering is not enabled in this build yet. No hotspot was started.",
                        )
                    }
                    else -> fail(
                        forEpoch,
                        "This device does not support the Shizuku test-network capabilities enhanced mode requires: " +
                            CapabilityProbe.describe(CapabilityProbe.missingRequired(mask)),
                    )
                }
            }
        }
    }

    private fun scheduleTimeout(forEpoch: Long, delayMillis: Long, action: () -> Unit) {
        runCatching {
            scheduleDelayed(delayMillis) {
                actor.execute {
                    if (epoch.get() == forEpoch) action()
                }
            }
        }
    }

    private fun registerPermissionListener() {
        if (permissionListenerRegistered.compareAndSet(false, true)) {
            runCatching { ShizukuAccess.addListener(permissionListener) }
        }
    }

    private fun transition(newState: EnhancedSessionState, reason: String?) {
        currentState = newState
        runCatching { listener?.invoke(newState, reason) }
    }

    private fun fail(forEpoch: Long, reason: String) {
        if (epoch.get() != forEpoch) return
        transition(EnhancedSessionState.ERROR, reason)
    }

    private companion object {
        const val PERMISSION_TIMEOUT_MILLIS = 120_000L
        const val BIND_TIMEOUT_MILLIS = 15_000L

        fun newActorExecutor(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "hopbridge-enhanced-session").apply { isDaemon = true }
            }

        fun bindAndProbePrivileged(context: Context?, callback: (Int?) -> Unit) {
            val appContext = context
            if (appContext == null) {
                callback(null)
                return
            }
            val completed = AtomicBoolean(false)
            fun complete(mask: Int?) {
                if (completed.compareAndSet(false, true)) callback(mask)
            }
            val args = Shizuku.UserServiceArgs(
                ComponentName(appContext.packageName, PrivilegedTetherService::class.java.name),
            )
                .tag(PrivilegedTetherService.SERVICE_TAG)
                .processNameSuffix(PrivilegedTetherService.PROCESS_NAME_SUFFIX)
                .version(PrivilegedTetherService.SERVICE_VERSION)
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    val service = binder?.let { IShizukuTetherService.Stub.asInterface(it) }
                    val mask = service?.let { candidate ->
                        runCatching {
                            check(CapabilityProbe.isCompatibleContract(candidate.contractVersion()))
                            candidate.probe()
                        }.getOrNull()
                    }
                    runCatching { service?.destroy() }
                    runCatching { Shizuku.unbindUserService(args, this, true) }
                    complete(mask)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    complete(null)
                }
            }
            Handler(Looper.getMainLooper()).post {
                val bound = runCatching { Shizuku.bindUserService(args, connection) }.isSuccess
                if (!bound) complete(null)
            }
        }
    }
}
