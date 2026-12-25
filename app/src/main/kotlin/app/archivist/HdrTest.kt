package app.archivist

import android.content.Context
import android.media.MediaExtractor
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

// A few frames: enough to see the colours, made in a moment.
private const val LENGTH_MS = 150L

private fun folder(context: Context) = File(context.cacheDir, "hdrtest")

/** The key frame at or before [ms]: starting there, nothing has to be decoded only to be thrown away. */
private fun keyFrameMs(context: Context, source: Uri, ms: Long): Long {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(context, source, null)
        extractor.selectFirst("video/")
        extractor.seekTo(ms * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        (extractor.sampleTime / 1000).coerceAtLeast(0)
    } finally {
        extractor.release()
    }
}

/**
 * Compresses a moment the way the whole video would be, so the change in colour can be seen. Smaller
 * and with the quickest effort, neither of which changes the colours, so that nobody has to wait.
 * Returns the file and where in the video it starts.
 */
internal suspend fun sample(context: Context, video: Video, fromMs: Long): Pair<File, Long> {
    val source = Media.original(context, video.uri)
    val before = Media.probe(context, source)
    val wanted = Encoder.adjusted(Settings(context).let { it.spec(it.softwareAtNight) }, before)
    val spec = wanted.copy(effort = "ultrafast", shortSide = if (wanted.shortSide in 1..720) wanted.shortSide else 720)
    val startMs = keyFrameMs(context, source, fromMs)
    val dir = folder(context).apply { deleteRecursively(); mkdirs() }
    val section = File(dir, "section-00000")
    val startUs = startMs * 1000
    val endUs = startUs + LENGTH_MS * 1000
    if (spec.software) {
        val fps = before.fps.roundToInt().coerceIn(1, 120).takeIf { before.fps > 0 } ?: 30
        SoftwareEncoder.section(context, source, section, spec, fps, startUs, endUs, before) {}
    } else {
        val wholeUs = before.durationMs * 1000
        HardwareEncoder.section(context, source, section, spec, Encoder.hardwareBitrate(spec, before), startUs, minOf(endUs, wholeUs), wholeUs)
    }
    val copy = File(dir, "second.mp4")
    Joiner.playable(context, video.uri, section, copy, spec.sdr)
    return copy to startMs
}

/** The same moment twice: as it was filmed, and as it would come out. */
@Composable
fun HdrTest(video: Video, fromMs: Long, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var made by remember { mutableStateOf<Pair<File, Long>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(video.uri) {
        try {
            made = withContext(Dispatchers.Default) { sample(context, video, fromMs.coerceIn(0, (video.durationMs - LENGTH_MS).coerceAtLeast(0))) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Archivist", "Could not make the one-second test", e)
            failed = true
        }
    }
    DisposableEffect(Unit) { onDispose { folder(context).deleteRecursively() } }

    FullPage(close) {
        Column(Modifier.fillMaxSize().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Title("Colour test", close)
            Text("Original, HDR", style = MaterialTheme.typography.titleSmall)
            val result = made
            if (result != null) {
                val original = remember(result) {
                    val start = result.second
                    val clip = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(start).setEndPositionMs(start + LENGTH_MS).build()
                    MediaItem.Builder().setUri(video.uri).setClippingConfiguration(clip).build()
                }
                Loop(original, Modifier.weight(1f))
            } else {
                Loop(remember { MediaItem.fromUri(video.uri) }, Modifier.weight(1f))
            }
            Text("Compressed, normal colours", style = MaterialTheme.typography.titleSmall)
            if (result != null) {
                Loop(remember(result) { MediaItem.fromUri(Uri.fromFile(result.first)) }, Modifier.weight(1f))
            } else {
                Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                    if (failed) Text("This phone could not make the test", color = Color.White)
                    else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator()
                        Text("Making the preview", color = Color.White, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text(
                "The extra brightness of the original only shows on an HDR screen. Nothing is saved.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** A short stretch, over and over, silent. A surface view, which is what can show HDR. */
@Composable
private fun Loop(item: MediaItem, modifier: Modifier) {
    val context = LocalContext.current
    val player = remember(item) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(item)
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 0f
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LifecycleStartEffect(player) { player.play(); onStopOrDispose { player.pause() } }
    AndroidView(
        { PlayerView(it).apply { useController = false } }, modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)),
        update = { it.player = player }, onRelease = { it.player = null },
    )
}
