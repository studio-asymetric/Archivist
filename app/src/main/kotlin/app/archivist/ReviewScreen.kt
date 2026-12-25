package app.archivist

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs

@Composable
fun Review() {
    val context = LocalContext.current.applicationContext
    val store = Store.get(context)
    val review = items(Status.REVIEW)
    val interrupted = items(Status.REPLACING)
    var yes by remember { mutableStateOf(setOf<Long>()) }
    var comparing by remember { mutableStateOf<Item?>(null) }
    var working by remember { mutableStateOf(false) }
    val write = rememberWriteRequest()

    comparing?.let {
        // Over everything, so header and dock are out of the way.
        Dialog({ comparing = null }, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            // The window starts with white status icons; on a light page they need to be dark.
            val window = (LocalView.current.parent as DialogWindowProvider).window
            val light = !isSystemInDarkTheme()
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
            Surface(Modifier.fillMaxSize()) {
                Box(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) { Compare(it) { comparing = null } }
            }
        }
    }
    Column {
        if (review.isEmpty() && interrupted.isEmpty()) Text("Nothing to check.")
        if (review.isNotEmpty()) Text("Anything you leave unmarked stays here for later.")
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
                        TextButton(onClick = {
                            val better = NightWorker.specFor(context, item).better()
                            item.output?.let { File(it).delete() }
                            store.save(item.copy(status = Status.PLANNED, output = null, spec = better.encode(), urgent = false, note = null))
                            Scheduler.startNight(context)
                            yes = yes - item.id
                        }) { Text("Looks worse? Try again tonight, stricter") }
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
