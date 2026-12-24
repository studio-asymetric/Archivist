package app.archivist

import android.os.BatteryManager
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs [start] directly, or after a warning when the battery is under 30 %. */
@Composable
fun rememberBatteryCheck(): (() -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    pending?.let { start ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Battery is low") },
            text = { Text("Compressing uses a lot of power. Plug in first, or start anyway.") },
            confirmButton = { TextButton(onClick = { pending = null; start() }) { Text("Start anyway") } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } },
        )
    }
    return { start ->
        val battery = context.getSystemService(BatteryManager::class.java)
        val low = !battery.isCharging && battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) < 30
        if (low) pending = start else start()
    }
}

/** Everything that waits, in order, with what tonight will do. */
@Composable
fun Queue(back: () -> Unit) {
    val context = LocalContext.current
    val store = Store.get(context)
    val settings = remember { Settings(context) }
    val queue = items(Status.PLANNED, Status.ENCODING, Status.PAUSED)
    val tonight = queue.filter { !it.urgent && it.status == Status.PLANNED }
    val running by NightWorker.running.collectAsState()
    val check = rememberBatteryCheck()
    var effort by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    fun swap(a: Item, b: Item) {
        store.save(a.copy(position = b.position))
        store.save(b.copy(position = a.position))
    }
    Column {
        Title("Queue", back)
        if (queue.isEmpty()) {
            Text("Nothing is waiting. Pick videos under Videos.")
            settings.lastResult?.let { Text("Last: $it", Modifier.padding(top = 8.dp)) }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(queue.size, key = { queue[it].id }) { index ->
                val item = queue[index]
                val active = running?.takeIf { it.id == item.id }
                val state = when {
                    item.status == Status.PAUSED -> "Paused"
                    active != null -> "Compressing, ${active.describe(now)}"
                    item.urgent -> "Starting…"
                    else -> "Tonight, once charging and left alone"
                }
                ListItem(
                    leadingContent = { Thumbnail(item.uri, Modifier.size(56.dp)) },
                    headlineContent = { Text(item.name) },
                    supportingContent = {
                        Column {
                            Text("$state · ${size(item.size)}")
                            active?.let { LinearProgressIndicator(progress = { it.done }, modifier = Modifier.fillMaxWidth()) }
                        }
                    },
                    trailingContent = {
                        val paused = item.status == Status.PAUSED
                        More(
                            listOfNotNull(
                                ("Compress now" to {
                                    check { store.save(item.copy(urgent = true, status = Status.PLANNED)); Scheduler.startNow(context) }
                                }).takeIf { !item.urgent },
                                (if (paused) "Resume" else "Pause") to {
                                    store.save(item.copy(status = if (paused) Status.PLANNED else Status.PAUSED))
                                    if (paused) { if (item.urgent) Scheduler.startNow(context) else Scheduler.startNight(context) }
                                },
                                ("Move up" to { swap(item, queue[index - 1]) }).takeIf { index > 0 },
                                ("Move down" to { swap(item, queue[index + 1]) }).takeIf { index < queue.size - 1 },
                                "Remove" to { store.save(item.copy(status = Status.SKIPPED, note = "You removed it")) },
                            ),
                        )
                    },
                )
            }
        }
        if (tonight.isNotEmpty()) {
            Heading("Tonight")
            Text("Starts from ${settings.plugInTime}, when the phone is charging and left alone.")
            if (settings.softwareAtNight) {
                Chips(listOf<Pair<String?, String>>(null to "Usual effort") + NIGHT_EFFORTS.map { it to it }, effort) { picked ->
                    effort = picked
                    tonight.forEach {
                        val spec = picked?.let { e -> settings.spec(true).copy(effort = e, crf = Tuning.crf(e)) }
                        store.save(it.copy(spec = spec?.encode()))
                    }
                }
            }
            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    Scheduler.startNight(context)
                    Notifications.cancelEvening(context)
                    Toast.makeText(context, "Will start once charging and idle", Toast.LENGTH_LONG).show()
                }) { Text("Compress tonight") }
                TextButton(onClick = { Scheduler.stopNight(context); Notifications.cancelEvening(context) }) { Text("Not tonight") }
            }
        }
    }
}

private val NIGHT_EFFORTS = listOf("fast", "medium", "slow", "slower")

/** Three dots with less common actions behind them. */
@Composable
private fun More(actions: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(painterResource(R.drawable.ic_more), "More") }
        DropdownMenu(open, { open = false }) {
            actions.forEach { (label, run) -> DropdownMenuItem({ Text(label) }, { open = false; run() }) }
        }
    }
}

private enum class Sort(val label: String) { RATE("Size per second (bitrate)"), SIZE("File size"), DATE("Date") }

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun Library(startWithOlder: Boolean, queued: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val store = Store.get(context)
    val version by store.changes.collectAsState()
    val scope = rememberCoroutineScope()
    val check = rememberBatteryCheck()
    var all by remember { mutableStateOf<List<Video>?>(null) }
    var sort by remember { mutableStateOf(Sort.RATE) }
    var worthwhileOnly by remember { mutableStateOf(startWithOlder) }
    var filtering by remember { mutableStateOf(false) }
    var minimum by remember { mutableFloatStateOf(0f) }
    var folder by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf(setOf<android.net.Uri>()) }
    val predictions = remember { mutableStateMapOf<android.net.Uri, String>() }

    LaunchedEffect(Unit) { all = withContext(Dispatchers.IO) { Media.library(context) } }
    val known = remember(version) { store.get(*Status.entries.toTypedArray()).associateBy { it.uri } }
    val shown = all.orEmpty()
        .filter { folder == "" || it.folder == folder }
        .filter { it.bitrate >= minimum * 1_000_000 }
        .filter {
            !worthwhileOnly || (
                it.folder in settings.folders && it.uri !in known &&
                    Rules.isAboveThreshold(it.size, it.durationMs, it.width, it.height, 30f, settings.threshold)
                )
        }
        .sortedByDescending { if (sort == Sort.RATE) it.bitrate else if (sort == Sort.SIZE) it.size else it.created }
    val selected = shown.filter { it.uri in chosen && it.supported }
    // Picking a video checks it right away. Large selections wait for the button.
    var checkAll by remember { mutableStateOf(false) }
    val toCheck = selected.filter { predictions[it.uri] == null || predictions[it.uri] == CHECKING }
    LaunchedEffect(selected.map { it.uri }, checkAll) {
        if (toCheck.size > 5 && !checkAll) return@LaunchedEffect
        for (video in toCheck) {
            predictions[video.uri] = CHECKING
            predictions[video.uri] = predictText(context, video)
        }
        checkAll = false
    }

    fun add(urgent: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) { Media.enqueue(context, selected, urgent) }
            chosen = emptySet()
            queued()
        }
    }

    Column {
        Title("Videos")
        Halves("All", "Worth compressing", worthwhileOnly) { worthwhileOnly = it; chosen = emptySet() }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { chosen = if (selected.isEmpty()) shown.map { it.uri }.toSet() else emptySet() }) {
                Text(if (selected.isEmpty()) "Select all ${shown.size}" else "Clear selection")
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { filtering = true }) {
                Icon(painterResource(R.drawable.ic_filter), null, Modifier.padding(end = 8.dp))
                Text(if (folder == "" && minimum < 1) "Sort and filter" else "Filtered")
            }
        }
        if (filtering) {
            ModalBottomSheet(onDismissRequest = { filtering = false }) {
                Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                    Heading("Sort by")
                    Chips(Sort.entries.map { it to it.label }, sort) { sort = it }
                    Heading("Folder")
                    Chips(listOf("" to "All folders") + all.orEmpty().map { it.folder }.distinct().sorted().map { it to it.trimEnd('/') }, folder) { folder = it }
                    Heading(if (minimum < 1) "Any bitrate" else "At least ${minimum.toInt()} Mbit/s")
                    Slider(minimum, { minimum = it }, valueRange = 0f..80f)
                }
            }
        }
        if (all == null) {
            Text("Looking…")
        } else if (shown.isEmpty()) {
            Text(if (worthwhileOnly) "Nothing left to do here. Your watched folders have no large videos waiting." else "No videos found.")
        }
        LazyColumn(Modifier.weight(1f)) {
            items(shown, key = { it.uri.toString() }) { video ->
                val badge = when (known[video.uri]?.status) {
                    null -> null
                    Status.DONE -> "compressed"
                    Status.REVIEW -> "waiting for review"
                    Status.SKIPPED, Status.REJECTED, Status.RESTORED -> "skipped"
                    else -> "in the queue"
                }
                ListItem(
                    leadingContent = { Thumbnail(video.uri, Modifier.size(64.dp)) },
                    headlineContent = { Text(video.name) },
                    supportingContent = {
                        Text(
                            listOfNotNull(
                                "${size(video.size)} · ${video.durationMs / 60_000}:%02d".format(video.durationMs / 1000 % 60),
                                "HDR".takeIf { video.hdr },
                                badge,
                                predictions[video.uri],
                                "format not supported".takeIf { !video.supported },
                            ).joinToString(" · "),
                        )
                    },
                    trailingContent = {
                        Checkbox(video.uri in chosen, { on -> chosen = if (on) chosen + video.uri else chosen - video.uri }, enabled = video.supported)
                    },
                )
            }
        }
        if (selected.isNotEmpty()) {
            if (toCheck.size > 5 && !checkAll) {
                TextButton(onClick = { checkAll = true }) { Text("Check what ${toCheck.size} videos would save") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { check { add(true) } }) { Text("Compress now (${selected.size})") }
                OutlinedButton(onClick = { add(false) }) { Text("Tonight") }
            }
        }
    }
}

private const val CHECKING = "checking what it would save…"

private suspend fun predictText(context: android.content.Context, video: Video): String = try {
    val settings = Settings(context)
    val item = Item(
        uri = video.uri, name = video.name, size = video.size, modified = video.modified,
        durationMs = video.durationMs, width = video.width, height = video.height, fps = 30f,
    )
    val forecast = Predictor.predict(context, item, settings.spec(settings.softwareAtNight))
    forecast.describe { android.text.format.Formatter.formatShortFileSize(context, it) }
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    "could not be checked"
}
