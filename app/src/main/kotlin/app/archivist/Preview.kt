package app.archivist

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/**
 * Plays one video over the whole screen. Its name sits in a small panel at the bottom, which opens
 * to show the details. Tapping the picture pauses.
 */
@Composable
fun Preview(video: Video, chosen: Boolean, select: () -> Unit, close: () -> Unit) {
    val context = LocalContext.current
    var playing by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    val player = remember(video.uri) {
        ExoPlayer.Builder(context).build().apply {
            addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) { playing = on }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) { failed = true }
            })
            setMediaItem(MediaItem.fromUri(video.uri))
            repeatMode = Player.REPEAT_MODE_ONE
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LifecycleStartEffect(player) { onStopOrDispose { player.pause() } }

    Dialog(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                {
                    PlayerView(it).apply {
                        this.player = player
                        useController = false
                    }
                },
                Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null, onClickLabel = if (playing) "Pause" else "Play") {
                    player.playWhenReady = !player.playWhenReady
                },
            )
            if (failed) {
                Text("This phone cannot play the video", Modifier.align(Alignment.Center), Color.White)
            } else if (!playing) {
                Icon(
                    painterResource(R.drawable.ic_play), null, tint = Color.White,
                    modifier = Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.5f), CircleShape).padding(16.dp).size(48.dp),
                )
            }
            IconButton(
                onClick = close,
                modifier = Modifier.statusBarsPadding().padding(12.dp).background(Color.Black.copy(alpha = 0.5f), CircleShape),
            ) { Icon(painterResource(R.drawable.ic_back), "Back", tint = Color.White) }
            Details(video, player, chosen, select, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun Details(video: Video, player: ExoPlayer, chosen: Boolean, select: () -> Unit, modifier: Modifier) {
    var open by remember { mutableStateOf(false) }
    var position by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(player) {
        while (true) {
            if (!dragging && player.duration > 0) position = player.currentPosition.toFloat() / player.duration
            delay(100)
        }
    }
    Surface(
        modifier.navigationBarsPadding().padding(16.dp).widthIn(max = 480.dp).fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp))
                    .clickable(onClickLabel = if (open) "Hide details" else "Show details") { open = !open }
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(video.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(painterResource(R.drawable.ic_up), null, Modifier.rotate(if (open) 180f else 0f))
            }
            AnimatedVisibility(open) {
                Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Slider(
                        position, { dragging = true; position = it },
                        onValueChangeFinished = { player.seekTo((position * player.duration.coerceAtLeast(0)).toLong()); dragging = false },
                    )
                    Fact("Size", size(video.size))
                    Fact("Bitrate", "${video.bitrate / 1_000_000} Mbit/s")
                    Fact("Picture", "${video.width} × ${video.height}" + if (video.hdr) ", HDR" else "")
                    Fact("Length", "${video.durationMs / 60_000}:%02d".format(video.durationMs / 1000 % 60))
                    Fact("Date", DateFormat.getDateInstance().format(Date(video.created * 1000)))
                    Fact("Folder", video.folder.trimEnd('/'))
                    if (video.supported) {
                        Button(onClick = select, modifier = Modifier.fillMaxWidth()) { Text(if (chosen) "Remove from selection" else "Select") }
                    } else {
                        Text("This format is not supported.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun Fact(name: String, value: String) = Row {
    Text(name, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value)
}
