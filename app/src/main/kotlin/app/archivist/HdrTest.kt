package app.archivist

import android.content.Context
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

private const val LENGTH_MS = 1000L

private fun folder(context: Context) = File(context.cacheDir, "hdrtest")

/** Compresses one second exactly as the whole video would be, so the change in colour can be seen. */
internal suspend fun sample(context: Context, video: Video, startMs: Long): File {
    val source = Media.original(context, video.uri)
    val before = Media.probe(context, source)
    val spec = Encoder.adjusted(Settings(context).let { it.spec(it.softwareAtNight) }, before)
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
    return copy
}

/** The same second twice: as it was filmed, and as it would come out. */
@Composable
fun HdrTest(video: Video, fromMs: Long, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val startMs = remember { fromMs.coerceIn(0, (video.durationMs - LENGTH_MS).coerceAtLeast(0)) }
    var made by remember { mutableStateOf<File?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(video.uri) {
        try {
            made = withContext(Dispatchers.Default) { sample(context, video, startMs) }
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
            Title("One second test", close)
            Text("Original, HDR", style = MaterialTheme.typography.titleSmall)
            val original = remember {
                val clip = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs).setEndPositionMs(startMs + LENGTH_MS).build()
                MediaItem.Builder().setUri(video.uri).setClippingConfiguration(clip).build()
            }
            Loop(original, Modifier.weight(1f))
            Text("Compressed, normal colours", style = MaterialTheme.typography.titleSmall)
            val result = made
            if (result != null) {
                Loop(remember(result) { MediaItem.fromUri(Uri.fromFile(result)) }, Modifier.weight(1f))
            } else {
                Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                    if (failed) Text("This phone could not make the test", color = Color.White)
                    else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator()
                        Text("Compressing one second", color = Color.White, style = MaterialTheme.typography.bodySmall)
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

/** One second, over and over, silent. A surface view, which is what can show HDR. */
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
