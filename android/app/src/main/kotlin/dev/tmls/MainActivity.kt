package dev.tmls

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import dev.tmls.core.agentRules
import dev.tmls.core.version
import dev.tmls.spike.SpikeChecks
import dev.tmls.spike.SpikeScreen
import dev.tmls.term.TerminalScreen
import dev.tmls.ui.HostsScreen
import dev.tmls.ui.KeysScreen
import dev.tmls.ui.OpenByNameScreen
import dev.tmls.ui.PhoneSetupScreen
import dev.tmls.ui.SessionListScreen
import dev.tmls.ui.SettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

/** The session list (home), the terminal, open by name, hosts, the phone's setup, keys, settings, diagnostics. */
class MainActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as TmlsApp
        val core = app.coreError?.let { Result.failure(it) } ?: runCatching { CoreInfo(version(), agentRules().count.toInt()) }
        val status = describe(core).joinToString(" · ") + (app.tools.missing().takeIf { it.isNotEmpty() }?.let { " · missing: ${it.joinToString()}" } ?: "")
        // the tabs' foreground-service notification (ARCH-5) needs this on Android 13+
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        // NF-5: the tabs open when the process was last killed come back
        app.sessions.restore()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                var crash by rememberSaveable { mutableStateOf(CrashLog.pending(this)) }
                crash?.let { report -> CrashDialog(report, onDismiss = { CrashLog.dismiss(this); crash = null }) }
                var screen by rememberSaveable { mutableStateOf(if (app.sessions.current != null) Screen.Terminal else Screen.Home) }
                val monitor = app.monitor
                fun go(to: Screen) {
                    // the host editor and the phone setup change the hosts the list shows
                    if (screen == Screen.Hosts || screen == Screen.Settings) monitor?.reload()
                    screen = to
                }
                BackHandler(enabled = screen != Screen.Home) { go(Screen.Home) }
                if (screen == Screen.Terminal) {
                    TerminalScreen(
                        app.sessions, app.settings, monitor,
                        onHome = { screen = Screen.Home },
                        onForgetHostKey = { tab ->
                            @Suppress("OPT_IN_USAGE")
                            GlobalScope.launch(Dispatchers.IO) {
                                runCatching { app.keys.forgetHostKey(tab.host) }
                                launch(Dispatchers.Main) { app.sessions.reattach(tab) }
                            }
                        },
                    )
                } else {
                    Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
                        val inner = Modifier.padding(padding).padding(16.dp)
                        when (screen) {
                            Screen.Home -> if (monitor != null) {
                                SessionListScreen(
                                    monitor, app.phone, app.sessions, status,
                                    onOpened = { go(Screen.Terminal) },
                                    onOpenByName = { go(Screen.Open) },
                                    onPhoneSetup = { go(Screen.Phone) },
                                    onHosts = { go(Screen.Hosts) },
                                    onKeys = { go(Screen.Keys) },
                                    onSettings = { go(Screen.Settings) },
                                    onDiagnostics = { go(Screen.Diagnostics) },
                                    modifier = inner,
                                )
                            } else {
                                // without the Rust core there is no list; say why and keep the rest usable
                                androidx.compose.foundation.layout.Column(inner) {
                                    Text(status, color = MaterialTheme.colorScheme.error)
                                    TextButton(onClick = { go(Screen.Open) }) { Text("Open by name") }
                                    TextButton(onClick = { go(Screen.Diagnostics) }) { Text("Diagnostics") }
                                }
                            }
                            Screen.Open -> OpenByNameScreen(
                                app.hosts.hosts(), app.sessions, app.settings,
                                onOpened = { go(Screen.Terminal) },
                                onHosts = { go(Screen.Hosts) },
                                onBack = { go(Screen.Home) },
                                modifier = inner,
                            )
                            Screen.Phone -> if (monitor != null) {
                                PhoneSetupScreen(app.phone, app.hosts, app.keys.list(), monitor, onBack = { go(Screen.Home) }, modifier = inner)
                            }
                            Screen.Hosts -> HostsScreen(app.hosts, app.keys.list(), onBack = { go(Screen.Home) }, modifier = inner)
                            Screen.Keys -> KeysScreen(app.keys, onBack = { go(Screen.Home) }, modifier = inner)
                            Screen.Settings -> SettingsScreen(app.settings, app.hosts, onBack = { go(Screen.Home) }, modifier = inner)
                            Screen.Diagnostics -> SpikeScreen(SpikeChecks(app.tools), status, inner)
                            Screen.Terminal -> {}
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // LIST-1: the list is polled while the app is in front (M4 adds the background)
        (application as TmlsApp).monitor?.setForeground(true)
    }

    override fun onStop() {
        (application as TmlsApp).monitor?.setForeground(false)
        super.onStop()
    }

    enum class Screen { Home, Terminal, Open, Phone, Hosts, Keys, Settings, Diagnostics }
}

/** The last crash's report (CrashLog), so it can be copied and sent without adb. */
@androidx.compose.runtime.Composable
private fun CrashDialog(report: String, onDismiss: () -> Unit) {
    @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = {},
        title = { Text("tmls crashed last time") },
        text = {
            SelectionContainer(Modifier.verticalScroll(rememberScrollState())) {
                Text(report, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        },
        confirmButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(report)) }) { Text("Copy") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Dismiss") } },
    )
}

data class CoreInfo(val version: String, val agentRules: Int)

/** One line per fact; a failure to load the Rust library shows its message instead. */
fun describe(core: Result<CoreInfo>): List<String> =
    core.fold(
        onSuccess = { listOf(it.version, "${it.agentRules} agent detection rules") },
        onFailure = { listOf("core failed to load", it.toString()) },
    )
