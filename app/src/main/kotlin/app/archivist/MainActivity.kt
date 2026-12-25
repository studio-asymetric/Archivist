package app.archivist

import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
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

    override fun onStart() {
        super.onStart()
        // Opening the app gives it Android's daily allowance for long work back.
        Settings(this).longModeAgain = 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A change of theme builds the screen anew; stay on the same page then.
        screen = savedInstanceState?.getString("screen") ?: intent.getStringExtra("screen") ?: "home"
        val app = applicationContext
        fileWork.launch { Replacer.recover(app); Replacer.purge(app) }
        if (Settings(this).setupDone) {
            Scheduler.scheduleEvening(this)
            ChargeWorker.schedule(this)
        }

        setContent {
            ArchivistTheme {
                var setup by remember { mutableStateOf(!Settings(app).setupDone) }
                val go = { to: String -> screen = to }
                BackHandler(enabled = !setup && screen != "home") {
                    screen = Place.of(screen).screens[0].takeIf { it != screen } ?: "home"
                }
                // Pages further inside a place have their own way back, so header and dock make room.
                val inside = Place.inside(screen)
                val header = rememberHeaderScroll()
                LaunchedEffect(screen) { header.show() }
                val dock = !setup && !inside
                // The app's name belongs to the home screen only.
                val named = !setup && screen == "home"
                val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + if (named) HEADER else 0.dp
                val backdrop = rememberBackdrop()
                val page = MaterialTheme.colorScheme.background
                Surface(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalDockSpace provides if (dock) DOCK_SPACE + bottom else 0.dp, LocalTopSpace provides top) {
                        Column(
                            Modifier.fillMaxSize().backdrop(backdrop, page).padding(bottom = if (dock) 0.dp else bottom).imePadding()
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                                .padding(horizontal = 16.dp).nestedScroll(header),
                        ) {
                            if (setup) {
                                SettingsScreen(first = true) { setup = false; screen = "home" }
                            } else {
                                when (screen) {
                                    "settings" -> SettingsScreen(first = false) {}
                                    "queue", "tonight" -> Queue { screen = "home" }
                                    "library", "older" -> key(screen) { Library(screen == "older") { screen = "queue" } }
                                    "review", "history" -> {
                                        val title: @Composable () -> Unit = {
                                            Column {
                                                Title("Review")
                                                Halves("To check", "History", screen == "history") { screen = if (it) "history" else "review" }
                                                Spacer(Modifier.height(8.dp))
                                            }
                                        }
                                        if (screen == "history") History(title) else Review(title)
                                    }
                                    else -> Home(go)
                                }
                            }
                        }
                    }
                    Box { Header(header, name = named, backdrop = backdrop) }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        AnimatedVisibility(dock, enter = slideInVertically { it }, exit = slideOutVertically { it }) { Dock(screen, backdrop, go) }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("screen", screen)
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
            val watched = settings.folders
            Media.library(context).count {
                Rules.isWatched(it.folder, watched) && it.supported && store.byUri(it.uri) == null &&
                    Rules.isAboveThreshold(it.size, it.durationMs, it.width, it.height, 30f, settings.threshold)
            }
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(top = LocalTopSpace.current + 8.dp, bottom = LocalDockSpace.current), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Status()
        if (review.isNotEmpty()) {
            Button(onClick = { go("review") }, modifier = Modifier.fillMaxWidth()) {
                Text(if (review.size == 1) "Check 1 finished video" else "Check ${review.size} finished videos")
            }
        }
        val tonight = queue.count { !it.urgent && it.status != Status.PAUSED }
        Link("Queue", if (tonight == 0) "Nothing planned for tonight" else "$tonight tonight, from ${Settings(context).plugInTime}") { go("queue") }
        if (older > 0) Link("Older videos", "$older could be compressed") { go("older") }

        val kept = done.filter { it.backup != null }
        // Last night's result while it is news, otherwise everything so far.
        val settings = Settings(context)
        val lastNight = System.currentTimeMillis() - settings.nightAt < 24 * 3_600_000L
        val waiting = queue.filter { it.status != Status.PAUSED }
        val finished = review + done
        Panel {
            Column(Modifier.fillMaxWidth().dots().padding(16.dp)) {
                Text(if (lastNight) "Saved last night" else "Space freed", style = MaterialTheme.typography.titleMedium)
                Text(
                    size(if (lastNight) settings.nightSaved else done.filter { it.backup == null }.sumOf { it.size - it.outputSize }),
                    style = MaterialTheme.typography.displaySmall,
                )
                if (waiting.isNotEmpty()) {
                    val count = if (waiting.size == 1) "1 video waiting" else "${waiting.size} videos waiting"
                    // Guessed from what finished videos on this phone came down to; no guess before the first.
                    val share = finished.takeIf { it.isNotEmpty() }?.let { f -> f.sumOf { it.size - it.outputSize }.toDouble() / f.sumOf { it.size } }
                    Text(
                        count + (share?.let { ", about ${size((waiting.sumOf { it.size } * it).toLong())} to save" } ?: ""),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        if (kept.isNotEmpty()) {
            val until = kept.maxOf { it.replacedAt } + Settings(context).keepOriginalDays * 86_400_000L
            Text("${size(kept.sumOf { it.size })} more is freed when kept originals are deleted, by ${DateFormat.getDateInstance().format(Date(until))}.")
            if (StatFs(context.filesDir.path).availableBytes < 5_000_000_000) {
                OutlinedButton(onClick = { confirmPurge = true }) { Text("Storage is low. Delete kept originals now") }
            }
        }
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

/** A row that opens another page. */
@Composable
private fun Link(title: String, text: String, open: () -> Unit) {
    Panel(onClick = open) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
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
    Panel {
        // The waves run while something is being compressed.
        if (active != null) {
            Box(Modifier.fillMaxWidth().height(112.dp), contentAlignment = Alignment.Center) {
                WorkingField(Modifier.matchParentSize())
                WorkingDots()
            }
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (active != null) {
                Text((if (Encoder.hot) "Cooling down, " else "Compressing: ") + active.describe(now), style = MaterialTheme.typography.titleMedium)
                Text(active.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LinearProgressIndicator(progress = { active.done }, modifier = Modifier.fillMaxWidth())
            } else {
                val title = when {
                    waiting.any { it.urgent } -> "Starting…"
                    waiting.isNotEmpty() -> "Waiting until the phone is charging and left alone"
                    else -> "Nothing is being compressed"
                }
                Text(title, style = MaterialTheme.typography.titleMedium)
                Settings(context).lastResult?.let { Text("Last: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

@Composable
private fun History(title: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val all = items(Status.DONE, Status.RESTORED, Status.REJECTED, Status.SKIPPED).reversed()
    val write = rememberWriteRequest()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = LocalTopSpace.current, bottom = LocalDockSpace.current)) {
            item {
                title()
                if (all.isEmpty()) Text("Nothing here yet.")
            }
            items(all, key = { it.id }) { item ->
                val text = when (item.status) {
                    Status.DONE -> "Replaced, ${size(item.size)} → ${size(item.outputSize)}"
                    Status.RESTORED -> "Original restored"
                    Status.REJECTED -> "You kept the original"
                    else -> item.note ?: "Skipped"
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(item.name)
                        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                        if (item.status == Status.DONE && item.backup != null) {
                            TextButton(onClick = {
                                write(listOf(item)) { fileWork.launch { runCatching { Replacer.restore(context, item) } } }
                            }) { Text("Restore") }
                        }
                }
            }
        }
}
