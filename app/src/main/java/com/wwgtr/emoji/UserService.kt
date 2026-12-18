package com.wwgtr.emoji

import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.BufferedReader
import java.io.FileOutputStream
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Runs inside a separate process spawned by Shizuku. It inherits Shizuku's
 * privilege level: uid 2000 (adb/shell) when Shizuku was started via ADB/wireless
 * debugging, or uid 0 (root) when Shizuku was started as root.
 *
 * Everything the app does to the font system goes through [exec] here, so the
 * operation log on the app side is a faithful record of what actually ran with
 * elevated privileges.
 */
class UserService : IUserService.Stub {

    @Suppress("unused")
    constructor()

    @Suppress("unused", "UNUSED_PARAMETER")
    constructor(context: android.content.Context)

    override fun destroy() {
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun whoami(): String {
        val uid = Process.myUid()
        val label = when (uid) {
            0 -> "root (uid 0)"
            2000 -> "shell (uid 2000)"
            else -> "uid $uid"
        }
        return label
    }

    override fun writeFromFd(src: ParcelFileDescriptor, dstPath: String, chmodMode: Int): Long {
        return try {
            var total = 0L
            ParcelFileDescriptor.AutoCloseInputStream(src).use { input ->
                FileOutputStream(dstPath).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        output.write(buf, 0, n)
                        total += n
                    }
                    output.flush()
                }
            }
            if (chmodMode > 0) {
                runCatching {
                    Runtime.getRuntime()
                        .exec(arrayOf("chmod", chmodMode.toString(), dstPath))
                        .waitFor()
                }
            }
            total
        } catch (t: Throwable) {
            -1L
        }
    }

    override fun exec(command: String, timeoutMs: Int): CommandResult {
        val start = System.currentTimeMillis()
        var truncated = false
        val cap = 256 * 1024 // 256KB per stream, keeps us under the Binder limit

        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(false)
                .start()

            val outSb = StringBuilder()
            val errSb = StringBuilder()

            val outThread = Thread {
                BufferedReader(InputStreamReader(process.inputStream)).use { r ->
                    val buf = CharArray(8192)
                    var n: Int
                    while (r.read(buf).also { n = it } != -1) {
                        if (outSb.length < cap) outSb.append(buf, 0, n) else truncated = true
                    }
                }
            }
            val errThread = Thread {
                BufferedReader(InputStreamReader(process.errorStream)).use { r ->
                    val buf = CharArray(8192)
                    var n: Int
                    while (r.read(buf).also { n = it } != -1) {
                        if (errSb.length < cap) errSb.append(buf, 0, n) else truncated = true
                    }
                }
            }
            outThread.start(); errThread.start()

            val finished = if (timeoutMs > 0) {
                waitFor(process, timeoutMs.toLong())
            } else {
                process.waitFor(); true
            }

            if (!finished) {
                process.destroyForcibly()
                outThread.join(500); errThread.join(500)
                return CommandResult(
                    command = command,
                    exitCode = -1,
                    stdout = outSb.toString(),
                    stderr = (errSb.toString() + "\n[timed out after ${timeoutMs}ms]").trim(),
                    durationMs = System.currentTimeMillis() - start,
                    truncated = truncated
                )
            }

            outThread.join(); errThread.join()
            CommandResult(
                command = command,
                exitCode = process.exitValue(),
                stdout = outSb.toString(),
                stderr = errSb.toString(),
                durationMs = System.currentTimeMillis() - start,
                truncated = truncated
            )
        } catch (t: Throwable) {
            CommandResult(
                command = command,
                exitCode = -2,
                stdout = "",
                stderr = "exec failed: ${t.javaClass.simpleName}: ${t.message}",
                durationMs = System.currentTimeMillis() - start,
                truncated = false
            )
        }
    }

    private fun waitFor(process: java.lang.Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                process.exitValue()
                return true
            } catch (e: IllegalThreadStateException) {
                Thread.sleep(50)
            }
        }
        return try { process.exitValue(); true } catch (e: IllegalThreadStateException) { false }
    }
}
