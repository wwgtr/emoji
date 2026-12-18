package com.wwgtr.emoji

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import rikka.shizuku.Shizuku

data class ShizukuState(
    val installed: Boolean = false,
    val running: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val privilege: String = "unknown",
    val message: String = "Shizuku not detected yet"
)

/**
 * Wraps all Shizuku plumbing. Binding the privileged [UserService] is the fragile
 * part on OEM ROMs (Tecno/HiOS), so binding here is strictly single-flight:
 *  - every bind request is posted to ONE main-thread coroutine (no cross-thread race),
 *  - an AtomicBoolean guarantees only one attempt is ever in flight,
 *  - a watchdog retries a bounded number of times with spacing instead of hammering,
 *  - only [connect]/[reset] (user actions) reset the attempt counter.
 */
object ShizukuManager {

    private const val PERMISSION_REQUEST_CODE = 4210
    private const val MAX_BIND_ATTEMPTS = 3
    // First spawn of a Shizuku user service on a budget device can be slow (dex
    // verification/JIT), so give it a generous window before declaring failure.
    private const val BIND_TIMEOUT_MS = 20_000L

    private val _state = MutableStateFlow(ShizukuState())
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    @Volatile private var userService: IUserService? = null
    private val inFlight = AtomicBoolean(false)
    @Volatile private var bindAttempts = 0
    private var watchdog: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var appContext: Context? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(appContext!!.packageName, UserService::class.java.name)
        )
            .daemon(true)
            .processNameSuffix("emoji")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            watchdog?.cancel()
            inFlight.set(false)
            if (binder != null && binder.pingBinder()) {
                val svc = IUserService.Stub.asInterface(binder)
                userService = svc
                bindAttempts = 0
                val who = runCatching { svc.whoami() }.getOrDefault("unknown")
                _state.value = _state.value.copy(
                    serviceBound = true, privilege = who, message = "Service bound as $who"
                )
                OperationLog.add(LogLevel.INFO, "user service connected", "running as $who")
            } else {
                _state.value = _state.value.copy(serviceBound = false, message = "Service binder dead")
                OperationLog.add(LogLevel.ERROR, "user service binder dead",
                    "service process came up then died immediately (OEM process killer?)")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            userService = null
            inFlight.set(false)
            _state.value = _state.value.copy(serviceBound = false, message = "Service disconnected")
            OperationLog.add(LogLevel.WARN, "user service disconnected",
                "the privileged process was torn down")
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        OperationLog.add(LogLevel.INFO, "Shizuku binder received", "")
        refresh()
    }
    private val binderDead = Shizuku.OnBinderDeadListener {
        userService = null
        inFlight.set(false)
        _state.value = _state.value.copy(running = false, serviceBound = false, message = "Shizuku stopped")
        OperationLog.add(LogLevel.WARN, "Shizuku binder dead", "")
    }
    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PERMISSION_REQUEST_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                _state.value = _state.value.copy(permissionGranted = granted)
                OperationLog.add(
                    if (granted) LogLevel.INFO else LogLevel.WARN,
                    "permission result", if (granted) "granted" else "denied by user"
                )
                if (granted) startBind()
            }
        }

    fun attach(context: Context) {
        appContext = context.applicationContext
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionListener)
        refresh()
    }

    fun detach() {
        runCatching { Shizuku.removeBinderReceivedListener(binderReceived) }
        runCatching { Shizuku.removeBinderDeadListener(binderDead) }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
    }

    /** State-only refresh. Never binds — binding is triggered by [connect] / permission grant. */
    fun refresh() {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = running && !Shizuku.isPreV11() &&
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
                .getOrDefault(false)
        _state.value = _state.value.copy(
            running = running,
            permissionGranted = granted,
            message = when {
                !running -> "Shizuku is not running. Start it (ADB / wireless debugging / root), then Connect."
                !granted -> "Shizuku running. Press Connect and grant the permission."
                userService != null -> _state.value.message
                else -> "Permission granted. Press Connect to bind the worker."
            }
        )
    }

    /** The one user entry point. Resets counters and kicks off a clean bind. */
    fun connect() {
        bindAttempts = 0
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!running) {
            OperationLog.add(LogLevel.ERROR, "cannot connect", "Shizuku service is not running")
            refresh(); return
        }
        if (Shizuku.isPreV11()) {
            OperationLog.add(LogLevel.ERROR, "unsupported Shizuku", "pre-v11 is not supported")
            return
        }
        val v = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val mode = when (uid) { 0 -> "ROOT"; 2000 -> "ADB/shell"; else -> "uid $uid" }
        OperationLog.add(LogLevel.INFO, "Shizuku mode", "version=$v, serverUid=$uid ($mode)")
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(permissionGranted = true)
            startBind()
        } else {
            OperationLog.add(LogLevel.INFO, "requesting Shizuku permission", "")
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        }
    }

    /** Hard reset of bind state (Reset button). */
    fun reset() {
        scope.launch {
            watchdog?.cancel()
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            userService = null
            inFlight.set(false)
            bindAttempts = 0
            OperationLog.add(LogLevel.INFO, "reset", "cleared bind state; press Connect again")
            refresh()
        }
    }

    /** Post a single bind request onto the main thread; the guard makes it idempotent. */
    private fun startBind() {
        scope.launch { doBind() }
    }

    private suspend fun doBind() {
        if (userService != null) return
        if (appContext == null) return
        if (!inFlight.compareAndSet(false, true)) return   // another attempt already running
        if (bindAttempts >= MAX_BIND_ATTEMPTS) { inFlight.set(false); reportGaveUp(); return }

        bindAttempts++
        OperationLog.add(LogLevel.INFO, "binding user service", "attempt $bindAttempts/$MAX_BIND_ATTEMPTS")
        val launched = runCatching {
            Shizuku.bindUserService(userServiceArgs, connection); true
        }.getOrElse {
            OperationLog.add(LogLevel.ERROR, "bindUserService threw", it.message ?: it.toString())
            false
        }
        if (!launched) { inFlight.set(false); return }

        watchdog?.cancel()
        watchdog = scope.launch {
            delay(BIND_TIMEOUT_MS)
            if (userService == null) {
                inFlight.set(false)
                runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
                if (bindAttempts < MAX_BIND_ATTEMPTS) {
                    OperationLog.add(LogLevel.WARN, "bind timed out",
                        "no handshake in ${BIND_TIMEOUT_MS / 1000}s; retrying")
                    doBind()
                } else {
                    reportGaveUp()
                }
            }
        }
    }

    private fun reportGaveUp() {
        val v = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        OperationLog.add(LogLevel.ERROR, "user service failed to start",
            "Shizuku is alive (version=$v, serverUid=$uid) but the privileged worker process " +
            "never completed its handshake after $MAX_BIND_ATTEMPTS tries.\n" +
            "On Android 12+ (incl. HiOS/XOS) this is almost always the system 'phantom process " +
            "killer' killing the worker the instant it spawns.\n" +
            "One-time fix over ADB from a PC (survives until reboot):\n" +
            "  adb shell \"/system/bin/device_config put activity_manager " +
            "max_phantom_processes 2147483647\"\n" +
            "  adb shell settings put global settings_enable_monitor_phantom_procs false\n" +
            "If Shizuku runs as ROOT, these can also be run from a root shell. After that, press Reset " +
            "then Connect. If it still fails, send 'adb logcat | grep -iE \"shizuku|phantom|emoji\"' " +
            "captured right after Connect.")
        _state.value = _state.value.copy(
            serviceBound = false,
            message = "Worker won't start — likely the OEM phantom-process killer. See the Log tab."
        )
    }

    fun isReady(): Boolean = userService != null

    suspend fun exec(command: String, timeoutMs: Int = 20000, note: String = ""): CommandResult =
        withContext(Dispatchers.IO) {
            val svc = userService
            if (svc == null) {
                val r = CommandResult(command, -3, "", "user service not bound", 0, false)
                OperationLog.record(r, note)
                return@withContext r
            }
            val r = runCatching { svc.exec(command, timeoutMs) }.getOrElse {
                CommandResult(command, -4, "", "binder call failed: ${it.message}", 0, false)
            }
            OperationLog.record(r, note)
            r
        }

    suspend fun pushFile(localPath: String, dstPath: String, chmodMode: Int = 420): Long =
        withContext(Dispatchers.IO) {
            val svc = userService ?: run {
                OperationLog.add(LogLevel.ERROR, "pushFile failed", "user service not bound")
                return@withContext -3L
            }
            val file = java.io.File(localPath)
            if (!file.exists()) {
                OperationLog.add(LogLevel.ERROR, "pushFile failed", "source missing: $localPath")
                return@withContext -2L
            }
            val pfd = runCatching {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }.getOrElse {
                OperationLog.add(LogLevel.ERROR, "pushFile open failed", it.message ?: "")
                return@withContext -2L
            }
            val written = runCatching { svc.writeFromFd(pfd, dstPath, chmodMode) }.getOrElse {
                OperationLog.add(LogLevel.ERROR, "writeFromFd binder failed", it.message ?: "")
                -1L
            }
            runCatching { pfd.close() }
            OperationLog.add(
                if (written >= 0) LogLevel.INFO else LogLevel.ERROR,
                "pushFile -> $dstPath",
                "wrote $written bytes (chmod $chmodMode) from ${file.length()}-byte source"
            )
            written
        }
}
