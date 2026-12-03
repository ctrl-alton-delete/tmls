package dev.tmls.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.tmls.core.HostListing
import dev.tmls.core.Session
import dev.tmls.core.SessionStatus
import dev.tmls.core.attachText
import dev.tmls.core.killArgv
import dev.tmls.core.renameArgv
import dev.tmls.core.run
import dev.tmls.core.sessionNameProblem
import dev.tmls.list.Monitor
import dev.tmls.list.PhoneHost
import dev.tmls.ssh.SshErrors
import dev.tmls.term.SessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The start screen (spec LIST-1…LIST-5, HOST-7): every session on every host, grouped under a
 * header per host, `top` sessions above them; tap opens a tab, long-press the session's menu,
 * pull to refresh.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionListScreen(
    monitor: Monitor,
    phone: PhoneHost,
    manager: SessionManager,
    status: String,
    onOpened: () -> Unit,
    onOpenByName: () -> Unit,
    onPhoneSetup: () -> Unit,
    onHosts: () -> Unit,
    onKeys: () -> Unit,
    onSettings: () -> Unit,
    onDiagnostics: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val list = monitor.list
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(refreshing) {
        if (refreshing) {
            monitor.refresh()
            delay(1200) // listings arrive one host at a time; the spinner only says "asked"
            refreshing = false
        }
    }
    var menuFor by remember { mutableStateOf<Session?>(null) }
    var renaming by remember { mutableStateOf<Session?>(null) }
    var killing by remember { mutableStateOf<Session?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val phoneAlias = phone.alias

    fun open(s: Session) {
        manager.open(s.host, s.name)
        onOpened()
    }

    /** Runs a one-shot command off the main thread; says what failed, refreshes the host. */
    fun act(host: String, argv: List<String>, done: () -> Unit = {}) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { run(argv, 20_000u) } }
            result.onFailure { message = SshErrors.readable(it.message).headline }.onSuccess { done() }
            monitor.refreshHost(host)
        }
    }

    @Composable
    fun row(s: Session, showHost: Boolean) {
        Box {
            SessionRow(
                s, showHost = showHost, open = manager.tabs.any { it.host == s.host && it.name == s.name },
                onClick = { open(s) }, onLongClick = { menuFor = s },
            )
            DropdownMenu(expanded = menuFor == s, onDismissRequest = { menuFor = null }) {
                @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
                DropdownMenuItem(text = { Text("Open") }, onClick = { menuFor = null; open(s) })
                DropdownMenuItem(
                    text = { Text(if (s.pinned) "Unpin" else "Pin") },
                    onClick = {
                        menuFor = null
                        runCatching { monitor.setPinned(s, !s.pinned) }.onFailure { message = it.message }
                    },
                    modifier = Modifier.testTag("pin"),
                )
                DropdownMenuItem(text = { Text("Rename…") }, onClick = { menuFor = null; renaming = s })
                DropdownMenuItem(text = { Text("Kill…") }, onClick = { menuFor = null; killing = s })
                DropdownMenuItem(
                    text = { Text("Copy attach command") },
                    onClick = { menuFor = null; clipboard.setText(AnnotatedString(attachText(s.host, s.name))) },
                )
            }
        }
    }

    PullToRefreshBox(isRefreshing = refreshing, onRefresh = { refreshing = true }, modifier = modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().testTag("session-list"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("tmls", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                    if (manager.tabs.isNotEmpty()) {
                        TextButton(onClick = { manager.current?.let(manager::show) ?: manager.show(manager.tabs.first()); onOpened() }, modifier = Modifier.testTag("tabs")) {
                            Text("Tabs (${manager.tabs.size})")
                        }
                    }
                }
                if (!monitor.networkUp) Text("No network: the list shows the last listings.", color = MaterialTheme.colorScheme.error)
                message?.let { m ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(m, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        TextButton(onClick = { message = null }) { Text("OK") }
                    }
                }
            }
            if (list.top.isNotEmpty()) {
                item { SectionTitle("Top") }
                list.top.forEach { s -> item(key = "top/${s.host}/${s.name}") { row(s, showHost = true) } }
            }
            list.hosts.forEach { h ->
                item(key = "host/${h.host}") {
                    HostHeader(h, label = if (h.host == phoneAlias) phone.label else null, onSetup = onPhoneSetup.takeIf { h.host == phoneAlias })
                }
                h.sessions.forEach { s -> item(key = "s/${s.host}/${s.name}") { row(s, showHost = false) } }
            }
            item {
                Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (list.hosts.isEmpty()) {
                        Text("No hosts yet. Add one, or set up this phone as a host.")
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onOpenByName, modifier = Modifier.testTag("open-by-name")) { Text("Open by name") }
                        OutlinedButton(onClick = onHosts) { Text("Hosts") }
                        OutlinedButton(onClick = onKeys) { Text("Keys") }
                        OutlinedButton(onClick = onSettings) { Text("Settings") }
                        if (list.hosts.none { it.host == phoneAlias }) OutlinedButton(onClick = onPhoneSetup) { Text("This phone…") }
                    }
                    TextButton(onClick = onDiagnostics) { Text("Diagnostics") }
                    Text(status, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }

    renaming?.let { s ->
        var name by remember(s) { mutableStateOf(s.name) }
        val problem = runCatching { sessionNameProblem(name) }.getOrNull()
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename ${s.host}: ${s.name}") },
            text = {
                OutlinedTextField(
                    value = name, onValueChange = { name = it.trim() }, singleLine = true,
                    isError = problem != null, supportingText = problem?.let { { Text(it) } },
                    modifier = Modifier.testTag("rename-field"),
                )
            },
            confirmButton = {
                TextButton(enabled = problem == null && name.isNotEmpty() && name != s.name, onClick = {
                    renaming = null
                    act(s.host, renameArgv(s.host, s.name, name)) { manager.renamed(s.host, s.name, name) }
                }) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }

    killing?.let { s ->
        AlertDialog(
            onDismissRequest = { killing = null },
            title = { Text("Kill ${s.host}: ${s.name}?") },
            text = { Text("Ends the tmux session and everything running in it.") },
            confirmButton = {
                TextButton(onClick = {
                    killing = null
                    manager.tabs.firstOrNull { it.host == s.host && it.name == s.name }?.let(manager::close)
                    act(s.host, killArgv(s.host, s.name))
                }, modifier = Modifier.testTag("kill-confirm")) { Text("Kill", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { killing = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 2.dp))
}

/** A host's header (LIST-1, HOST-5, HOST-7): colour, name, and why it is offline. */
@Composable
private fun HostHeader(h: HostListing, label: String?, onSetup: (() -> Unit)?) {
    Column(Modifier.padding(top = 12.dp).testTag("host-${h.host}")) {
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
            Surface(color = hostColor(h.color), shape = CircleShape, modifier = Modifier.size(10.dp)) {}
            val state = when {
                !h.listed -> " · listing…"
                h.needsSignIn -> " · offline (auth)"
                !h.online -> " · offline"
                h.sessions.isEmpty() -> " · no sessions"
                else -> ""
            }
            Text(
                (label?.let { "$it · ${h.host}" } ?: h.host) + state,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 8.dp).weight(1f),
            )
            if (onSetup != null && h.listed && !h.online) TextButton(onClick = onSetup) { Text("Setup help") }
        }
        if (h.listed && !h.online) {
            val why = if (h.needsSignIn) "ssh needs a password, a key or a host-key answer: open a session by name to sign in in a tab."
            else h.error ?: "no answer"
            Text(why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

/** LIST-2: mark, name, agent, attached, age, pin; what a waiting agent asks under it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionRow(s: Session, showHost: Boolean, open: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val markColor = when (s.status) {
        SessionStatus.WAITING -> Color(0xFFFFB74D)
        SessionStatus.ERROR -> MaterialTheme.colorScheme.error
        SessionStatus.RUNNING -> Color(0xFF81C784)
        SessionStatus.UNSEEN -> Color(0xFF64B5F6)
        SessionStatus.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Session menu")
            .padding(vertical = 6.dp)
            .testTag("row-${s.host}-${s.name}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.mark, color = markColor, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(end = 8.dp))
            Text(
                (if (showHost) "${s.host}: " else "") + s.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            s.agent?.let { Text("  $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                val bits = listOfNotNull(
                    "tab".takeIf { open },
                    "attached".takeIf { s.attached > 0u && !open },
                    s.lastOutputAgeS?.let { age(it.toLong()) },
                    "★".takeIf { s.pinned },
                )
                Text(bits.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val under = when {
            s.status == SessionStatus.WAITING -> s.reason ?: "waiting for you"
            else -> s.title
        }
        under?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 22.dp))
        }
    }
}

/** "12s", "5m", "3h", "2d". */
fun age(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60}m"
    seconds < 86400 -> "${seconds / 3600}h"
    else -> "${seconds / 86400}d"
}

/** tmls's host palette (LIST-7) by name; grey for none. */
fun hostColor(name: String?): Color = when (name) {
    "blue" -> Color(0xFF5B9BD5)
    "teal" -> Color(0xFF4DB6AC)
    "violet" -> Color(0xFF9575CD)
    "green" -> Color(0xFF81C784)
    "amber" -> Color(0xFFFFB74D)
    "rose" -> Color(0xFFF06292)
    else -> Color.Gray
}
