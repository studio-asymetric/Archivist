package app.archivist

import kotlinx.coroutines.launch
import android.net.Uri
import android.text.format.Formatter
import android.view.LayoutInflater
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Try the quality numbers on a few seconds of a real video: choose it, wait or leave, then slide
 * between the results while they play.
 */
@Composable
fun QualityTestPage(close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    remember { QualityTests.load(context) }
    val test by QualityTests.current.collectAsState()
    var again by remember { mutableStateOf(false) }
    var video by remember { mutableStateOf<Video?>(null) }
    val back = {
        if (video != null) video = null else if (again) again = false else close()
    }
    FullPage(back) {
        Column(Modifier.fillMaxSize().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Title("Quality test", back)
            val shown = test.takeUnless { again }
            val picked = video
            when {
                picked != null -> Setup(picked) { video = null; again = false }
                shown == null -> Pick { video = it }
                shown.ready -> Results(shown) { again = true }
                else -> Waiting(shown) { again = true }
            }
        }
    }
}

@Composable
private fun Pick(pick: (Video) -> Unit) {
    val context = LocalContext.current.applicationContext
    val videos by produceState(Media.last) { value = withContext(Dispatchers.IO) { Media.library(context) } }
    Text("Pick a video. Five seconds of it are compressed at several quality numbers, so you can see the difference.")
    val usable = videos?.filter { it.supported }?.sortedByDescending { it.created }
    if (usable == null) Text("Looking…") else if (usable.isEmpty()) Text("No videos found.")
    LazyColumn(Modifier.fillMaxSize()) {
        items(usable.orEmpty(), key = { it.uri }) { video ->
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Test with this video") { pick(video) }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Thumbnail(video.uri, Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)))
                Column(Modifier.padding(start = 12.dp)) {
                    Text(video.name, maxLines = 1)
                    Text(
                        "${Size.of(minOf(video.width, video.height)).label} · ${size(video.size)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun Setup(video: Video, started: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val settings = remember { Settings(context) }
    val sizeClass = Size.of(minOf(video.width, video.height))
    val seconds by produceState<LongArray?>(null, video.uri) {
        value = withContext(Dispatchers.IO) { runCatching { QualityTests.seconds(context, video.uri) }.getOrDefault(LongArray(0)) }
    }
    var from by remember(video.uri) { mutableStateOf<Int?>(null) }
    // The number in use, and one clear step to each side of it.
    var steps by remember(video.uri) {
        val now = settings.quality(sizeClass)
        mutableStateOf(listOf(now + 3, now, now - 3).map { want -> TEST_STEPS.minBy { abs(it - want) } }.toSet())
    }
    val found = seconds
    if (found == null) {
        Text("Looking for the liveliest five seconds…")
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val start = from ?: (QualityTests.busiest(found) / 1000).toInt()
    val last = (video.durationMs / 1000 - TEST_MS / 1000).toInt().coerceAtLeast(0)
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Clip(video.uri, start * 1000L, Modifier.fillMaxWidth().height(240.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black))
        Text(
            if (from == null) "Picked for you: the part with the most going on" else "From ${start / 60}:%02d".format(start % 60),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (last > 0) {
            var moving by remember(video.uri) { mutableStateOf<Float?>(null) }
            Slider(
                moving ?: start.toFloat(), { moving = it },
                onValueChangeFinished = { moving?.let { from = it.roundToInt() }; moving = null },
                valueRange = 0f..last.toFloat(),
            )
        }
        Heading("Quality numbers to try")
        Text("A lower number keeps more detail. You use ${settings.quality(sizeClass)} for ${sizeClass.label} now.", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TEST_STEPS.forEach { step ->
                FilterChip(step in steps, { steps = if (step in steps) steps - step else steps + step }, { Text("$step") })
            }
        }
        Text("Each number takes a while, more for 4K. You can leave; a notification says when it is ready.", style = MaterialTheme.typography.bodySmall)
        Button(
            onClick = { QualityTests.start(context, video, start * 1000L, steps.toList(), found); started() },
            enabled = steps.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
        ) { Text("Start the test") }
    }
}

/** A few seconds of a video, silent, over and over. */
@Composable
private fun Clip(uri: Uri, startMs: Long, modifier: Modifier) {
    val context = LocalContext.current
    val player = remember(uri, startMs) { looping(context, clipOf(context, uri, startMs)) }
    DisposableEffect(player) { onDispose { player.release() } }
    LifecycleStartEffect(player) { player.play(); onStopOrDispose { player.pause() } }
    Box(modifier) {
        key(player) {
            AndroidView({ (LayoutInflater.from(it).inflate(R.layout.player, null) as PlayerView).apply { this.player = player } }, Modifier.fillMaxSize(), onRelease = { it.player = null })
        }
    }
}

private fun clipOf(context: android.content.Context, uri: Uri, startMs: Long) = MediaItem.Builder().setUri(Media.original(context, uri))
    .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs).setEndPositionMs(startMs + TEST_MS).build())
    .build()

private fun looping(context: android.content.Context, item: MediaItem) = ExoPlayer.Builder(context).build().apply {
    setMediaItem(item)
    repeatMode = Player.REPEAT_MODE_ONE
    volume = 0f
    prepare()
}

@Composable
private fun Waiting(test: QualityTest, again: () -> Unit) {
    val context = LocalContext.current.applicationContext
    Text(test.name, style = MaterialTheme.typography.titleMedium)
    if (test.failed) {
        Text("The test could not be made on this video.")
    } else {
        Text("Making version ${test.made.size + 1} of ${test.steps.size}")
        LinearProgressIndicator(progress = { test.made.size.toFloat() / test.steps.size }, modifier = Modifier.fillMaxWidth())
        Calculating()
        Text("You can leave this page or close the app. It shows in the queue, and a notification says when it is ready.", style = MaterialTheme.typography.bodySmall)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // Android may have stopped it; asking again carries on with what is missing.
        if (!test.failed) OutlinedButton(onClick = { QualityTests.run(context) }) { Text("Restart") }
        TextButton(onClick = { QualityTests.cancel(context); again() }) { Text(if (test.failed) "Try another video" else "Cancel the test") }
    }
}

/** The versions side by side in time: one slider picks which of them is seen. */
@Composable
private fun ColumnScope.Results(test: QualityTest, again: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val settings = remember { Settings(context) }
    LaunchedEffect(Unit) {
        Notifications.seenTest(context)
        if (!test.seen) QualityTests.save(context, test.copy(seen = true))
    }
    // The original comes last, at the best end of the slider.
    val count = test.steps.size + 1
    val used = settings.quality(test.sizeClass)
    var at by remember(test.uri, test.startMs) { mutableIntStateOf(test.steps.indexOf(used).coerceAtLeast(0)) }
    var playing by remember { mutableStateOf(true) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var moved by remember { mutableStateOf(Offset.Zero) }
    // The one seen and its two neighbours are kept running together, so that sliding is instant.
    val players = remember(test.uri, test.startMs) { mutableStateMapOf<Int, ExoPlayer>() }
    fun make(i: Int) = looping(
        context,
        if (i == test.steps.size) clipOf(context, test.uri, test.startMs)
        else MediaItem.fromUri(Uri.fromFile(QualityTests.file(context, test.steps[i]))),
    )
    LaunchedEffect(players, at) {
        val near = (at - 1..at + 1).filter { it in 0 until count }
        val position = players[at]?.currentPosition ?: players.values.firstOrNull()?.currentPosition ?: 0
        (players.keys - near.toSet()).forEach { players.remove(it)?.release() }
        near.forEach { i ->
            if (i !in players) players[i] = make(i).apply { seekTo(position); playWhenReady = playing }
        }
    }
    LaunchedEffect(players) {
        while (true) {
            delay(250)
            val shown = players[at] ?: continue
            players.values.forEach {
                if (it !== shown && abs(it.currentPosition - shown.currentPosition) > 80) it.seekTo(shown.currentPosition)
            }
        }
    }
    DisposableEffect(players) { onDispose { players.values.forEach { it.release() }; players.clear() } }
    LifecycleStartEffect(players) {
        players.values.forEach { it.playWhenReady = playing }
        onStopOrDispose { players.values.forEach { it.pause() } }
    }

    val original = at == test.steps.size
    Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.Black).clipToBounds()) {
        players.forEach { (i, player) ->
            key(i) {
                AndroidView(
                    { (LayoutInflater.from(it).inflate(R.layout.player, null) as PlayerView).apply { this.player = player } },
                    Modifier.fillMaxSize().graphicsLayer(scaleX = zoom, scaleY = zoom, translationX = moved.x, translationY = moved.y)
                        .alpha(if (i == at) 1f else 0f),
                    update = { it.player = player }, onRelease = { it.player = null },
                )
            }
        }
        Box(
            Modifier.fillMaxSize()
                .pointerInput(players) {
                    detectTapGestures(onTap = {
                        playing = !playing
                        val position = players[at]?.currentPosition ?: 0
                        players.values.forEach { it.playWhenReady = playing; if (!playing) it.seekTo(position) }
                    })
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
    val step = test.steps.getOrNull(at)
    Column {
        Text(if (step == null) "Original" else "Quality $step" + if (step == used) " (yours now)" else "", style = MaterialTheme.typography.titleMedium)
        Text(
            if (step == null) "The whole video: ${size(test.size)}"
            else "The whole video: about ${Formatter.formatShortFileSize(context, test.whole(step))} instead of ${size(test.size)}",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    Slider(at.toFloat(), { at = it.roundToInt() }, valueRange = 0f..(count - 1).toFloat(), steps = (count - 2).coerceAtLeast(0))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Smaller file", style = MaterialTheme.typography.bodySmall)
        Text("Original", style = MaterialTheme.typography.bodySmall)
    }
    var saved by remember { mutableStateOf<Int?>(null) }
    Button(
        onClick = {
            step?.let { chosen ->
                fileWork.launch { useQuality(context, chosen, test.sizeClass) }
                saved = chosen
            }
        },
        enabled = step != null && step != saved && (step != used || saved != null), modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            when {
                step == null -> "Slide to a quality number"
                step == saved || step == used && saved == null -> "Used for ${test.sizeClass.label} videos"
                else -> "Use $step for ${test.sizeClass.label} videos"
            },
        )
    }
    TextButton(onClick = again, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Test another video") }
}

/** The test's line in the queue, for as long as it is being made or waits to be looked at. */
@Composable
fun QualityTestRow() {
    val context = LocalContext.current.applicationContext
    remember { QualityTests.load(context) }
    val test = QualityTests.current.collectAsState().value ?: return
    if (test.seen) return
    val go = LocalGo.current
    Panel(Modifier.padding(bottom = 8.dp).clip(MaterialTheme.shapes.medium).clickable { go("test") }) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                when {
                    test.ready -> "Quality test ready. Tap to see it."
                    test.failed -> "The quality test did not work"
                    else -> "Making a quality test: ${test.made.size + 1} of ${test.steps.size}"
                },
                style = MaterialTheme.typography.titleSmall,
            )
            Text(test.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (!test.ready && !test.failed) LinearProgressIndicator(progress = { test.made.size.toFloat() / test.steps.size }, modifier = Modifier.fillMaxWidth())
        }
    }
}
