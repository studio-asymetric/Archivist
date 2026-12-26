package app.archivist

import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val PICTURES = 10

private fun clock(ms: Long) = "${ms / 60_000}:%02d".format(ms / 1000 % 60)

/**
 * The video laid out as a strip of its own pictures, with a marker where it is. Tap or slide
 * along it to move there. It sits outside the picture, so it never gets in the way of zooming.
 */
@Composable
fun Timeline(
    source: Uri, durationMs: Long, playing: Boolean, position: () -> Long, seek: (Long) -> Unit, play: () -> Unit,
    modifier: Modifier = Modifier,
    /** True while a finger slides along, so that the player can keep up with it. */
    sliding: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val pictures = remember(source) { mutableStateMapOf<Int, ImageBitmap>() }
    LaunchedEffect(source, durationMs) {
        if (durationMs <= 0) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, source)
                for (i in 0 until PICTURES) {
                    ensureActive()
                    val us = durationMs * 1000 * (2 * i + 1) / (2 * PICTURES)
                    retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160)
                        ?.let { pictures[i] = it.asImageBitmap() }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The strip stays plain; moving along it still works.
            } finally {
                retriever.release()
            }
        }
    }
    var at by remember(source) { mutableLongStateOf(0) }
    var held by remember { mutableStateOf(false) }
    val now by rememberUpdatedState(position)
    LaunchedEffect(source) {
        while (true) {
            if (!held) at = now()
            delay(80)
        }
    }
    val move by rememberUpdatedState(seek)
    val slide by rememberUpdatedState(sliding)
    fun go(share: Float) {
        at = (share.coerceIn(0f, 1f) * durationMs).toLong()
        move(at)
    }
    val share = if (durationMs > 0) (at.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = play) {
            Icon(painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play), if (playing) "Pause" else "Play")
        }
        Box(
            Modifier.weight(1f).height(48.dp)
                .semantics {
                    contentDescription = "Position in the video"
                    progressBarRangeInfo = ProgressBarRangeInfo(share, 0f..1f)
                    setProgress { go(it); true }
                }
                .drawWithContent {
                    drawContent()
                    val x = share * (size.width - 4.dp.toPx())
                    val round = CornerRadius(2.dp.toPx())
                    drawRoundRect(Color.Black.copy(alpha = 0.35f), Offset(x - 1.dp.toPx(), -3.dp.toPx()), Size(6.dp.toPx(), size.height + 6.dp.toPx()), round)
                    drawRoundRect(Color.White, Offset(x, -2.dp.toPx()), Size(4.dp.toPx(), size.height + 4.dp.toPx()), round)
                }
                .pointerInput(source, durationMs) { detectTapGestures { go(it.x / size.width) } }
                .pointerInput(source, durationMs) {
                    detectHorizontalDragGestures(
                        onDragStart = { held = true; slide(true); go(it.x / size.width) },
                        onDragEnd = { held = false; slide(false) },
                        onDragCancel = { held = false; slide(false) },
                    ) { change, _ -> change.consume(); go(change.position.x / size.width) }
                },
        ) {
            Row(Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                for (i in 0 until PICTURES) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        pictures[i]?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    }
                }
            }
        }
        Text(
            "${clock(at)} / ${clock(durationMs)}", Modifier.padding(start = 10.dp),
            // Every digit as wide as the next, so the strip beside it does not move as time passes.
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        )
    }
}
