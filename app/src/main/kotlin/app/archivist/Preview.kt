package app.archivist

import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.animation.animateContentSize
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.ui.draw.alpha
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
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Plays one video over the whole screen. Its name sits in a low panel at the bottom, which can be
 * tapped or pulled up to show the details. Tapping the picture pauses.
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun Preview(
    video: Video, item: Item?, chosen: Boolean, select: (() -> Unit)?, compress: () -> Unit,
    settings: (() -> Unit)? = null, gainsLittle: Boolean = false, limit: (() -> Unit)? = null, deleted: () -> Unit = {},
    /** The videos to swipe between, and what to do on arriving at another. Empty: only this one. */
    row: List<Video> = emptyList(), show: (Video) -> Unit = {},
    close: () -> Unit,
) {
    val go = LocalGo.current
    val context = LocalContext.current
    // Everything about one video starts fresh when another is swiped to.
    var playing by remember(video.uri) { mutableStateOf(true) }
    var failed by remember(video.uri) { mutableStateOf(false) }
    /** Its first frame is up, so the still picture over it can go. */
    var drawn by remember(video.uri) { mutableStateOf(false) }
    val player = remember(video.uri) {
        ExoPlayer.Builder(context).build().apply {
            addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) { playing = on }
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) { failed = true }
                override fun onRenderedFirstFrame() { drawn = true }
            })
            setMediaItem(MediaItem.fromUri(video.uri))
            repeatMode = Player.REPEAT_MODE_ONE
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    LifecycleStartEffect(player) { onStopOrDispose { player.pause() } }

    val sheet = rememberBottomSheetScaffoldState()
    val scope = rememberCoroutineScope()
    val open = sheet.bottomSheetState.targetValue == SheetValue.Expanded

    val check = rememberBatteryCheck()
    val delete = rememberDeleteRequest()
    var confirming by remember(video.uri) { mutableStateOf(false) }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Delete this video?") },
            text = {
                Text(
                    "${size(video.size)} is deleted from this phone for good" +
                        (if (item?.backup != null) ", together with its kept original" else "") +
                        ". This can't be undone. Copies backed up elsewhere, such as in Google Photos, are not touched by Archivist.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    delete(listOf(video.uri)) { gone ->
                        if (gone.isNotEmpty()) {
                            fileWork.launch {
                                Replacer.forget(context.applicationContext, gone)
                                withContext(Dispatchers.Main) { deleted() }
                            }
                            close()
                        }
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    }
    // The setting that turns HDR into ordinary colours is worth a warning, and a look.
    var strips by remember(video.uri) { mutableStateOf(false) }
    var testFrom by remember(video.uri) { mutableStateOf<Long?>(null) }
    val toSdr = Settings(context).hdrToSdr
    LaunchedEffect(video.uri, toSdr) {
        strips = toSdr && video.hdr && video.supported && withContext(Dispatchers.IO) {
            runCatching {
                val wanted = Settings(context).let { it.spec(it.softwareAtNight) }
                Encoder.stripsHdr(wanted, Media.probe(context, Media.original(context, video.uri)))
            }.getOrDefault(false)
        }
    }
    val videos = row.ifEmpty { listOf(video) }
    val pager = rememberPagerState(videos.indexOfFirst { it.uri == video.uri }.coerceAtLeast(0)) { videos.size }
    LaunchedEffect(pager.settledPage) { videos.getOrNull(pager.settledPage)?.takeIf { it.uri != video.uri }?.let(show) }
    testFrom?.let { HdrTest(video, it) { testFrom = null } }
    // A video waiting in the queue has its two sliders here too, and they need room.
    var tuned by remember(video.uri) { mutableStateOf(0.dp) }
    val waiting = item?.takeIf { it.status == Status.PLANNED || it.status == Status.PAUSED }
    // The explanation of a video left alone needs room above the buttons.
    var explained by remember(video.uri) { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    var warning by remember(video.uri) { mutableStateOf<String?>(null) }
    val risk = warning
    if (risk != null && item != null) {
        val spec = remember { Settings(context).let { it.fit(item.spec?.let(Spec::decode) ?: it.nowSpec, item.width, item.height) }.copy(anyway = true) }
        // A short sample is really compressed, so the size shown is not a guess from a table.
        val expected by produceState("Working out the size…") {
            value = try {
                val forecast = Predictor.predict(context, item, spec)
                "Expected: ${android.text.format.Formatter.formatShortFileSize(context, item.size)} becomes about " +
                    "${android.text.format.Formatter.formatShortFileSize(context, (forecast.range.first + forecast.range.last) / 2)}."
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                "The size could not be worked out in advance."
            }
        }
        AlertDialog(
            onDismissRequest = { warning = null },
            title = { Text("Compress anyway?") },
            text = { Text("$risk\n\n$expected\n\nYour original stays until you check the result under Review and replace it.") },
            confirmButton = {
                TextButton(onClick = {
                    warning = null
                    check {
                        Store.get(context).save(item.copy(urgent = true, status = Status.PLANNED, spec = spec.encode(), note = null))
                        Scheduler.compressNow(context)
                        close()
                    }
                }) { Text("Compress") }
            },
            dismissButton = { TextButton(onClick = { warning = null }) { Text("Cancel") } },
        )
    }

    Dialog(close, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // Always dark, so nothing competes with the picture.
        MaterialTheme(darkColorScheme(primary = Color(0xFFCDB5FF), onPrimary = Color(0xFF35008A), surface = Color(0xFF141414)), typography = MaterialTheme.typography) {
            BottomSheetScaffold(
                scaffoldState = sheet,
                sheetPeekHeight = 200.dp + explained + (if (waiting != null) tuned + 56.dp else 0.dp) + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding(),
                sheetDragHandle = null,
                sheetContainerColor = Color.Transparent,
                sheetShadowElevation = 0.dp,
                containerColor = Color.Black,
                sheetContent = {
                    Column {
                        // Only what makes sense for where this video stands.
                        // Left alone: say why, and what can be done about it.
                        val why = item?.note?.takeIf { item.status == Status.SKIPPED }
                        // Not tried yet, but not recommended either: say why.
                        val against = if (item == null) {
                            Rules.whyNot(video.supported, video.size, video.durationMs, video.width, video.height, Settings(context).browseThreshold, gainsLittle)
                        } else null
                        val losing = strips && why == null && Rules.canCompress(item?.status)
                        // A small note; the reason opens only when asked for.
                        if (against != null || losing) {
                            var more by remember(video.uri) { mutableStateOf(false) }
                            Surface(
                                onClick = { more = !more },
                                modifier = Modifier.align(Alignment.CenterHorizontally)
                                    .onSizeChanged { explained = with(density) { it.height.toDp() } + 4.dp }
                                    .padding(horizontal = 12.dp).padding(bottom = 8.dp).animateContentSize(quick()),
                                shape = RoundedCornerShape(20.dp), color = Color.Black.copy(alpha = 0.6f), contentColor = Color.White,
                            ) {
                                Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        (if (losing) "Would lose HDR" else "Not recommended") + if (more) "" else " · Why?",
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                    if (more) {
                                        val words = listOfNotNull(
                                            "Your setting turns HDR into normal colours, so the extra brightness would be gone for good.".takeIf { losing },
                                            against,
                                        ).joinToString("\n")
                                        Text(words, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            if (losing) {
                                                TextButton(onClick = { player.pause(); testFrom = player.currentPosition }) { Text("Show me", color = Color.White) }
                                                if (settings != null) TextButton(onClick = { close(); settings() }) { Text("Settings", color = Color.White) }
                                            } else if (limit != null && video.supported && !gainsLittle) {
                                                // Only the limit is something a setting can change.
                                                TextButton(onClick = { close(); limit() }) { Text("Change the limit", color = Color.White) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (why != null) {
                            Surface(Modifier.onSizeChanged { explained = with(density) { it.height.toDp() } + 4.dp }.padding(horizontal = 16.dp).padding(bottom = 12.dp), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(why, style = MaterialTheme.typography.titleSmall)
                                    Text(Rules.advice(why), style = MaterialTheme.typography.bodySmall)
                                    val risk = Rules.risk(why)
                                    if (risk != null && video.supported) Button(onClick = { warning = risk }) { Text("Compress anyway") }
                                    if (settings != null && (why.startsWith("Would") || why.startsWith("Result was not"))) TextButton(onClick = { close(); settings() }, contentPadding = PaddingValues(0.dp)) {
                                        Text("Change this for every video in Settings")
                                    }
                                }
                            }
                        } else Rules.standing(item?.status, item?.urgent == true)?.let {
                            Text(
                                it, Modifier.align(Alignment.CenterHorizontally).padding(bottom = 8.dp)
                                    .background(Color.Black.copy(alpha = 0.6f), CircleShape).padding(horizontal = 14.dp, vertical = 6.dp),
                                color = Color.White, style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        Surface(Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp), shape = RoundedCornerShape(16.dp), color = Color.Black.copy(alpha = 0.55f), contentColor = Color.White) {
                            Timeline(
                                video.uri, video.durationMs, playing, { player.currentPosition }, { player.seekTo(it) },
                                { player.playWhenReady = !player.playWhenReady }, Modifier.padding(end = 12.dp, top = 6.dp, bottom = 6.dp),
                                sliding = { player.setScrubbingModeEnabled(it) },
                            )
                        }
                        if (waiting != null) {
                            Surface(
                                Modifier.onSizeChanged { tuned = with(density) { it.height.toDp() } }.padding(horizontal = 12.dp).padding(bottom = 10.dp),
                                shape = RoundedCornerShape(16.dp), color = Color.Black.copy(alpha = 0.55f), contentColor = Color.White,
                            ) {
                                Tune(waiting, remember { Settings(context) }, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { spec ->
                                    val store = Store.get(context)
                                    store.byId(waiting.id)?.takeIf { it.status != Status.ENCODING }?.let { store.save(it.copy(spec = spec.encode())) }
                                }
                            }
                        }
                        Row(Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // What is finished leads on to where it goes next.
                            if (item?.status == Status.REVIEW) Pill("Check it in Review", true) { close(); go("review") }
                            if (item?.status == Status.DONE || item?.status == Status.RESTORED) Pill("See history", false) { close(); go("history") }
                            if (video.supported && Rules.canCompress(item?.status)) {
                                if (select != null) Pill(if (chosen) "Selected" else "Select", chosen, select)
                                Pill("Compress now", false, compress)
                                if (item?.status == Status.SKIPPED) Pill("Try tonight", false) {
                                    Store.get(context).save(item.copy(status = Status.PLANNED, urgent = false, note = null))
                                    Scheduler.startNight(context)
                                    close()
                                }
                            }
                            if (item != null && item.urgent && Rules.canTakeOut(item.status)) Pill("Finish tonight", false) { Scheduler.finishTonight(context, item.id); close() }
                        }
                        Details(video, open) {
                            scope.launch { if (open) sheet.bottomSheetState.partialExpand() else sheet.bottomSheetState.expand() }
                        }
                    }
                },
            ) {
                Box(Modifier.fillMaxSize()) {
                    HorizontalPager(pager, Modifier.fillMaxSize(), key = { videos[it].uri.toString() }) { page ->
                        val one = videos[page]
                        val here = one.uri == video.uri
                        Box(
                            Modifier.fillMaxSize().clickable(
                                remember { MutableInteractionSource() }, null, enabled = here, onClickLabel = if (playing) "Pause" else "Play",
                            ) { player.playWhenReady = !player.playWhenReady },
                        ) {
                            if (here) AndroidView(
                                {
                                    PlayerView(it).apply {
                                        useController = false
                                        setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                                    }
                                },
                                Modifier.fillMaxSize(),
                                update = { it.player = player },
                            )
                            if (!here || !drawn) Thumbnail(one.uri, Modifier.fillMaxSize(), whole = true)
                        }
                    }
                    if (failed) {
                        Text("This phone cannot play the video", Modifier.align(Alignment.Center), Color.White)
                    }
                    if (!failed) PlayMark(playing, Modifier.align(Alignment.Center))
                    IconButton(
                        onClick = close,
                        modifier = Modifier.statusBarsPadding().padding(12.dp).background(Color.Black.copy(alpha = 0.5f), CircleShape),
                    ) { Icon(painterResource(R.drawable.ic_back), "Back", tint = Color.White) }
                    // Not while it is being worked on.
                    if (item?.status != Status.ENCODING && item?.status != Status.REPLACING && item?.status != Status.RESTORING) IconButton(
                        onClick = { player.pause(); confirming = true },
                        modifier = Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(12.dp).background(Color.Black.copy(alpha = 0.5f), CircleShape),
                    ) { Icon(painterResource(R.drawable.ic_delete), "Delete", tint = Color.White) }
                }
            }
        }
    }
}

/** A round button that floats above the panel. */
@Composable
private fun Pill(text: String, on: Boolean, press: () -> Unit) = Surface(
    onClick = press, shape = CircleShape,
    color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
) { Text(text, Modifier.padding(horizontal = 20.dp, vertical = 10.dp), style = MaterialTheme.typography.labelLarge) }

/** The panel: name and a short summary, and everything else once it is pulled up. */
@Composable
private fun Details(video: Video, open: Boolean, toggle: () -> Unit) {
    // Its upper edge would peek out below the closed panel.
    val shown by animateFloatAsState(if (open) 1f else 0f, quick(), label = "details")
    val length = "${video.durationMs / 60_000}:%02d".format(video.durationMs / 1000 % 60)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp), color = MaterialTheme.colorScheme.surface) {
        Column {
            Column(
                Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Hide details" else "Show details", onClick = toggle)
                    .padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 12.dp),
            ) {
                Box(Modifier.align(Alignment.CenterHorizontally).size(40.dp, 4.dp).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), CircleShape))
                Text(video.name, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${size(video.size)} · $length", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(
                Modifier.alpha(shown).padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Fact("Bitrate", "${video.bitrate / 1_000_000} Mbit/s")
                Fact("Picture", "${video.width} × ${video.height}" + if (video.hdr) ", HDR" else "")
                Fact("Date", DateFormat.getDateInstance().format(Date(video.created * 1000)))
                Fact("Folder", video.folder.trimEnd('/'))
                if (!video.supported) Text("This format is not supported.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun Fact(name: String, value: String) = Row {
    Text(name, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value)
}
