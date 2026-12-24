package app.archivist

import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private var screen by mutableStateOf("home")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        screen = intent.getStringExtra("screen") ?: "home"
        val app = applicationContext
        fileWork.launch { Replacer.recover(app); Replacer.purge(app) }
        if (Settings(this).setupDone) {
            Scheduler.scheduleEvening(this)
            ChargeWorker.schedule(this)
        }

        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                        var setup by remember { mutableStateOf(!Settings(app).setupDone) }
                        BackHandler(enabled = screen != "home") { screen = "home" }
                        when {
                            setup -> SettingsScreen(first = true) { setup = false; screen = "home" }
                            screen == "settings" -> SettingsScreen(first = false) { screen = "home" }
                            screen == "tonight" -> Tonight()
                            screen == "review" -> Review()
                            screen == "library" -> Library(worthwhileOnly = false) { screen = "queue" }
                            screen == "older" -> Library(worthwhileOnly = true) { screen = "queue" }
                            screen == "queue" -> Queue()
                            screen == "history" -> History()
                            else -> Home { screen = it }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        screen = intent.getStringExtra("screen") ?: "home"
    }
}

@Composable
private fun Home(go: (String) -> Unit) {
    val context = LocalContext.current
    val queue = items(Status.PLANNED, Status.ENCODING, Status.PAUSED)
    val review = items(Status.REVIEW, Status.REPLACING)
    val done = items(Status.DONE)
    val skipped = items(Status.SKIPPED)
    val scope = rememberCoroutineScope()
    var older by remember { mutableStateOf(0) }
    var confirmPurge by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        older = withContext(Dispatchers.IO) {
            Media.scan(context)
            val settings = Settings(context)
            val store = Store.get(context)
            Media.library(context).count {
                it.folder in settings.folders && it.supported && store.byUri(it.uri) == null &&
                    Rules.isAboveThreshold(it.size, it.durationMs, it.width, it.height, 30f, settings.threshold)
            }
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("Archivist")
        val kept = done.filter { it.backup != null }
        Text("Freed so far: ${size(done.filter { it.backup == null }.sumOf { it.size - it.outputSize })}")
        if (kept.isNotEmpty()) {
            val until = kept.maxOf { it.replacedAt } + Settings(context).keepOriginalDays * 86_400_000L
            Text("${size(kept.sumOf { it.size })} more is freed when kept originals are deleted, by ${DateFormat.getDateInstance().format(Date(until))}.")
            if (StatFs(context.filesDir.path).availableBytes < 5_000_000_000) {
                OutlinedButton(onClick = { confirmPurge = true }) { Text("Storage is low. Delete kept originals now") }
            }
        }
        val replacedToday = skipped.lastOrNull()
        Button(onClick = { go("review") }, enabled = review.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text("Review compressed videos (${review.size})")
        }
        OutlinedButton(onClick = { go("tonight") }, modifier = Modifier.fillMaxWidth()) {
            Text("Waiting for tonight: ${queue.count { !it.urgent && it.status != Status.PAUSED }}")
        }
        replacedToday?.let { Text("Last skipped: ${it.name}. ${it.note}", style = MaterialTheme.typography.bodySmall) }
        if (older > 0) TextButton(onClick = { go("older") }) { Text("$older older videos could be compressed") }
        HorizontalDivider()
        TextButton(onClick = { go("library") }) { Text("Library") }
        TextButton(onClick = { go("queue") }) { Text("Queue (${queue.size})") }
        TextButton(onClick = { go("history") }) { Text("History and restore") }
        TextButton(onClick = { go("settings") }) { Text("Settings") }
        PhoneSettings()
    }
    if (confirmPurge) {
        AlertDialog(
            onDismissRequest = { confirmPurge = false },
            title = { Text("Delete kept originals?") },
            text = { Text("The compressed videos stay. You will no longer be able to restore the originals.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPurge = false
                    scope.launch(Dispatchers.IO) { Replacer.purge(context, Long.MAX_VALUE) }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmPurge = false }) { Text("Keep them") } },
        )
    }
}

@Composable
private fun History() {
    val context = LocalContext.current.applicationContext
    val all = items(Status.DONE, Status.RESTORED, Status.REJECTED, Status.SKIPPED).reversed()
    val write = rememberWriteRequest()
    Column {
        Title("History")
        LazyColumn {
            items(all, key = { it.id }) { item ->
                val text = when (item.status) {
                    Status.DONE -> "Replaced, ${size(item.size)} → ${size(item.outputSize)}"
                    Status.RESTORED -> "Original restored"
                    Status.REJECTED -> "You kept the original"
                    else -> item.note ?: "Skipped"
                }
                ListItem(
                    headlineContent = { Text(item.name) },
                    supportingContent = { Text(text) },
                    trailingContent = {
                        if (item.status == Status.DONE && item.backup != null) {
                            TextButton(onClick = {
                                write(listOf(item)) { fileWork.launch { runCatching { Replacer.restore(context, item) } } }
                            }) { Text("Restore") }
                        }
                    },
                )
            }
        }
    }
}
