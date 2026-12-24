package com.example.routing

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import com.example.data.PrivilegeBackend
import com.example.data.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Manages the Shizuku binder connection, permission requests, and optional Root (su) fallback.
 *
 * Shizuku lets Separate Sound obtain a shell-privileged IBinder wrapper for Android system
 * services (such as the `audio` service) on Android 12+ devices without full root access.
 */
class ShizukuBridge(private val context: Context) {

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val REQUEST_CODE_SHIZUKU = 4109
    }

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val _rootAvailable = MutableStateFlow(false)
    val rootAvailable: StateFlow<Boolean> = _rootAvailable.asStateFlow()

    private var listenersRegistered = false
    private var onStatusChangedCallback: ((ShizukuStatus) -> Unit)? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        refreshStatus()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == REQUEST_CODE_SHIZUKU) {
                refreshStatus()
            }
        }

    fun startObserving(onStatusChanged: ((ShizukuStatus) -> Unit)? = null) {
        onStatusChangedCallback = onStatusChanged
        if (!listenersRegistered) {
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
                listenersRegistered = true
            } catch (_: Throwable) {
                // Guard against environments where Shizuku native/provider init is unavailable
            }
        }
        refreshStatus()
    }

    fun stopObserving() {
        if (listenersRegistered) {
            try {
                Shizuku.removeBinderReceivedListener(binderReceivedListener)
                Shizuku.removeBinderDeadListener(binderDeadListener)
                Shizuku.removeRequestPermissionResultListener(permissionResultListener)
            } catch (_: Throwable) {
            }
            listenersRegistered = false
        }
        onStatusChangedCallback = null
    }

    fun isShizukuInstalled(): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun refreshStatus(preferRootFallback: Boolean = false): ShizukuStatus {
        val next = try {
            when {
                Shizuku.pingBinder() -> {
                    val granted = !Shizuku.isPreV11() &&
                        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                    if (granted) {
                        ShizukuStatus.READY
                    } else {
                        ShizukuStatus.PERMISSION_REQUIRED
                    }
                }
                preferRootFallback && _rootAvailable.value -> ShizukuStatus.ROOT_FALLBACK
                isShizukuInstalled() -> ShizukuStatus.NOT_RUNNING
                else -> ShizukuStatus.NOT_INSTALLED
            }
        } catch (_: Throwable) {
            when {
                preferRootFallback && _rootAvailable.value -> ShizukuStatus.ROOT_FALLBACK
                isShizukuInstalled() -> ShizukuStatus.NOT_RUNNING
                else -> ShizukuStatus.NOT_INSTALLED
            }
        }
        _status.value = next
        onStatusChangedCallback?.invoke(next)
        return next
    }

    fun resolveBackend(preferRootFallback: Boolean): PrivilegeBackend {
        val current = refreshStatus(preferRootFallback)
        return when {
            current == ShizukuStatus.READY -> PrivilegeBackend.SHIZUKU
            preferRootFallback && _rootAvailable.value -> PrivilegeBackend.ROOT
            current == ShizukuStatus.ROOT_FALLBACK -> PrivilegeBackend.ROOT
            else -> PrivilegeBackend.UNAVAILABLE
        }
    }

    fun requestPermission(): Boolean {
        return try {
            if (!Shizuku.pingBinder()) {
                refreshStatus()
                return false
            }
            if (Shizuku.isPreV11()) {
                return false
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                refreshStatus()
                return true
            }
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Wraps a named Android system service IBinder with [ShizukuBinderWrapper] so privileged
     * IPC calls carry Shizuku's UID (shell/2000 or root/0) rather than the app's unprivileged UID.
     */
    fun getPrivilegedSystemServiceBinder(serviceName: String): IBinder? {
        return try {
            if (!Shizuku.pingBinder() ||
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
            ) {
                return null
            }
            val rawBinder = SystemServiceHelper.getSystemService(serviceName) ?: return null
            ShizukuBinderWrapper(rawBinder)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Creates an Intent to launch the Shizuku manager app if installed, or opens its Play/GitHub page.
     */
    fun createShizukuLaunchIntent(): Intent {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        return if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(
                Intent.ACTION_VIEW,
                android.net.Uri.parse("https://github.com/RikkaApps/Shizuku/releases"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Checks whether a working `su` binary is available for optional root fallback.
     * Executed safely off the main thread with a strict timeout.
     */
    suspend fun checkRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        val ok = try {
            val process = ProcessBuilder("su", "-c", "id")
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(2, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                false
            } else {
                val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }
                process.exitValue() == 0 && output.contains("uid=0")
            }
        } catch (_: Throwable) {
            false
        }
        _rootAvailable.value = ok
        ok
    }

    /**
     * Executes a shell command via `su -c` when the user opts into root fallback.
     */
    suspend fun runRootCommand(command: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@withContext -1 to "Root command timed out"
            }
            val output = BufferedReader(InputStreamReader(process.inputStream)).use { it.readText() }.trim()
            process.exitValue() to output
        } catch (t: Throwable) {
            -1 to (t.message ?: "Root command failed")
        }
    }
}
