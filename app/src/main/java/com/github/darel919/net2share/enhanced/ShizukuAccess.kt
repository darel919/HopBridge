package com.github.darel919.net2share.enhanced

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import rikka.shizuku.Shizuku

object ShizukuAccess {

    const val PERMISSION_REQUEST_CODE = 4001

    const val SHELL_UID = CapabilityProbe.SHELL_UID

    enum class State {
        NOT_INSTALLED,
        NOT_RUNNING,
        PERMISSION_REQUIRED,
        READY,
    }

    private val SHIZUKU_PACKAGES = listOf(
        "moe.shizuku.privileged.api",
        "moe.shizuku.redirect",
    )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var cachedState: State = State.NOT_INSTALLED

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        publishState(currentState())
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        publishState(currentState())
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        publishState(currentState())
    }

    fun init(context: Context) {
        synchronized(this) {
            if (initialized) return
            appContext = context.applicationContext
            initialized = true
        }
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.addRequestPermissionResultListener(permissionResultListener) }
        publishState(currentState())
    }

    fun currentState(): State {
        if (!isBinderLive()) {
            return if (isInstalled()) State.NOT_RUNNING else State.NOT_INSTALLED
        }
        if (isPreV11()) return State.NOT_RUNNING
        return if (hasPermission()) State.READY else State.PERMISSION_REQUIRED
    }

    fun isBinderLive(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean =
        isBinderLive() &&
            runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)

    fun requestPermission(requestCode: Int = PERMISSION_REQUEST_CODE): Boolean {
        if (!isBinderLive()) return false
        if (hasPermission()) {
            publishState(currentState())
            return true
        }
        return runCatching {
            Handler(Looper.getMainLooper()).post {
                runCatching { Shizuku.requestPermission(requestCode) }
            }
        }.isSuccess
    }

    fun shizukuUid(): Int =
        if (!isBinderLive()) -1 else runCatching { Shizuku.getUid() }.getOrDefault(-1)

    fun isShellUid(): Boolean = shizukuUid() == SHELL_UID

    fun serverVersion(): Int =
        if (!isBinderLive()) -1 else runCatching { Shizuku.getServerVersion() }.getOrDefault(-1)

    fun isPreV11(): Boolean =
        if (!isBinderLive()) true else runCatching { Shizuku.isPreV11() }.getOrDefault(true)

    fun isInstalled(): Boolean {
        val packageManager = appContext?.packageManager ?: return false
        return SHIZUKU_PACKAGES.any { candidate ->
            runCatching { packageManager.getPackageInfo(candidate, 0) }.isSuccess
        }
    }

    fun addListener(listener: (State) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }

    private fun publishState(newState: State) {
        if (cachedState == newState) return
        cachedState = newState
        listeners.forEach { listener -> runCatching { listener(newState) } }
    }
}
