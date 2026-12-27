package app.archivist

import kotlin.math.abs
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.alpha
import android.view.LayoutInflater
import android.content.Context
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import java.io.File
import android.util.Log
import android.os.SystemClock
import android.media.MediaMetadataRetriever
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** One video being worked on: what is happening, the parts already made, and what can be done. */
@Composable
fun Inspect(id: Long, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember { Store.get(context) }
    var item by remember { mutableStateOf(store.byId(id)) }
    var parts by remember { mutableStateOf<Parts?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var confirm by remember { mutableStateOf(false) }
    val running by NightWorker.running.collectAsState()
    var jump by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(id) {
        while (true) {
            item = store.byId(id)
            parts = item?.let { found -> withContext(Dispatchers.IO) { playable(context, found) } }
            now = System.currentTimeMillis()
            delay(1000)
        }
    }

    // The copies made for watching go when the screen does.
    DisposableEffect(id) { onDispose { folder(context, id).deleteRecursively() } }

    val go = LocalGo.current
    FullPage(close) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Title("Inspect", close)
            val video = item
            if (video == null) {
                Text("This video is no longer in the queue.")
                return@Column
            }
            val active = running?.takeIf { it.id == id }
            val finished = video.status == Status.REVIEW
            // Nothing more will happen to it here.
            val over = video.status !in listOf(Status.PLANNED, Status.ENCODING, Status.PAUSED)
            val have = parts
            val stopped = queuePaused()
            Text(video.name, style = MaterialTheme.typography.titleMedium)

            Panel {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val share = active?.done ?: if (finished) 1f else have?.share ?: 0f
                    Text(
                        when {
                            finished -> "Finished"
                            over && video.status != Status.SKIPPED -> Rules.standing(video.status, false) ?: "Finished"
                            video.status == Status.PAUSED -> "Paused by you"
                            video.status == Status.SKIPPED -> video.note ?: "Not compressed"
                            active != null -> active.headline(Encoder.hot, now)
                            stopped -> "Queue paused by you"
                            else -> now.let { Night.why(context, video.urgent, running != null) }
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (active != null && !finished && active.secondsLeft(now) == null) Calculating()
                    if (active != null && active.still > 0) Text(Stall.ADVICE, style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress = { share }, modifier = Modifier.fillMaxWidth())
                    if (!over) {
                        if (have != null && have.files.isNotEmpty()) {
                            Fact("Parts done", "${have.files.size} of ${have.total}")
                            Fact("Size so far", size(have.files.sumOf { it.length() }))
                            Fact("The original, for those parts", "about ${size(video.size * have.files.size / have.total)}")
                        }
                        active?.pace(now, video.durationMs)?.let { Fact("One second of video takes", it) }
                        val spec = NightWorker.specFor(context, video)
                        Fact("Effort", if (spec.software) spec.effort.replaceFirstChar(Char::uppercase) else "Video chip")
                        val (w, h) = spec.outputSize(video.width, video.height)
                        Fact("Picture", "$w × $h")
                    } else if (video.outputSize > 0) {
                        Fact("Size", "${size(video.size)} → ${size(video.outputSize)}")
                    }
                }
            }

            if (!over && have != null) Filmstrip(video, have, active != null) { jump = it }

            if (over) {
                val (to, label) = if (finished) "review" to "Check it in Review" else "history" to "See history"
                Button(onClick = { close(); go(to) }, Modifier.fillMaxWidth()) { Text(label) }
            } else {
                if (have == null || have.files.isEmpty()) {
                    Text(
                        "The first part is not ready yet. Once it is, you can watch it here and compare it with the original.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    PartsPlayer(video, have, jump)
                }
                val waiting = video.status == Status.PLANNED || video.status == Status.ENCODING
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (video.status == Status.PAUSED) Button(onClick = { Scheduler.resumeOne(context, id) }) { Text("Resume") }
                    else if (stopped) Button(onClick = { Scheduler.resume(context) }) { Text("Resume the queue") }
                    else Button(onClick = { Scheduler.pauseOne(context, id) }) { Text("Pause") }
                    if (video.urgent && (waiting || video.status == Status.PAUSED)) {
                        OutlinedButton(onClick = { Scheduler.finishTonight(context, id) }) { Text("Move to tonight") }
                    }
                    TextButton(onClick = { confirm = true }) { Text("Remove") }
                }
                if (waiting && !stopped) Text("Pauses this video only. Finished parts are kept.", style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(24.dp))
        }
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Remove from the queue?") },
            text = { Text("The finished parts are thrown away. The video itself is not touched.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    item?.let {
                        store.save(it.copy(status = Status.SKIPPED, note = "You removed it"))
                        Encoder.drop(context, it)
                    }
                    close()
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Keep") } },
        )
    }
}

@Composable
private fun Fact(name: String, value: String) = Row {
    Text(name, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    Text(value, style = MaterialTheme.typography.bodyMedium)
}

/** Plays the finished parts one after another, or the same stretch of the original. */
@Composable
private fun PartsPlayer(item: Item, parts: Parts, jump: Long?) {
    val context = LocalContext.current
    var original by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    // Two players stacked, so that the original is there the moment a finger rests on the picture.
    val (player, source) = remember {
        List(2) {
            ExoPlayer.Builder(context).build().apply {
                repeatMode = Player.REPEAT_MODE_ALL
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) { failed = true }
                })
                playWhenReady = false
            }
        }
    }
    var playing by remember { mutableStateOf(false) }
    DisposableEffect(player) { onDispose { player.release(); source.release() } }
    LifecycleStartEffect(player) { onStopOrDispose { player.pause(); source.pause() } }

    /** Where in the video the finished parts have got to. */
    fun position() = player.currentMediaItemIndex * parts.lengthMs + player.currentPosition

    fun seek(to: Long) {
        val index = (to / parts.lengthMs).toInt().coerceAtMost(parts.files.size - 1)
        player.seekTo(index, to - index * parts.lengthMs)
        source.seekTo(to)
    }

    LaunchedEffect(parts.files.size, jump) {
        val at = jump ?: if (player.mediaItemCount > 0) position() else 0
        failed = false
        val end = minOf(parts.files.size * parts.lengthMs, item.durationMs)
        val clip = MediaItem.ClippingConfiguration.Builder().setEndPositionMs(end).build()
        source.setMediaItem(MediaItem.Builder().setUri(item.uri).setClippingConfiguration(clip).build(), at.coerceAtMost(end))
        val index = (at / parts.lengthMs).toInt().coerceAtMost(parts.files.size - 1)
        player.setMediaItems(parts.files.map { MediaItem.fromUri(Uri.fromFile(it)) }, index, at - index * parts.lengthMs)
        source.prepare()
        player.prepare()
    }
    LaunchedEffect(player) {
        while (true) {
            delay(300)
            if (abs(source.currentPosition - position()) > 80) source.seekTo(position())
        }
    }
    // The original has the sound; it is heard only while it is seen.
    LaunchedEffect(original) { source.volume = if (original) 1f else 0f }

    var full by remember { mutableStateOf(false) }
    fun play(on: Boolean) {
        playing = on
        if (on) source.seekTo(position())
        player.playWhenReady = on
        source.playWhenReady = on
    }
    val scope = rememberCoroutineScope()

    // One player, shown in one place at a time: small on the page, or over the whole screen.
    val picture: @Composable (Modifier, () -> Unit) -> Unit = { modifier, tap ->
        Box(modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
            listOf(source, player).forEachIndexed { i, shown ->
                AndroidView(
                    { (LayoutInflater.from(it).inflate(R.layout.player, null) as PlayerView).apply { this.player = shown } },
                    Modifier.fillMaxSize().alpha(if (i == 1 && original) 0f else 1f),
                    onRelease = { it.player = null },
                )
            }
            // Holding shows the original until let go.
            Box(Modifier.fillMaxSize().pointerInput(full) {
                detectTapGestures(
                    onPress = {
                        val hold = scope.launch { delay(HOLD_MS); original = true }
                        val lifted = tryAwaitRelease()
                        hold.cancel()
                        if (lifted && !original) tap()
                        original = false
                    },
                )
            })
            if (!playing && !failed) {
                Icon(
                    painterResource(R.drawable.ic_play), "Play", tint = Color.White,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape).padding(12.dp).size(36.dp),
                )
            }
            Text(
                if (original) "Original" else "Compressed", color = Color.White, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.TopStart).padding(10.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
            )
            if (failed) Text("This phone cannot play it", color = Color.White)
        }
    }

    if (full) {
        val back = { play(false); full = false }
        FullPage(back) {
            Column(Modifier.fillMaxSize().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Title(item.name, back)
                VideoFacts(item.uri, parts.files, minOf(parts.files.size * parts.lengthMs, item.durationMs), item.size, null, original, item.durationMs)
                picture(Modifier.weight(1f).fillMaxWidth()) { play(!playing) }
                Timeline(
                    item.uri, minOf(parts.files.size * parts.lengthMs, item.durationMs), playing,
                    position = ::position,
                    seek = ::seek,
                    play = { play(!playing) },
                    sliding = { player.setScrubbingModeEnabled(it); source.setScrubbingModeEnabled(it) },
                )
                Text("Tap to pause. Hold the picture to see the original.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val ratio = if (item.height > 0) item.width.toFloat() / item.height else 16f / 9
        // As wide as fits, or for a tall video as tall as allowed and narrower: never past the limit.
        val size = Modifier.heightIn(max = 420.dp).aspectRatio(ratio.coerceIn(0.5f, 2.4f))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (full) Box(size) else picture(size) { full = true; play(true) }
        }
        Text("Tap the picture to watch it full screen. Sound comes when the video is finished.", style = MaterialTheme.typography.bodySmall)
    }
}

private fun folder(context: Context, id: Long) = File(context.cacheDir, "inspect/$id")

/** The finished parts, each as a file that can be played and read frames from. */
private fun playable(context: Context, item: Item): Parts? {
    val parts = Encoder.parts(context, item) ?: return null
    val spec = NightWorker.specFor(context, item)
    val folder = folder(context, item.id).apply { mkdirs() }
    val files = parts.files.mapNotNull { section ->
        val copy = File(folder, "${section.parentFile?.name}-${section.name}.mp4")
        if (!copy.exists()) {
            runCatching { Joiner.playable(context, item.uri, section, copy, spec.sdr) }
                .onFailure { Log.w("Archivist", "Cannot show a part", it) }
        }
        copy.takeIf { it.exists() }
    }
    return Parts(files, parts.total, parts.lengthMs)
}

private const val FRAMES = 8

/** A short video gets fewer pictures, one for about every three seconds, or they all look the same. */
private fun pictures(durationMs: Long) = (durationMs / 3000f).roundToInt().coerceIn(2, FRAMES)

/**
 * The whole video in up to [FRAMES] pictures. Those already compressed show a frame from the result; the
 * one being worked on moves. Each picture is read once, from a single key frame, so it costs the
 * compression next to nothing.
 */
@Composable
private fun Filmstrip(item: Item, parts: Parts, working: Boolean, pick: (Long) -> Unit) {
    val frames = remember { mutableStateMapOf<Int, ImageBitmap>() }
    val doneMs = minOf(parts.files.size * parts.lengthMs, item.durationMs)
    val count = pictures(item.durationMs)
    val step = item.durationMs / count
    LaunchedEffect(parts.files.size) {
        withContext(Dispatchers.IO) {
            for (i in 0 until count) {
                val at = i * step + step / 2
                if (i in frames || at >= doneMs) continue
                val file = parts.files.getOrNull((at / parts.lengthMs).toInt()) ?: continue
                val began = SystemClock.elapsedRealtime()
                frame(file, (at % parts.lengthMs) * 1000)?.let { frames[i] = it.asImageBitmap() }
                Log.i("Archivist", "Filmstrip frame in ${SystemClock.elapsedRealtime() - began} ms")
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (i in 0 until count) {
            val picture = frames[i]
            val current = picture == null && i * step <= doneMs && doneMs < (i + 1) * step + step / 2
            Box(
                Modifier.weight(1f).height(72.dp).clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .clickable(enabled = picture != null, onClickLabel = "Show this moment") { pick(i * step + step / 2) },
            ) {
                if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else if (current && working) Working(Modifier.fillMaxSize(), seed = (item.id % 997).toFloat())
            }
        }
    }
}

private fun frame(file: File, us: Long): Bitmap? = runCatching {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.path)
        retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 240, 240)
    } finally {
        retriever.release()
    }
}.getOrNull()
