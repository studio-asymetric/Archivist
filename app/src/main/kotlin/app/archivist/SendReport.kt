package app.archivist

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows all of what would be sent, takes a few words, and sends only on the button. */
@Composable
fun SendReport(back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Sent?>(null) }
    val log = remember { Report.read(context) }
    FullPage(back) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Title("Send report", back)
            val done = result as? Sent.Done
            if (done != null) {
                Text("Sent. Thank you. Its number is ${done.id}.", style = MaterialTheme.typography.titleMedium)
                Button(onClick = back) { Text("Close") }
            } else {
                OutlinedTextField(note, { note = it.take(2_000) }, Modifier.fillMaxWidth(), label = { Text("What went wrong? (optional)") }, minLines = 3)
                (result as? Sent.Failed)?.let { Text(it.why, color = MaterialTheme.colorScheme.error) }
                Button(
                    enabled = !sending && (note.isNotBlank() || log.isNotBlank()),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        sending = true
                        scope.launch {
                            result = withContext(Dispatchers.IO) { Report.send(Report.body(context, note = note, log = log)) }
                            sending = false
                        }
                    },
                ) { Text(if (sending) "Sending…" else "Send") }
                Text(
                    "This goes with it: the app and Android version, your phone model, and the diary below. No videos, file names or places. What you write above is sent as it is.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(log.ifBlank { "The diary is empty." }.takeLast(8_000), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
