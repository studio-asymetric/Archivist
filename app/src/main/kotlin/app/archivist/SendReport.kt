package app.archivist

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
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
    var span by rememberSaveable { mutableStateOf("night") }
    var from by remember { mutableStateOf(LocalDateTime.now().minusDays(1)) }
    var to by remember { mutableStateOf(LocalDateTime.now()) }
    val (log, cut) = remember(span, from, to) {
        val now = LocalDateTime.now()
        val today = now.toLocalDate().atStartOfDay()
        when (span) {
            "night" -> Report.read(context, today.minusHours(6), minOf(now, today.plusHours(12)))
            "today" -> Report.read(context, today, now)
            "week" -> Report.read(context, now.minusDays(7), now)
            else -> Report.read(context, from, to)
        }
    }
    FullPage(back) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Title("Send report", back)
            val done = result as? Sent.Done
            if (done != null) {
                Text("Sent. Thank you. Its number is ${done.id}.", style = MaterialTheme.typography.titleMedium)
                Button(onClick = back) { Text("Close") }
            } else {
                Text("Which time should it cover?", style = MaterialTheme.typography.titleMedium)
                Chips(listOf("night" to "Last night", "today" to "Today", "week" to "Last 7 days", "own" to "Choose"), span) { span = it }
                AnimatedVisibility(span == "own") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Moment("From", from) { from = it; if (to < it) to = it.plusHours(1) }
                        Moment("To", to) { to = it; if (from > it) from = it.minusHours(1) }
                    }
                }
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
                if (cut) Text("That is a lot. Only the newest part of it fits.", style = MaterialTheme.typography.bodySmall)
                Text(log.ifBlank { "Nothing was written down in that time." }.takeLast(8_000), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** A button with a day and time on it, which asks for the one and then the other. */
@Composable
private fun RowScope.Moment(label: String, at: LocalDateTime, set: (LocalDateTime) -> Unit) {
    val context = LocalContext.current
    OutlinedButton(
        modifier = Modifier.weight(1f),
        onClick = {
            DatePickerDialog(context, { _, y, m, d ->
                TimePickerDialog(context, { _, h, min -> set(LocalDateTime.of(y, m + 1, d, h, min)) }, at.hour, at.minute, true).show()
            }, at.year, at.monthValue - 1, at.dayOfMonth).show()
        },
    ) { Text("$label ${at.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT))}", style = MaterialTheme.typography.labelMedium) }
}
