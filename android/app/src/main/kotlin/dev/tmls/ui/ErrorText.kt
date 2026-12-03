package dev.tmls.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import dev.tmls.ssh.SshErrors

/** An ssh failure: [prefix] and the line that matters first, then the rest of stderr, smaller. */
@Composable
fun ErrorText(prefix: String, message: String?, modifier: Modifier = Modifier) {
    val readable = SshErrors.readable(message)
    Column(modifier) {
        Text("$prefix: ${readable.headline}", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
        readable.details.forEach {
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
    }
}
