package dev.tmls.term

import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.shared.terminal.io.extrakeys.ExtraKeysView
import com.termux.view.TerminalView
import dev.tmls.list.Monitor
import dev.tmls.settings.Settings
import dev.tmls.ui.hostColor
import kotlinx.coroutines.delay

/**
 * The terminal (spec TERM-1…TERM-6, KB-1…KB-8): the tab strip, the current tab's screen, the bar
 * over an ended tab, the composer, and the extra-keys row right above the soft keyboard.
 */
@Composable
fun TerminalScreen(
    manager: SessionManager,
    settings: Settings,
    monitor: Monitor?,
    onHome: () -> Unit,
    onForgetHostKey: (Tab) -> Unit,
) {
    val tab = manager.current
    var composerOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val input = remember { TerminalInput(context, settings, { manager.current }, { composerOpen = !composerOpen }) }

    Column(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding().navigationBarsPadding().imePadding()) {
        TabStrip(manager, monitor, onHome = onHome, onCompose = { composerOpen = !composerOpen })

        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("terminal"),
            factory = { ctx ->
                TerminalView(ctx, null).apply {
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    input.terminalView = this
                    setTerminalViewClient(input)
                    // creates the renderer (monospace); setTypeface before it would hit a null renderer
                    setTextSize(settings.textSizePx.takeIf { it > 0 } ?: TerminalInput.defaultTextSizePx(ctx))
                    isFocusable = true
                    isFocusableInTouchMode = true
                    keepScreenOn = false
                    addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                        val view = v as TerminalView
                        view.currentSession?.emulator?.let { manager.lastSize = intArrayOf(it.mColumns, it.mRows, 12, 24) }
                    }
                }
            },
            update = { view -> tab?.let { manager.attach(view, it) } },
        )
        DisposableEffect(Unit) { onDispose { manager.view = null } }

        tab?.ended?.let { ended -> EndedBar(ended, tab.retryAt, networkUp = monitor?.networkUp ?: true, onReattach = { manager.reattach(tab) }, onForget = { onForgetHostKey(tab) }, onClose = { manager.close(tab) }) }

        if (composerOpen && tab != null) Composer(manager, tab, settings, onClose = { composerOpen = false })

        AndroidView(
            modifier = Modifier.fillMaxWidth().height(EXTRA_KEYS_ROW_HEIGHT * 2),
            factory = { ctx ->
                ExtraKeysView(ctx, null).apply {
                    input.extraKeysView = this
                    setExtraKeysViewClient(input.extraKeysClient())
                    setButtonTextAllCaps(true)
                    reload(TerminalInput.parseLayout(settings.extraKeys) ?: TerminalInput.parseLayout(Settings.DEFAULT_EXTRA_KEYS))
                }
            },
        )
    }

    LaunchedEffect(tab?.id) { if (tab != null && !composerOpen) input.showKeyboard() }
    if (tab == null) LaunchedEffect(Unit) { onHome() }
}

@Composable
private fun TabStrip(manager: SessionManager, monitor: Monitor?, onHome: () -> Unit, onCompose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onHome) { Text("☰") }
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            manager.tabs.forEach { t ->
                var menu by remember { mutableStateOf(false) }
                // TERM-2: the host's colour and the session's status mark
                val mark = if (t.ended != null) "⊘" else monitor?.session(t.host, t.name)?.mark ?: "·"
                FilterChip(
                    selected = t == manager.current,
                    onClick = { if (t == manager.current) menu = true else manager.show(t) },
                    leadingIcon = {
                        Surface(color = hostColor(monitor?.color(t.host)), shape = androidx.compose.foundation.shape.CircleShape, modifier = Modifier.size(8.dp)) {}
                    },
                    label = {
                        Text("$mark ${t.label}", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(140.dp))
                    },
                    modifier = Modifier.testTag("tab-${t.host}-${t.name}"),
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Reattach") }, onClick = { menu = false; manager.reattach(t) })
                    DropdownMenuItem(text = { Text("Close tab (detach)") }, onClick = { menu = false; manager.close(t) })
                }
            }
        }
        TextButton(onClick = onCompose, modifier = Modifier.testTag("compose")) { Text("✎") }
    }
}

@Composable
private fun EndedBar(ended: Ended, retryAt: Long?, networkUp: Boolean, onReattach: () -> Unit, onForget: () -> Unit, onClose: () -> Unit) {
    // TERM-3: "connection lost — reconnecting in Ns", counting down
    var now by remember { mutableStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(retryAt) {
        while (retryAt != null) {
            now = android.os.SystemClock.elapsedRealtime()
            delay(250)
        }
    }
    val message = when {
        !ended.reconnect -> ended.message
        !networkUp -> "${ended.message} — no network; reconnecting when it is back"
        retryAt != null -> "${ended.message} — reconnecting in ${((retryAt - now + 999) / 1000).coerceAtLeast(0)} s"
        else -> "${ended.message} — reconnecting…"
    }
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth().testTag("ended")) {
        Column(Modifier.padding(8.dp)) {
            Text(message, color = MaterialTheme.colorScheme.onErrorContainer)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ended.hostKeyChanged) TextButton(onClick = onForget) { Text("Forget old key") }
                TextButton(onClick = onReattach, modifier = Modifier.testTag("reattach")) { Text("Reattach") }
                TextButton(onClick = onClose) { Text("Close tab") }
            }
        }
    }
}

/** KB-8: a normal Android text field (suggestions, dictation, swipe); Send pastes it as one. */
@Composable
private fun Composer(manager: SessionManager, tab: Tab, settings: Settings, onClose: () -> Unit) {
    val focus = remember { FocusRequester() }
    var historyOpen by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            OutlinedTextField(
                value = tab.draft,
                onValueChange = { tab.draft = it },
                modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).focusRequester(focus).testTag("composer"),
                placeholder = { Text("Message to ${tab.name}") },
                maxLines = 6,
            )
            FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                // two buttons, not a remembered toggle: a toggle left off made Send look broken
                TextButton(
                    onClick = {
                        manager.sendText(tab, tab.draft, enter = true)
                        tab.draft = ""
                    },
                    enabled = tab.draft.isNotEmpty() && tab.ended == null,
                    modifier = Modifier.testTag("send"),
                ) { Text("Send ⏎") }
                TextButton(
                    onClick = {
                        manager.sendText(tab, tab.draft, enter = false)
                        tab.draft = ""
                    },
                    enabled = tab.draft.isNotEmpty() && tab.ended == null,
                    modifier = Modifier.testTag("paste"),
                ) { Text("Paste only") }
                Column {
                    TextButton(onClick = { historyOpen = true }, enabled = manager.history.isNotEmpty()) { Text("History") }
                    DropdownMenu(expanded = historyOpen, onDismissRequest = { historyOpen = false }) {
                        manager.history.forEach { h ->
                            DropdownMenuItem(
                                text = { Text(h, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                onClick = { tab.draft = h; historyOpen = false },
                            )
                        }
                    }
                }
                AssistChip(onClick = onClose, label = { Text("Close") })
            }
            tab.sendStatus?.let {
                Text(
                    it.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (it.ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("send-status"),
                )
            }
        }
    }
    LaunchedEffect(tab.id) { focus.requestFocus() }
}

private val EXTRA_KEYS_ROW_HEIGHT = 40.dp
