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
 * Wraps all Shizuku plumbing: detecting the service, requesting the permission,
 * binding our [UserService], and exposing a single suspend [exec] the rest of
 * the app uses. Every command run through here is pushed into [OperationLog].
 */
object ShizukuManager {

    private const val PERMISSION_REQUEST_CODE = 4210

    private val _state = MutableStateFlow(ShizukuState())
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    @Volatile private var userService: IUserService? = null
    @Volatile private var binding = false
    private var bindAttempts = 0
    private const val MAX_BIND_ATTEMPTS = 3
    private var watchdog: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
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
            binding = false
            watchdog?.cancel()
            if (binder != null && binder.pingBinder()) {
                val svc = IUserService.Stub.asInterface(binder)
                userService = svc
                bindAttempts = 0
                val who = runCatching { svc.whoami() }.getOrDefault("unknown")
                _state.value = _state.value.copy(
                    serviceBound = true,
                    privilege = who,
                    message = "Service bound as $who"
                )
                OperationLog.add(LogLevel.INFO, "user service connected", "running as $who")
            } else {
                _state.value = _state.value.copy(
                    serviceBound = false,
                    message = "Service binder invalid"
                )
                OperationLog.add(LogLevel.ERROR, "user service binder invalid",
                    "binder came back dead; the service process likely crashed on start")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            userService = null
            binding = false
            _state.value = _state.value.copy(serviceBound = false, message = "Service disconnected")
            OperationLog.add(LogLevel.WARN, "user service disconnected", "")
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        OperationLog.add(LogLevel.INFO, "Shizuku binder received", "")
        refresh()
    }
    private val binderDead = Shizuku.OnBinderDeadListener {
        userService = null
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
                    "permission result",
                    if (granted) "granted" else "denied by user"
                )
                if (granted) bindService()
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

    fun refresh() {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = running && !Shizuku.isPreV11() &&
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
                .getOrDefault(false)
        _state.value = _state.value.copy(
            running = running,
            permissionGranted = granted,
            message = when {
                !running -> "Shizuku service is not running. Start it (ADB / wireless debugging / root), then press Refresh."
                !granted -> "Shizuku running. Grant the permission to continue."
                else -> _state.value.message
            }
        )
        if (running && granted && userService == null) bindService()
    }

    fun requestPermission() {
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            OperationLog.add(LogLevel.ERROR, "cannot request permission", "Shizuku not running")
            return
        }
        if (Shizuku.isPreV11()) {
            OperationLog.add(LogLevel.ERROR, "unsupported Shizuku", "pre-v11 Shizuku is not supported")
            return
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(permissionGranted = true)
            bindService()
            return
        }
        if (Shizuku.shouldShowRequestPermissionRationale()) {
            OperationLog.add(LogLevel.WARN, "permission rationale", "user previously denied; asking again")
        }
        OperationLog.add(LogLevel.INFO, "requesting Shizuku permission", "")
        Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
    }

    /** Single-flight bind. Only one attempt is ever in flight, with a watchdog that
     *  retries a bounded number of times instead of hammering bindUserService. */
    private fun bindService() {
        if (appContext == null) return
        if (userService != null) return
        if (binding) return               // one attempt in flight — don't pile up
        if (bindAttempts >= MAX_BIND_ATTEMPTS) return

        binding = true
        bindAttempts++
        runCatching {
            OperationLog.add(LogLevel.INFO, "binding user service",
                "attempt $bindAttempts/$MAX_BIND_ATTEMPTS")
            Shizuku.bindUserService(userServiceArgs, connection)
        }.onFailure {
            binding = false
            OperationLog.add(LogLevel.ERROR, "bindUserService threw", it.message ?: it.toString())
        }

        // Watchdog: if no connection within 10s, drop the stuck attempt and retry once.
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(10_000)
            if (userService == null) {
                binding = false
                if (bindAttempts < MAX_BIND_ATTEMPTS) {
                    OperationLog.add(LogLevel.WARN, "bind timed out",
                        "no connection after 10s; retrying")
                    runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
                    bindService()
                } else {
                    OperationLog.add(LogLevel.ERROR, "user service failed to start",
                        "Tried $MAX_BIND_ATTEMPTS times with no connection. The privileged " +
                        "service process is not coming up. If Shizuku is running as shell, press " +
                        "'Reset' and try again; some HiOS builds kill it. Capture 'logcat | grep -i " +
                        "shizuku' right after pressing Connect and send it so we can see the crash.")
                }
            }
        }
    }

    /** User-triggered connect: resets the attempt counter and starts fresh. */
    fun connect() {
        bindAttempts = 0
        binding = false
        requestPermission()
    }

    /** Force a clean rebind (for a Reset button). */
    fun reset() {
        watchdog?.cancel()
        runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
        userService = null
        binding = false
        bindAttempts = 0
        OperationLog.add(LogLevel.INFO, "reset", "cleared bind state")
        refresh()
    }

    fun isReady(): Boolean = userService != null

    /** Run one shell command with elevated privileges and log it. */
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

    /** Push a local file into a privileged-readable path via fd (no size limit). */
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
