package com.wwgtr.emoji

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.core.view.WindowCompat

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        setContent {
            EmojiTheme { AppRoot() }
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuManager.refresh()
    }
}

@Composable
private fun EmojiTheme(content: @Composable () -> Unit) {
    val scheme = darkColorScheme(
        primary = Color(0xFF7BE0C0),
        secondary = Color(0xFF9AD0FF),
        background = Color(0xFF0E1412),
        surface = Color(0xFF151D1A),
        surfaceVariant = Color(0xFF1E2824)
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppRoot(vm: MainViewModel = viewModel()) {
    val shizuku by vm.shizuku.collectAsState()
    val ui by vm.ui.collectAsState()
    var tab by remember { mutableStateOf(0) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("WWGTR Emoji", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = { vm.refreshShizuku() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0, onClick = { tab = 0 },
                    icon = { Icon(Icons.Default.Build, null) }, label = { Text("Control") }
                )
                NavigationBarItem(
                    selected = tab == 1, onClick = { tab = 1 },
                    icon = { Icon(Icons.Default.Article, null) }, label = { Text("Log") }
                )
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> ControlScreen(vm, shizuku, ui)
                else -> LogScreen(vm)
            }
            if (ui.busy) {
                Surface(
                    color = Color(0xCC000000),
                    modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                ) {
                    Row(
                        Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(ui.busyLabel.ifBlank { "working…" })
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlScreen(vm: MainViewModel, s: ShizukuState, ui: UiState) {
    val ctx = LocalContextSafe()
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) vm.onFontPicked(uri) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Shizuku status card
        SectionCard(title = "1 · Shizuku") {
            StatusRow("Service running", s.running)
            StatusRow("Permission granted", s.permissionGranted)
            StatusRow("Worker bound", s.serviceBound)
            if (s.serviceBound) InfoLine("Privilege: ${s.privilege}")
            InfoLine(s.message)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { vm.connect() }, enabled = s.running) {
                    Text("Connect")
                }
                OutlinedButton(onClick = { vm.refreshShizuku() }) { Text("Refresh") }
                OutlinedButton(onClick = { vm.resetShizuku() }) { Text("Reset") }
            }
            if (!s.running) {
                InfoLine(
                    "Start Shizuku first (its own app → ADB / wireless debugging, or root). " +
                    "Root gives full emoji replacement; shell gives diagnostics + updatable-font only."
                )
            }
        }

        // Font pick card
        SectionCard(title = "2 · Emoji font file") {
            val f = ui.pickedFont
            if (f == null) {
                InfoLine("Pick a .ttf emoji font (e.g. a NotoColorEmoji replacement).")
            } else {
                InfoLine("Selected: ${f.name}")
                InfoLine("Size: ${"%.2f".format(f.size / 1024.0 / 1024.0)} MB")
            }
            Spacer(Modifier.height(6.dp))
            Button(onClick = {
                picker.launch(arrayOf("font/ttf", "application/x-font-ttf",
                    "application/octet-stream", "*/*"))
            }) { Text(if (f == null) "Choose .ttf" else "Change file") }
        }

        // Actions card
        SectionCard(title = "3 · Actions") {
            ActionButton("Run diagnostics", Icons.Default.Search, enabled = s.serviceBound) {
                vm.runDiagnostics()
            }
            ActionButton("Apply · updatable font (no root)", Icons.Default.FontDownload,
                enabled = s.serviceBound && ui.pickedFont != null) { vm.applyUpdatable() }
            ActionButton("Apply · replace system font (root)", Icons.Default.Warning,
                enabled = s.serviceBound && ui.pickedFont != null) { vm.applySystemReplace() }
            ActionButton("Restore original fonts", Icons.Default.Restore,
                enabled = s.serviceBound) { vm.restore() }
            Divider(Modifier.padding(vertical = 4.dp))
            ActionButton("Reboot device (apply changes)", Icons.Default.RestartAlt,
                enabled = s.serviceBound) { vm.reboot() }
        }

        InfoLine(
            "Every action is recorded in the Log tab with the exact command, its output and " +
            "exit code — that's how we learn how this device changes its emoji."
        )
        Spacer(Modifier.height(60.dp))
    }
}

@Composable
private fun LogScreen(vm: MainViewModel) {
    val entries by vm.log.collectAsState()
    val ctx = LocalContextSafe()
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(onClick = { ctx.startActivity(
                android.content.Intent.createChooser(vm.exportLogIntent(), "Export log")
            ) }) { Text("Export") }
            OutlinedButton(onClick = { vm.clearLog() }) { Text("Clear") }
            Spacer(Modifier.weight(1f))
            Text("${entries.size} lines", Modifier.align(Alignment.CenterVertically),
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
        Divider()
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            reverseLayout = true
        ) {
            items(entries.reversed()) { e -> LogItem(e) }
        }
    }
}

@Composable
private fun LogItem(e: LogEntry) {
    val color = when (e.level) {
        LogLevel.ERROR -> Color(0xFFFF8A80)
        LogLevel.WARN -> Color(0xFFFFD180)
        LogLevel.CMD -> Color(0xFF9AD0FF)
        LogLevel.RESULT -> Color(0xFF7BE0C0)
        LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
    }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
        Column(Modifier.fillMaxWidth().padding(10.dp)) {
            Text("${e.timeString()}  ·  ${e.level}", fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(e.title, color = color, fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            if (e.detail.isNotBlank()) {
                Text(e.detail, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp,
                color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            if (ok) Icons.Default.CheckCircle else Icons.Default.Cancel,
            contentDescription = null,
            tint = if (ok) Color(0xFF7BE0C0) else Color(0xFFFF8A80),
            modifier = Modifier.size(18.dp)
        )
        Text(label)
    }
}

@Composable
private fun InfoLine(text: String) {
    Text(text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(icon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun LocalContextSafe() = androidx.compose.ui.platform.LocalContext.current
