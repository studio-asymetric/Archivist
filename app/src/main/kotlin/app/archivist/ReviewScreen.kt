package app.archivist

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import android.net.Uri
import android.view.LayoutInflater
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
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
    var yes by remember { mutableStateOf(setOf<Long>()) }
    var comparing by remember { mutableStateOf<Item?>(null) }
    var working by remember { mutableStateOf(false) }
    val write = rememberWriteRequest()

    comparing?.let {
        FullPage({ comparing = null }) { Compare(it) { comparing = null } }
    }
    Column(Modifier.padding(bottom = LocalDockSpace.current)) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = LocalTopSpace.current), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item("title") {
                Column {
                    title()
                    if (review.isEmpty() && interrupted.isEmpty()) Text("Nothing to check.")
                    if (review.isNotEmpty()) Text("Nothing is replaced until you press the button below.")
                    if (interrupted.isNotEmpty() && !working) {
                        Button(onClick = { write(interrupted) { fileWork.launch { Replacer.recover(context) } } }) { Text("Repair") }
                    }
                }
            }
            items(review, key = { it.id }) { item ->
                Panel(Modifier.animateItem()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Thumbnail(item.uri, Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(6.dp)))
                        // What it is and what it would save.
                        Column {
                            Text(item.name, style = MaterialTheme.typography.titleMedium)
                            val saving = 100 - item.outputSize * 100 / item.size
                            Text("${size(item.size)} → ${size(item.outputSize)} · $saving % smaller", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            item.note?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        }
                        // Looking comes first ...
                        OutlinedButton(onClick = { comparing = item }, modifier = Modifier.fillMaxWidth()) { Text("Compare the two") }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        // ... then the decision, side by side.
                        Text("Which one do you want to keep?", style = MaterialTheme.typography.labelLarge)
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            SegmentedButton(
                                selected = false, shape = SegmentedButtonDefaults.itemShape(0, 2),
                                onClick = {
                                    item.output?.let { File(it).delete() }
                                    store.save(item.copy(status = Status.REJECTED, output = null))
                                    yes = yes - item.id
                                },
                            ) { Text("Original") }
                            SegmentedButton(
                                selected = item.id in yes, shape = SegmentedButtonDefaults.itemShape(1, 2),
                                onClick = { yes = if (item.id in yes) yes - item.id else yes + item.id },
                            ) { Text("Smaller one") }
                        }
                        TextButton(
                            onClick = {
                                val better = NightWorker.specFor(context, item).better()
                                item.output?.let { File(it).delete() }
                                store.save(item.copy(status = Status.PLANNED, output = null, spec = better.encode(), urgent = false, note = null))
                                Scheduler.startNight(context)
                                yes = yes - item.id
                            },
                            modifier = Modifier.align(Alignment.CenterHorizontally),
                        ) { Text("Looks worse? Redo tonight in better quality") }
                    }
                }
            }
        }
        if (review.isNotEmpty()) {
            if (review.size > 1) TextButton(onClick = { yes = review.map { it.id }.toSet() }) { Text("Smaller one for all") }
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
                                    .onFailure {
                                        Report.error(context, "Could not replace", it)
                                        store.save(item.copy(note = "Nothing was changed: ${it.message}"))
                                    }
                            }
                            working = false
                        }
                    }
                },
            ) {
                Text(
                    when {
                        working -> "Replacing…"
                        chosen.size == 1 -> "Replace 1 original"
                        else -> "Replace ${chosen.size} originals"
                    },
                )
            }
        }
    }
}

/** Both versions play in step, on top of each other. Hold to see the original, pinch to zoom. */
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
    Column(Modifier.fillMaxSize()) {
        Text(
            if (original) "Original, ${size(item.size)}" else "Compressed, ${size(item.outputSize)}",
            style = MaterialTheme.typography.titleMedium,
        )
        Text("Hold to see the original. Pinch to zoom.")
        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds().pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    original = true
                    do {
                        val event = awaitPointerEvent()
                        val change = event.calculateZoom()
                        if (change != 1f) zoom = (zoom * change).coerceIn(1f, 8f)
                        moved = if (zoom > 1f) moved + event.calculatePan() else Offset.Zero
                    } while (event.changes.any { it.pressed })
                    original = false
                }
            },
        ) {
            players.forEachIndexed { i, player ->
                AndroidView(
                    factory = { (LayoutInflater.from(it).inflate(R.layout.player, null) as PlayerView).apply { this.player = player } },
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer(scaleX = zoom, scaleY = zoom, translationX = moved.x, translationY = moved.y)
                        .alpha(if (i == 1 && original) 0f else 1f),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { players.forEach { it.playWhenReady = !it.playWhenReady } }) { Text("Play / pause") }
            OutlinedButton(onClick = { players.forEach { it.seekTo(0) } }) { Text("From start") }
            TextButton(onClick = close) { Text("Back") }
        }
    }
}
