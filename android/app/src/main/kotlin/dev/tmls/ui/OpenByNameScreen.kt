package dev.tmls.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.tmls.core.sessionNameProblem
import dev.tmls.settings.Settings
import dev.tmls.term.SessionManager

/**
 * Open a session by typing its name (M2's picker, kept beside the list): for a session the
 * list does not show yet (a new one, or a host that needs a sign-in in a tab), created when
 * there is none.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OpenByNameScreen(
    hosts: List<String>,
    manager: SessionManager,
    settings: Settings,
    onOpened: () -> Unit,
    onHosts: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var host by remember { mutableStateOf(settings.lastHost.takeIf { it in hosts } ?: hosts.firstOrNull().orEmpty()) }
    var name by remember { mutableStateOf(settings.lastSession.ifEmpty { "main" }) }
    var hostMenu by remember { mutableStateOf(false) }
    val problem = if (name.isEmpty()) null else runCatching { sessionNameProblem(name) }.getOrNull()

    fun open() {
        if (host.isEmpty() || name.isEmpty() || problem != null) return
        settings.lastHost = host
        settings.lastSession = name
        manager.open(host, name)
        onOpened()
    }

    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row { TextButton(onClick = onBack) { Text("← Back") } }
        Text("Open by name", style = MaterialTheme.typography.headlineSmall)
        if (hosts.isEmpty()) {
            Text("No hosts yet. Add one first.")
            Button(onClick = onHosts) { Text("Add a host") }
            return@Column
        }
        ExposedDropdownMenuBox(expanded = hostMenu, onExpandedChange = { hostMenu = it }) {
            OutlinedTextField(
                value = host,
                onValueChange = {},
                readOnly = true,
                label = { Text("Host") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(hostMenu) },
                modifier = Modifier.fillMaxWidth().menuAnchor(androidx.compose.material3.ExposedDropdownMenuAnchorType.PrimaryNotEditable).testTag("host"),
            )
            DropdownMenu(expanded = hostMenu, onDismissRequest = { hostMenu = false }) {
                hosts.forEach { h -> DropdownMenuItem(text = { Text(h) }, onClick = { host = h; hostMenu = false }) }
            }
        }
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.trim() },
            label = { Text("New or existing session") },
            isError = problem != null,
            supportingText = { Text(problem ?: "Attaches to it, or creates it when the host has none of that name.") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onGo = { open() }),
            modifier = Modifier.fillMaxWidth().testTag("session"),
        )
        Button(onClick = { open() }, enabled = host.isNotEmpty() && name.isNotEmpty() && problem == null, modifier = Modifier.testTag("open")) {
            Text("Open")
        }
    }
}
