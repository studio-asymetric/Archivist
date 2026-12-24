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
import kotlinx.coroutines.delay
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
        Status()
        val kept = done.filter { it.backup != null }
        Text("Freed so far: ${size(done.filter { it.backup == null }.sumOf { it.size - it.outputSize })}")
        if (kept.isNotEmpty()) {
            val until = kept.maxOf { it.replacedAt } + Settings(context).keepOriginalDays * 86_400_000L
            Text("${size(kept.sumOf { it.size })} more is freed when kept originals are deleted, by ${DateFormat.getDateInstance().format(Date(until))}.")
            if (StatFs(context.filesDir.path).availableBytes < 5_000_000_000) {
                OutlinedButton(onClick = { confirmPurge = true }) { Text("Storage is low. Delete kept originals now") }
            }
        }
        Button(onClick = { go("review") }, enabled = review.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text("Review compressed videos (${review.size})")
        }
        OutlinedButton(onClick = { go("tonight") }, modifier = Modifier.fillMaxWidth()) {
            Text("Tonight from ${Settings(context).plugInTime}: ${queue.count { !it.urgent && it.status != Status.PAUSED }} waiting")
        }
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

/** What is happening right now, or how the last video ended. */
@Composable
private fun Status() {
    val context = LocalContext.current
    val running by NightWorker.running.collectAsState()
    val waiting = items(Status.PLANNED, Status.ENCODING)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    val active = running
    if (!context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) {
        Text("Notifications are off, so you will not see progress, the evening plan or the morning review.", color = MaterialTheme.colorScheme.error)
        TextButton(onClick = {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }) { Text("Turn on notifications") }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (active != null) {
                Text((if (Encoder.hot) "Cooling down, " else "Compressing: ") + active.describe(now), style = MaterialTheme.typography.titleMedium)
                Text(active.name, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { active.done }, modifier = Modifier.fillMaxWidth())
            } else {
                val title = when {
                    waiting.any { it.urgent } -> "Starting…"
                    waiting.isNotEmpty() -> "Waiting until the phone is charging and left alone"
                    else -> "Nothing is being compressed"
                }
                Text(title, style = MaterialTheme.typography.titleMedium)
                Settings(context).lastResult?.let { Text("Last: $it", style = MaterialTheme.typography.bodySmall) }
            }
        }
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
