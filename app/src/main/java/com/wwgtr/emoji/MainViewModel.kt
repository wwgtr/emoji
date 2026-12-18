package com.wwgtr.emoji

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

data class PickedFont(val name: String, val localPath: String, val size: Long)

data class UiState(
    val busy: Boolean = false,
    val busyLabel: String = "",
    val pickedFont: PickedFont? = null
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    val shizuku: StateFlow<ShizukuState> = ShizukuManager.state
    val log = OperationLog.entries

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    fun refreshShizuku() = ShizukuManager.refresh()
    fun connect() = ShizukuManager.connect()
    fun resetShizuku() = ShizukuManager.reset()

    /** Copy the user-picked .ttf into our private storage so we can stream it via fd. */
    fun onFontPicked(uri: Uri) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            busy("importing font") {
                val name = queryName(uri) ?: "emoji.ttf"
                val dest = File(ctx.filesDir, "picked_emoji.ttf")
                runCatching {
                    ctx.contentResolver.openInputStream(uri)!!.use { input ->
                        dest.outputStream().use { input.copyTo(it) }
                    }
                }.onFailure {
                    OperationLog.add(LogLevel.ERROR, "font import failed", it.message ?: "")
                    return@busy
                }
                _ui.value = _ui.value.copy(
                    pickedFont = PickedFont(name, dest.absolutePath, dest.length())
                )
                OperationLog.add(LogLevel.INFO, "font imported",
                    "$name -> ${dest.absolutePath} (${dest.length()} bytes)")
            }
        }
    }

    fun runDiagnostics() = launchJob("running diagnostics") { EmojiEngine.diagnose() }

    fun applyUpdatable() = withFont("applying (updatable font)") {
        EmojiEngine.applyUpdatableFont(it)
    }

    fun applySystemReplace() = withFont("applying (system replace)") {
        EmojiEngine.applySystemReplace(it)
    }

    fun restore() = launchJob("restoring backup") { EmojiEngine.restoreBackup() }

    fun reboot() = launchJob("rebooting") { EmojiEngine.reboot() }

    fun clearLog() = OperationLog.clear()

    /** Build a share intent for the exported log file. */
    fun exportLogIntent(): Intent {
        val ctx = getApplication<Application>()
        val file = OperationLog.exportFile(ctx)
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "WWGTR Emoji operation log")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun withFont(label: String, block: suspend (String) -> Unit) {
        val font = _ui.value.pickedFont
        if (font == null) {
            OperationLog.add(LogLevel.WARN, "no font selected", "pick a .ttf emoji file first")
            return
        }
        if (!ShizukuManager.isReady()) {
            OperationLog.add(LogLevel.WARN, "Shizuku not ready", "connect Shizuku and grant permission first")
            return
        }
        launchJob(label) { block(font.localPath) }
    }

    private fun launchJob(label: String, block: suspend () -> Unit) {
        viewModelScope.launch { busy(label) { block() } }
    }

    private suspend fun busy(label: String, block: suspend () -> Unit) {
        _ui.value = _ui.value.copy(busy = true, busyLabel = label)
        try { block() } finally {
            _ui.value = _ui.value.copy(busy = false, busyLabel = "")
        }
    }

    private fun queryName(uri: Uri): String? {
        val ctx = getApplication<Application>()
        return runCatching {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()
    }
}
