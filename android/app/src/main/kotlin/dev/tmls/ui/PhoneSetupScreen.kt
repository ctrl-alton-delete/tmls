package dev.tmls.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.tmls.list.Monitor
import dev.tmls.list.PhoneHost
import dev.tmls.ssh.HostEntry
import dev.tmls.ssh.HostStore
import dev.tmls.ssh.SshKey

/**
 * HOST-7's setup: the phone is an ordinary ssh host on 127.0.0.1 (z2term's sshd, or Termux's).
 * Explains the one-time steps, shows the key to authorise, and saves the host entry and
 * `android.json`'s `phone_host`.
 */
@Composable
fun PhoneSetupScreen(
    phone: PhoneHost,
    hosts: HostStore,
    keys: List<SshKey>,
    monitor: Monitor,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val existing = hosts.config().host(phone.alias)
    var alias by remember { mutableStateOf(phone.alias.ifEmpty { PhoneHost.DEFAULT_ALIAS }) }
    var port by remember { mutableStateOf((existing?.port ?: PhoneHost.DEFAULT_PORT).toString()) }
    var user by remember { mutableStateOf(existing?.user?.ifEmpty { null } ?: "root") }
    var key by remember { mutableStateOf(keys.firstOrNull { it.configPath == existing?.identityFile } ?: keys.firstOrNull()) }
    var keyMenu by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current

    val entry = HostEntry(alias.trim(), hostName = "127.0.0.1", user = user.trim(), port = port.trim().toIntOrNull(), identityFile = key?.configPath.orEmpty())
    val problems = entry.problems() + if (port.trim().toIntOrNull() == null) mapOf("port" to "a number") else emptyMap()
    val listing = monitor.list.hosts.firstOrNull { it.host == phone.alias }

    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row { TextButton(onClick = onBack) { Text("← Back") } }
        Text("This phone as a host", style = MaterialTheme.typography.headlineSmall)
        listing?.let {
            val state = when {
                !it.listed -> "Listing…"
                it.online -> "Working: ${it.sessions.size} sessions."
                it.needsSignIn -> "Offline: ssh could not sign in (step 3)."
                else -> "Offline: ${it.error ?: "no answer"} (step 1)."
            }
            Text(state, color = if (it.online && it.listed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        }
        Text(
            "tmls has no tmux of its own: the phone's sessions run in a Linux app on the phone (z2term, or Termux) " +
                "and tmls reaches them over ssh on 127.0.0.1, like any other host. One-time steps:",
        )
        Text(
            "1. Start that app's ssh server and keep the app running. z2term: its sshd listens on port 2222 " +
                "(user root). Termux: pkg install openssh, then sshd (port 8022, your Termux user name).",
        )
        Text("2. Install tmux there (z2term's Alpine: apk add tmux; Termux: pkg install tmux).")
        Text("3. Add this key's public half to ~/.ssh/authorized_keys in that app:")
        if (keys.isEmpty()) {
            Text("No keys in tmls yet: make one under Keys first.", color = MaterialTheme.colorScheme.error)
        } else {
            Row {
                TextButton(onClick = { keyMenu = true }) { Text("Key: ${key?.name ?: "choose"}") }
                DropdownMenu(expanded = keyMenu, onDismissRequest = { keyMenu = false }) {
                    keys.forEach { k -> DropdownMenuItem(text = { Text(k.name) }, onClick = { key = k; keyMenu = false }) }
                }
                key?.publicKey?.let { pub -> TextButton(onClick = { clipboard.setText(AnnotatedString(pub)) }) { Text("Copy public key") } }
            }
            key?.publicKey?.let { pub ->
                SelectionContainer { Text(pub, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                Text(
                    "In the app's shell: mkdir -p ~/.ssh && echo '<paste>' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys",
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Text("4. Save the host:")
        OutlinedTextField(
            alias, { alias = it.trim() }, label = { Text("Name in the list") }, singleLine = true,
            isError = problems["alias"] != null, supportingText = problems["alias"]?.let { { Text(it) } },
            modifier = Modifier.fillMaxWidth().testTag("phone-alias"),
        )
        OutlinedTextField(
            port, { port = it.trim() }, label = { Text("Port (z2term 2222, Termux 8022)") }, singleLine = true,
            isError = problems["port"] != null, supportingText = problems["port"]?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag("phone-port"),
        )
        OutlinedTextField(
            user, { user = it.trim() }, label = { Text("User (z2term root)") }, singleLine = true,
            isError = problems["user"] != null, supportingText = problems["user"]?.let { { Text(it) } },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            enabled = problems.isEmpty(),
            onClick = {
                val old = phone.alias.takeIf { it.isNotEmpty() && hosts.config().host(it) != null }
                hosts.saveHost(entry, old)
                phone.save(entry.alias)
                monitor.reload()
                saved = true
            },
            modifier = Modifier.testTag("phone-save"),
        ) { Text("Save as this phone's host") }
        if (saved) Text("Saved: ${entry.alias} → ${entry.user}@127.0.0.1:${entry.port}. It is listed first, as this phone.")
    }
}
