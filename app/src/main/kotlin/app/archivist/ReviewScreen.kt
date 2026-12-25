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
    fun ticked(item: Item) = choice[item.id] ?: (item.outputSize < item.size)
    var comparing by remember { mutableStateOf<Item?>(null) }
    var working by remember { mutableStateOf(false) }
    val write = rememberWriteRequest()

    var dropping by remember { mutableStateOf(listOf<Item>()) }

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
    if (dropping.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { dropping = listOf() },
            title = { Text(if (dropping.size == 1) "Keep the original?" else "Keep ${dropping.size} originals?") },
            text = { Text("The smaller copies are thrown away. Your videos stay as they are.") },
            confirmButton = { TextButton(onClick = { keep(dropping); dropping = listOf() }) { Text("Keep") } },
            dismissButton = { TextButton(onClick = { dropping = listOf() }) { Text("Cancel") } },
        )
    }
    val chosen = review.filter { ticked(it) }
    Column(Modifier.padding(bottom = LocalDockSpace.current)) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = LocalTopSpace.current), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item("title") {
                Column {
                    title()
                    if (review.isEmpty() && interrupted.isEmpty()) Text("Nothing to check.")
                    if (review.isNotEmpty()) {
                        Text("Tap a video to compare. Tick the ones to replace.")
                        val saved = review.sumOf { it.size - it.outputSize }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${review.size} to check, ${size(saved)} to gain",
                                Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            val all = chosen.size == review.size
                            TextButton(onClick = { choice = review.associate { it.id to !all } }) {
                                Text(if (all) "Select none" else "Select all")
                            }
                        }
                    }
                    if (interrupted.isNotEmpty() && !working) {
                        Button(onClick = { write(interrupted) { fileWork.launch { Replacer.recover(context) } } }) { Text("Repair") }
                    }
                }
            }
            items(review, key = { it.id }) { item ->
                Panel(Modifier.animateItem(), onClick = { comparing = item }) {
                    Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Thumbnail(item.uri, Modifier.size(72.dp).clip(RoundedCornerShape(6.dp)))
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${size(item.size)} → ${size(item.outputSize)}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            val saving = 100 - item.outputSize * 100 / item.size
                            Text("$saving % smaller", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                            item.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        }
                        Box {
                            var menu by remember { mutableStateOf(false) }
                            IconButton(onClick = { menu = true }) { Icon(painterResource(R.drawable.ic_more), "More") }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem({ Text("Compare the two") }, { menu = false; comparing = item })
                                DropdownMenuItem({ Text("Keep the original") }, { menu = false; dropping = listOf(item) })
                                DropdownMenuItem({ Text("Looks worse? Redo tonight") }, { menu = false; redo(item) })
                            }
                        }
                        Checkbox(ticked(item), { choice = choice + (item.id to it) })
                    }
                }
            }
        }
        if (review.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = chosen.isNotEmpty() && !working, onClick = { dropping = chosen }) { Text("Keep originals") }
                Button(
                    enabled = chosen.isNotEmpty() && !working,
                    modifier = Modifier.weight(1f),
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
                            chosen.isEmpty() -> "Replace"
                            chosen.size == 1 -> "Replace 1 original"
                            else -> "Replace ${chosen.size} originals"
                        },
                    )
                }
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
