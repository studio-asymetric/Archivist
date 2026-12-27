package app.archivist

import androidx.compose.runtime.getValue
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.produceState
import android.media.MediaMetadataRetriever
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import android.net.Uri
import android.view.LayoutInflater
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs

@Composable
fun Review(title: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = Store.get(context)
    val review = items(Status.REVIEW)
    val interrupted = items(Status.REPLACING)
    // What the user ticked or unticked. Anything untouched is ticked when its new copy is smaller.
    var choice by remember { mutableStateOf(mapOf<Long, Boolean>()) }
    fun suspect(item: Item) = item.output?.let { Encoder.suspectMark(File(it)).exists() } == true
    fun ticked(item: Item) = choice[item.id] ?: (item.outputSize < item.size && !suspect(item))
    var comparing by remember { mutableStateOf<Item?>(null) }
    var working by remember { mutableStateOf(false) }
    val write = rememberWriteRequest()

    // The original stays; the smaller copy is thrown away.
    fun keep(items: List<Item>) {
        items.forEach { item ->
            item.output?.let { File(it).delete() }
            store.save(item.copy(status = Status.REJECTED, output = null))
        }
        choice = choice - items.map { it.id }.toSet()
    }

    fun redo(item: Item) {
        val better = NightWorker.specFor(context, item).better()
        item.output?.let { File(it).delete() }
        store.save(item.copy(status = Status.PLANNED, output = null, spec = better.encode(), urgent = false, note = null))
        Scheduler.startNight(context)
        choice = choice - item.id
    }

    comparing?.let {
        FullPage({ comparing = null }) { Compare(it) { comparing = null } }
    }
    val chosen = review.filter { ticked(it) }
    val kept = review.filterNot { ticked(it) }

    /** One press does everything that was picked above. */
    fun apply() {
        if (chosen.isEmpty()) {
            keep(kept)
            return
        }
        val others = kept
        write(chosen) { allowed ->
            working = true
            keep(others)
            fileWork.launch {
                allowed.forEach { item ->
                    runCatching { Replacer.replace(context, item) }
                        .onFailure {
                            Report.error(context, "Could not replace", it)
                            // One left half done keeps its own record, or its kept original would be forgotten.
                            if (store.byId(item.id)?.status == Status.REVIEW) store.save(item.copy(note = "Nothing was changed: ${it.message}"))
                        }
                }
                working = false
            }
        }
    }

    Column(Modifier.padding(bottom = LocalDockSpace.current)) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = LocalTopSpace.current), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item("title") {
                Column {
                    title()
                    if (review.isEmpty() && interrupted.isEmpty()) {
                        val go = LocalGo.current
                        val past = items(Status.DONE, Status.REJECTED, Status.RESTORED)
                        Text(if (past.isEmpty()) "Nothing to check." else "All checked.")
                        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { go("library") }) { Text("Pick more videos") }
                            if (past.isNotEmpty()) TextButton(onClick = { go("history") }) { Text("See history") }
                        }
                    }
                    if (review.isNotEmpty()) {
                        Text("The smaller one is already picked. Nothing happens until you press the button below.")
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${review.size} to check, ${size(chosen.sumOf { it.size - it.outputSize })} to gain",
                                Modifier.weight(1f).padding(vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (kept.isNotEmpty()) TextButton(onClick = { choice = review.associate { it.id to true } }) { Text("Smaller for all") }
                        }
                    }
                    if (interrupted.isNotEmpty() && !working) {
                        Button(onClick = { write(interrupted) { fileWork.launch { Replacer.recover(context) } } }) { Text("Repair") }
                    }
                }
            }
            items(review, key = { it.id }) { item ->
                Panel(Modifier.animateItem()) {
                    Column {
                        Box(Modifier.fillMaxWidth().height(240.dp).clickable(onClickLabel = "Compare the two") { comparing = item }) {
                            Thumbnail(item.uri, Modifier.fillMaxSize())
                            Text(
                                "Compare",
                                Modifier.align(Alignment.BottomEnd).padding(10.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape)
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                color = Color.White, style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column {
                                Text(item.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (suspect(item)) Text(
                                    "Check this one: a moment in it does not look like the original.",
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                                )
                                val saving = 100 - item.outputSize * 100 / item.size
                                Text(
                                    "${size(item.size)} → ${size(item.outputSize)} · $saving % smaller",
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Resized(item)
                                item.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                            }
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                SegmentedButton(
                                    selected = !ticked(item), shape = SegmentedButtonDefaults.itemShape(0, 2),
                                    onClick = { choice = choice + (item.id to false) },
                                ) { Text("Original") }
                                SegmentedButton(
                                    selected = ticked(item), shape = SegmentedButtonDefaults.itemShape(1, 2),
                                    onClick = { choice = choice + (item.id to true) },
                                ) { Text("Smaller one") }
                            }
                            TextButton(onClick = { redo(item) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                                Text("Looks worse? Redo tonight")
                            }
                        }
                    }
                }
            }
        }
        if (review.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                if (kept.isNotEmpty()) Text(
                    "Smaller copies you don't pick are thrown away.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(enabled = !working, modifier = Modifier.fillMaxWidth(), onClick = ::apply) {
                    val originals = { n: Int -> if (n == 1) "1 original" else "$n originals" }
                    Text(
                        when {
                            working -> "Replacing…"
                            chosen.isEmpty() -> "Keep ${originals(kept.size)}"
                            kept.isEmpty() -> "Replace ${originals(chosen.size)}"
                            else -> "Replace ${chosen.size}, keep ${kept.size}"
                        },
                    )
                }
            }
        }
    }
}

/** Says so when the smaller one also has fewer pixels. Read from the files themselves. */
@Composable
private fun Resized(item: Item) {
    val after by produceState(0, item.output) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                MediaMetadataRetriever().use {
                    it.setDataSource(item.output)
                    fun read(key: Int) = it.extractMetadata(key)!!.toInt()
                    minOf(read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
                }
            }.getOrDefault(0)
        }
    }
    val before = minOf(item.width, item.height)
    if (after > 0 && before - after > 2) Text("Resolution ${before}p → ${after}p", style = MaterialTheme.typography.bodyMedium)
}

/** Both versions play in step, on top of each other. Hold to see the original, pinch to zoom. */
/** How long a finger rests on a video before it counts as holding. */
const val HOLD_MS = 130L

@Composable
private fun Compare(item: Item, close: () -> Unit) {
    val context = LocalContext.current
    val players = remember(item.id) {
        listOf(item.uri, Uri.fromFile(File(item.output!!))).mapIndexed { i, uri ->
            ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(uri))
                repeatMode = ExoPlayer.REPEAT_MODE_ONE
                if (i == 1) volume = 0f
                prepare()
                playWhenReady = true
            }
        }
    }
    DisposableEffect(players) { onDispose { players.forEach { it.release() } } }
    LaunchedEffect(players) {
        while (true) {
            delay(500)
            if (abs(players[1].currentPosition - players[0].currentPosition) > 80) players[1].seekTo(players[0].currentPosition)
        }
    }
    var original by remember { mutableStateOf(false) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var moved by remember { mutableStateOf(Offset.Zero) }
    var playing by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    fun play() {
        playing = !playing
        players.forEach { it.playWhenReady = playing }
    }
    Column(Modifier.fillMaxSize().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title(if (original) "Original" else "Compressed", close)
        VideoFacts(item.uri, listOfNotNull(item.output?.let(::File)), item.durationMs, item.size, item.outputSize, original)
        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds(),
        ) {
            players.forEachIndexed { i, player ->
                AndroidView(
                    factory = { (LayoutInflater.from(it).inflate(R.layout.player, null) as PlayerView).apply { this.player = player } },
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer(scaleX = zoom, scaleY = zoom, translationX = moved.x, translationY = moved.y)
                        .alpha(if (i == 1 && original) 0f else 1f),
                )
            }
            // Fingers on the picture: two zoom, one moves it when zoomed. Only holding still
            // shows the original, so that pinching does not flip between the two.
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (zoom > 1f) { zoom = 1f; moved = Offset.Zero } else zoom = 3f
                            },
                            // A tap pauses at once. A finger that stays shows the original, after
                            // just long enough for a second finger to have made it a pinch.
                            onPress = {
                                val hold = scope.launch { delay(HOLD_MS); original = true }
                                val lifted = tryAwaitRelease()
                                hold.cancel()
                                if (lifted && !original) play()
                                original = false
                            },
                        )
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, change, _ ->
                            zoom = (zoom * change).coerceIn(1f, 8f)
                            val x = size.width * (zoom - 1) / 2
                            val y = size.height * (zoom - 1) / 2
                            moved = Offset((moved.x + pan.x).coerceIn(-x, x), (moved.y + pan.y).coerceIn(-y, y))
                        }
                    },
            )
            PlayMark(playing, Modifier.align(Alignment.Center))
        }
        Timeline(
            item.uri, item.durationMs, playing, { players[0].currentPosition },
            { at -> players.forEach { it.seekTo(at) } }, ::play,
            sliding = { on -> players.forEach { it.setScrubbingModeEnabled(on) } },
        )
        Text("Hold to see the original. Pinch or tap twice to zoom.", style = MaterialTheme.typography.bodySmall)
    }
}
