package com.wwgtr.emoji

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LogLevel { INFO, CMD, RESULT, WARN, ERROR }

data class LogEntry(
    val time: Long,
    val level: LogLevel,
    val title: String,
    val detail: String
) {
    fun timeString(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(time))
}

/**
 * Append-only operation log. This is the heart of the app: every elevated action
 * and its full output is recorded here so we can see exactly how the emoji/font
 * system reacts to each step. Kept in memory (for the UI) and mirrored to a file
 * (so it survives restarts and can be exported).
 */
object OperationLog {

    private const val FILE_NAME = "operation_log.txt"
    private const val MAX_ENTRIES = 5000

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    private lateinit var file: File
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        file = File(context.filesDir, FILE_NAME)
        initialized = true
        add(LogLevel.INFO, "=== session started ===",
            "app v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
    }

    @Synchronized
    fun add(level: LogLevel, title: String, detail: String = "") {
        val entry = LogEntry(System.currentTimeMillis(), level, title, detail)
        val list = ArrayList(_entries.value)
        list.add(entry)
        while (list.size > MAX_ENTRIES) list.removeAt(0)
        _entries.value = list
        appendToFile(entry)
    }

    /** Record a command and its full result as two linked entries. */
    @Synchronized
    fun record(result: CommandResult, note: String = "") {
        add(LogLevel.CMD, "\$ ${result.command}", note)
        val head = "exit=${result.exitCode}  time=${result.durationMs}ms" +
            if (result.truncated) "  [output truncated]" else ""
        val body = buildString {
            append(head)
            if (result.stdout.isNotBlank()) {
                append("\n--- stdout ---\n")
                append(result.stdout.trimEnd())
            }
            if (result.stderr.isNotBlank()) {
                append("\n--- stderr ---\n")
                append(result.stderr.trimEnd())
            }
        }
        add(if (result.ok) LogLevel.RESULT else LogLevel.WARN, head, body)
    }

    @Synchronized
    fun clear() {
        _entries.value = emptyList()
        if (initialized) runCatching { file.writeText("") }
        add(LogLevel.INFO, "=== log cleared ===", "")
    }

    fun fullText(): String = _entries.value.joinToString("\n\n") {
        "[${it.timeString()}] ${it.level} ${it.title}\n${it.detail}".trimEnd()
    }

    /** Writes the whole log to a shareable file in cache and returns it. */
    fun exportFile(context: Context): File {
        val out = File(context.cacheDir, "wwgtr-emoji-log-${System.currentTimeMillis()}.txt")
        out.writeText(fullText())
        return out
    }

    private fun appendToFile(entry: LogEntry) {
        if (!initialized) return
        runCatching {
            file.appendText("[${entry.timeString()}] ${entry.level} ${entry.title}\n${entry.detail}\n\n")
        }
    }
}
