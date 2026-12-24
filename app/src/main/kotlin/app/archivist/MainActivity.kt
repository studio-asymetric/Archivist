package app.archivist

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Size
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalTime

/** Replacing must finish even if the screen is closed. */
private val fileWork = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

class MainActivity : ComponentActivity() {
    private var screen by mutableStateOf("home")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        screen = intent.getStringExtra("screen") ?: "home"
        val app = applicationContext
        fileWork.launch { Replacer.recover(app); Replacer.purge(app) }
        if (Settings(this).setupDone) Scheduler.scheduleEvening(this)

        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                        var setup by remember { mutableStateOf(!Settings(app).setupDone) }
                        BackHandler(enabled = screen != "home") { screen = "home" }
                        when {
                            setup -> Setup { setup = false; screen = "home" }
                            screen == "tonight" -> Tonight()
                            screen == "review" -> Review()
                            screen == "history" -> History()
                            else -> Home(go = { screen = it }, openSetup = { setup = true })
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
private fun items(vararg status: Status): List<Item> {
    val context = LocalContext.current
    val store = Store.get(context)
    val version by store.changes.collectAsState()
    // The night worker runs in the same process, so this also updates while it works.
    return remember(version) { store.get(*status) }
}

@Composable
private fun size(bytes: Long) = Formatter.formatShortFileSize(LocalContext.current, bytes)

@Composable
private fun Title(text: String) =
    Text(text, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(vertical = 16.dp))

@Composable
private fun Setup(done: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    var readable by remember { mutableStateOf(Media.canRead(context)) }
    var folders by remember { mutableStateOf(settings.folders) }
    var quality by remember { mutableStateOf(settings.quality) }
    var plugIn by remember { mutableStateOf(settings.plugInTime) }
    var wake by remember { mutableStateOf(settings.wakeTime) }
    var keep by remember { mutableIntStateOf(settings.keepOriginalDays) }
    var ignoredMeansYes by remember { mutableStateOf(settings.compressIfIgnored) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        readable = Media.canRead(context)
    }
    val available = remember(readable) { if (readable) Media.folders(context) else emptyList() }

    fun time(t: LocalTime, set: (LocalTime) -> Unit) {
        android.app.TimePickerDialog(context, { _, h, m -> set(LocalTime.of(h, m)) }, t.hour, t.minute, true).show()
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item { Title("Set up Archivist") }
        item { Text("Videos are compressed on this phone while it charges. Nothing is replaced until you say so.") }
        if (!readable || !Media.canReadLocation(context)) {
            item { Button(onClick = { ask.launch(Media.permissions()) }) { Text("Allow access to videos") } }
        }
        item { Text("Folders to watch", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp)) }
        if (readable && available.isEmpty()) item { Text("No videos found on this phone yet.") }
        items(available) { folder ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(folder in folders, { on -> folders = if (on) folders + folder else folders - folder })
                Text(folder.trimEnd('/'))
            }
        }
        item { Text("Quality", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp)) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Quality.entries.forEach { q -> FilterChip(q == quality, { quality = q }, { Text(q.label) }) }
            }
        }
        item { TextButton(onClick = { time(plugIn) { plugIn = it } }) { Text("I usually plug in at $plugIn") } }
        item { TextButton(onClick = { time(wake) { wake = it } }) { Text("I wake up at $wake") } }
        item {
            Column {
                Text("Keep originals for $keep days")
                Slider(keep.toFloat(), { keep = it.toInt() }, valueRange = 0f..30f)
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(ignoredMeansYes, { ignoredMeansYes = it })
                Spacer(Modifier.width(12.dp))
                Text("If I ignore the evening notification, compress anyway")
            }
        }
        item { PhoneSettings() }
        item {
            Button(
                enabled = readable && folders.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                onClick = {
                    settings.folders = folders
                    settings.quality = quality
                    settings.plugInTime = plugIn
                    settings.wakeTime = wake
                    settings.keepOriginalDays = keep
                    settings.compressIfIgnored = ignoredMeansYes
                    if (!settings.setupDone) settings.since = System.currentTimeMillis() / 1000
                    settings.setupDone = true
                    Scheduler.scheduleEvening(context)
                    done()
                },
            ) { Text("Save") }
        }
    }
}

@Composable
private fun PhoneSettings() {
    val context = LocalContext.current
    fun open(action: String) {
        runCatching { context.startActivity(Intent(action, Uri.parse("package:${context.packageName}"))) }
            .onFailure { Toast.makeText(context, "Not available on this phone", Toast.LENGTH_SHORT).show() }
    }
    Column {
        if (!context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)) {
            OutlinedButton(onClick = { open(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) }) {
                Text("Let it work all night")
            }
        }
        if (Build.VERSION.SDK_INT >= 31 && !MediaStore.canManageMedia(context)) {
            OutlinedButton(onClick = { open(android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA) }) {
                Text("Skip Android's pop-up when replacing (optional)")
            }
        }
    }
}

@Composable
private fun Home(go: (String) -> Unit, openSetup: () -> Unit) {
    val context = LocalContext.current
    val planned = items(Status.PLANNED, Status.ENCODING)
    val review = items(Status.REVIEW, Status.REPLACING)
    val done = items(Status.DONE)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    fun scan(since: Long?) {
        busy = true
        scope.launch {
            withContext(Dispatchers.IO) { if (since == null) Media.scan(context) else Media.scan(context, since) }
            busy = false
        }
    }
    LaunchedEffect(Unit) { scan(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("Archivist")
        Text("Saved so far: ${size(done.sumOf { it.size - it.outputSize })}")
        val kept = done.filter { it.backup != null }.sumOf { it.size }
        if (kept > 0) Text("${size(kept)} is still held by kept originals.")
        Button(onClick = { go("review") }, enabled = review.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text("Review compressed videos (${review.size})")
        }
        OutlinedButton(onClick = { go("tonight") }, modifier = Modifier.fillMaxWidth()) {
            Text("Waiting for tonight: ${planned.size}")
        }
        OutlinedButton(onClick = { go("history") }, modifier = Modifier.fillMaxWidth()) { Text("History and restore") }
        TextButton(onClick = { scan(0) }, enabled = !busy) { Text(if (busy) "Looking…" else "Also include my older videos") }
        TextButton(onClick = openSetup) { Text("Settings") }
        PhoneSettings()
    }
}

@Composable
private fun Tonight() {
    val context = LocalContext.current
    val store = Store.get(context)
    val planned = items(Status.PLANNED, Status.ENCODING)
    Column {
        Title("Tonight")
        Text("Starts when the phone is charging and left alone.")
        LazyColumn(Modifier.weight(1f)) {
            items(planned, key = { it.id }) { item ->
                ListItem(
                    headlineContent = { Text(item.name) },
                    supportingContent = { Text(size(item.size)) },
                    trailingContent = {
                        TextButton(
                            enabled = item.status == Status.PLANNED,
                            onClick = { store.save(item.copy(status = Status.SKIPPED, note = "You removed it")) },
                        ) { Text("Remove") }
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

/** Asks Android once for permission to change these videos, then runs [block]. A refusal changes nothing. */
@Composable
private fun rememberWriteRequest(): (List<Item>, (List<Item>) -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode == Activity.RESULT_OK) pending?.invoke()
        pending = null
    }
    return { items, block ->
        val present = items.filter { Media.stat(context, it.uri) != null }
        items.filter { it !in present }.forEach {
            Store.get(context).save(it.copy(status = Status.SKIPPED, note = "The original no longer exists"))
        }
        if (present.isNotEmpty()) {
            pending = { block(present) }
            val request = MediaStore.createWriteRequest(context.contentResolver, present.map { it.uri })
            launcher.launch(IntentSenderRequest.Builder(request.intentSender).build())
        }
    }
}

@Composable
private fun Review() {
    val context = LocalContext.current.applicationContext
    val store = Store.get(context)
    val review = items(Status.REVIEW)
    val interrupted = items(Status.REPLACING)
    var yes by remember { mutableStateOf(setOf<Long>()) }
    var comparing by remember { mutableStateOf<Item?>(null) }
    var working by remember { mutableStateOf(false) }
    val write = rememberWriteRequest()

    comparing?.let {
        Compare(it) { comparing = null }
        return
    }
    Column {
        Title("Review")
        if (review.isEmpty() && interrupted.isEmpty()) Text("Nothing to check.")
        if (interrupted.isNotEmpty() && !working) {
            Button(onClick = { write(interrupted) { fileWork.launch { Replacer.recover(context) } } }) { Text("Repair") }
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(review, key = { it.id }) { item ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Thumbnail(item.uri)
                        Text(item.name, style = MaterialTheme.typography.titleMedium)
                        val saving = 100 - item.outputSize * 100 / item.size
                        Text("${size(item.size)} → ${size(item.outputSize)} ($saving % smaller)")
                        item.note?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { comparing = item }) { Text("Compare") }
                            FilterChip(item.id in yes, { yes = if (item.id in yes) yes - item.id else yes + item.id }, { Text("Yes, replace") })
                            TextButton(onClick = {
                                item.output?.let { File(it).delete() }
                                store.save(item.copy(status = Status.REJECTED, output = null))
                                yes = yes - item.id
                            }) { Text("No") }
                        }
                    }
                }
            }
        }
        if (review.isNotEmpty()) {
            TextButton(onClick = { yes = review.map { it.id }.toSet() }) { Text("Select all") }
            val chosen = review.filter { it.id in yes }
            Button(
                enabled = chosen.isNotEmpty() && !working,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    write(chosen) { allowed ->
                        working = true
                        fileWork.launch {
                            allowed.forEach { item ->
                                runCatching { Replacer.replace(context, item) }
                                    .onFailure { store.save(item.copy(note = "Nothing was changed: ${it.message}")) }
                            }
                            working = false
                        }
                    }
                },
            ) { Text(if (working) "Replacing…" else "Replace ${chosen.size}") }
        }
    }
}

@Composable
private fun Thumbnail(uri: Uri) {
    val context = LocalContext.current
    val image by produceState<Bitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(uri, Size(640, 360), null) }.getOrNull()
        }
    }
    image?.let {
        Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().height(160.dp), contentScale = ContentScale.Crop)
    }
}

/** Old above, new below, playing together. */
@Composable
private fun Compare(item: Item, close: () -> Unit) {
    val context = LocalContext.current
    val players = remember(item.id) {
        listOf(item.uri, Uri.fromFile(File(item.output!!))).mapIndexed { i, uri ->
            ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(uri))
                repeatMode = ExoPlayer.REPEAT_MODE_ONE
                if (i == 0) volume = 0f
                prepare()
                playWhenReady = true
            }
        }
    }
    DisposableEffect(players) { onDispose { players.forEach { it.release() } } }
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize()) {
        listOf("Original" to size(item.size), "Compressed" to size(item.outputSize)).forEachIndexed { i, (label, bytes) ->
            Text("$label, $bytes")
            AndroidView(
                factory = { PlayerView(it).apply { player = players[i]; useController = false } },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { players.forEach { it.playWhenReady = !it.playWhenReady } }) { Text("Play / pause") }
            OutlinedButton(onClick = { players.forEach { it.seekTo(0) } }) { Text("From start") }
            TextButton(onClick = close) { Text("Back") }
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
