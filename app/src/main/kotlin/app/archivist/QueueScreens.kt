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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
fun Tonight() {
    val context = LocalContext.current
    val store = Store.get(context)
    val planned = items(Status.PLANNED, Status.ENCODING).filter { !it.urgent }
    var quality by remember { mutableStateOf<Quality?>(Settings(context).quality) }
    Column {
        Title("Tonight")
        Text("Starts when the phone is charging and left alone.")
        Heading("Quality for tonight")
        Chips(Quality.entries.map { it to it.label }, quality) { q ->
            quality = q
            val settings = Settings(context)
            planned.filter { it.status == Status.PLANNED }.forEach {
                val spec = settings.spec(settings.softwareAtNight).copy(crf = q.crf, hardwareBitrate = q.bitrateAt1080p60)
                store.save(it.copy(spec = spec.encode()))
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(planned, key = { it.id }) { item ->
                ListItem(
                    headlineContent = { Text(item.name) },
                    supportingContent = { Text(size(item.size)) },
                    trailingContent = {
                        TextButton(onClick = { store.save(item.copy(status = Status.SKIPPED, note = "You removed it")) }) { Text("Remove") }
                    },
                )
            }
        }
        Button(
            enabled = planned.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                Scheduler.startNight(context)
                Notifications.cancelEvening(context)
                Toast.makeText(context, "Will start once charging and idle", Toast.LENGTH_LONG).show()
            },
        ) { Text("Compress these tonight") }
        TextButton(onClick = { Scheduler.stopNight(context); Notifications.cancelEvening(context) }) { Text("Not tonight") }
    }
}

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

@Composable
fun Queue() {
    val context = LocalContext.current
    val store = Store.get(context)
    val queue = items(Status.PLANNED, Status.ENCODING, Status.PAUSED)
    val running by NightWorker.running.collectAsState()
    val check = rememberBatteryCheck()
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
        Title("Queue")
        if (queue.isEmpty()) Text("Nothing is waiting. Pick videos in the Library.")
        LazyColumn(Modifier.weight(1f)) {
            items(queue.size, key = { queue[it].id }) { index ->
                val item = queue[index]
                val active = running?.takeIf { it.id == item.id }
                Column(Modifier.padding(vertical = 8.dp)) {
                    Text(item.name, style = MaterialTheme.typography.titleSmall)
                    val state = when {
                        item.status == Status.PAUSED -> "Paused"
                        active != null -> "Compressing, ${(active.done * 100).toInt()} %" + finish(active, now)
                        item.urgent -> "Now"
                        else -> "Tonight"
                    }
                    Text("$state · ${size(item.size)}")
                    active?.let { LinearProgressIndicator(progress = { it.done }, modifier = Modifier.fillMaxWidth()) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = index > 0, onClick = { swap(item, queue[index - 1]) }) { Text("Up") }
                        TextButton(enabled = index < queue.size - 1, onClick = { swap(item, queue[index + 1]) }) { Text("Down") }
                        TextButton(onClick = {
                            val paused = item.status == Status.PAUSED
                            store.save(item.copy(status = if (paused) Status.PLANNED else Status.PAUSED))
                            if (paused) { if (item.urgent) Scheduler.startNow(context) else Scheduler.startNight(context) }
                        }) { Text(if (item.status == Status.PAUSED) "Resume" else "Pause") }
                        TextButton(onClick = { store.save(item.copy(status = Status.SKIPPED, note = "You removed it")) }) { Text("Remove") }
                        if (!item.urgent) {
                            TextButton(onClick = {
                                check { store.save(item.copy(urgent = true, status = Status.PLANNED)); Scheduler.startNow(context) }
                            }) { Text("Now") }
                        }
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

private fun finish(running: Running, now: Long): String {
    if (running.done < 0.03f) return ""
    val end = now + ((now - running.since) * (1 - running.done) / running.done).toLong()
    return ", done around ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(end))}"
}

private enum class Sort(val label: String) { RATE("Size per second (bitrate)"), SIZE("File size"), DATE("Date") }

@Composable
fun Library(worthwhileOnly: Boolean, queued: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val store = Store.get(context)
    val version by store.changes.collectAsState()
    val scope = rememberCoroutineScope()
    val check = rememberBatteryCheck()
    var all by remember { mutableStateOf<List<Video>?>(null) }
    var sort by remember { mutableStateOf(Sort.RATE) }
    var minimum by remember { mutableFloatStateOf(if (worthwhileOnly) settings.threshold / 2_000_000f else 0f) }
    var folder by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf(setOf<android.net.Uri>()) }
    val predictions = remember { mutableStateMapOf<android.net.Uri, String>() }
    var predicting by remember { mutableStateOf(false) }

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

    fun add(urgent: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) { Media.enqueue(context, selected, urgent) }
            chosen = emptySet()
            queued()
        }
    }

    Column {
        Title(if (worthwhileOnly) "Older videos" else "Library")
        Chips(Sort.entries.map { it to it.label }, sort) { sort = it }
        Chips(listOf("" to "All folders") + all.orEmpty().map { it.folder }.distinct().sorted().map { it to it.trimEnd('/') }, folder) { folder = it }
        Text(if (minimum < 1) "Any bitrate" else "At least ${minimum.toInt()} Mbit/s")
        Slider(minimum, { minimum = it }, valueRange = 0f..80f)
        TextButton(onClick = { chosen = if (selected.isEmpty()) shown.map { it.uri }.toSet() else emptySet() }) {
            Text(if (selected.isEmpty()) "Select all ${shown.size}" else "Clear selection")
        }
        if (all == null) Text("Looking…")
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
                                "${size(video.size)} · ${video.durationMs / 60_000}:%02d · %.1f MB per second".format(
                                    video.durationMs / 1000 % 60, video.bitrate / 8e6,
                                ),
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
            TextButton(
                enabled = !predicting,
                onClick = {
                    predicting = true
                    scope.launch {
                        for (video in selected) {
                            predictions[video.uri] = "measuring…"
                            predictions[video.uri] = predictText(context, video)
                        }
                        predicting = false
                    }
                },
            ) { Text("Predict size (${selected.size})") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { check { add(true) } }) { Text("Compress now (${selected.size})") }
                OutlinedButton(onClick = { add(false) }) { Text("Tonight") }
            }
        }
    }
}

private suspend fun predictText(context: android.content.Context, video: Video): String = runCatching {
    val settings = Settings(context)
    val item = Item(
        uri = video.uri, name = video.name, size = video.size, modified = video.modified,
        durationMs = video.durationMs, width = video.width, height = video.height, fps = 30f,
    )
    val range = Predictor.predict(context, item, settings.spec(settings.softwareAtNight))
    val format = { bytes: Long -> android.text.format.Formatter.formatShortFileSize(context, bytes) }
    if (!Rules.savesEnough(video.size, (range.first + range.last) / 2)) {
        "little to gain, better skip it"
    } else {
        "expected ${format(range.first)} to ${format(range.last)}"
    }
}.getOrElse { "could not predict" }
