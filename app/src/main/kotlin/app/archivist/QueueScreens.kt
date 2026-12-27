package app.archivist

import kotlinx.coroutines.ensureActive
import androidx.compose.material3.Surface
import androidx.compose.material3.ButtonDefaults
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.platform.LocalView
import android.view.HapticFeedbackConstants
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.RadioButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItem
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.combinedClickable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearEasing
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.foundation.shape.RoundedCornerShape
import android.os.BatteryManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Runs [start] directly, or after a warning when the battery is under 30 %. */
@Composable
fun rememberBatteryCheck(): (() -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    pending?.let { start ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Battery is low") },
            text = { Text("Compressing uses a lot of power. Plug in first, or start anyway.") },
            confirmButton = { TextButton(onClick = { pending = null; start() }) { Text("Start anyway") } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } },
        )
    }
    return { start ->
        val battery = context.getSystemService(BatteryManager::class.java)
        val low = !battery.isCharging && battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) < 30
        if (low) pending = start else start()
    }
}

/**
 * The picture of a queued video. While it is compressed, the progress runs round it, from the
 * middle of the top edge, and the percentage stands on the picture.
 */
@Composable
fun QueuePicture(item: Item, progress: Float?, held: Boolean = false) {
    val smooth by animateFloatAsState(progress ?: 0f, tween(900, easing = LinearEasing), label = "ring")
    val done = progress?.let { smooth }
    val track = MaterialTheme.colorScheme.outlineVariant
    val colour = MaterialTheme.colorScheme.primary
    val corner = 10.dp
    val gap = 5.dp
    Box(
        Modifier.size(68.dp).drawWithCache {
            val line = 3.dp.toPx()
            val edge = line / 2
            // The same centre for both curves, so the ring runs parallel to the picture's corners.
            val r = (corner + gap).toPx() - edge
            val (left, top, right, bottom) = listOf(edge, edge, size.width - edge, size.height - edge)
            val ring = Path().apply {
                moveTo(size.width / 2, top)
                lineTo(right - r, top)
                arcTo(Rect(right - 2 * r, top, right, top + 2 * r), -90f, 90f, false)
                lineTo(right, bottom - r)
                arcTo(Rect(right - 2 * r, bottom - 2 * r, right, bottom), 0f, 90f, false)
                lineTo(left + r, bottom)
                arcTo(Rect(left, bottom - 2 * r, left + 2 * r, bottom), 90f, 90f, false)
                lineTo(left, top + r)
                arcTo(Rect(left, top, left + 2 * r, top + 2 * r), 180f, 90f, false)
                close()
            }
            val measure = PathMeasure().apply { setPath(ring, false) }
            val part = Path().also { measure.getSegment(0f, measure.length * (done ?: 0f), it, true) }
            onDrawBehind {
                if (done != null) {
                    drawPath(ring, track, style = Stroke(line))
                    drawPath(part, colour, style = Stroke(line, cap = StrokeCap.Round))
                }
            }
        }.semantics { if (done != null) progressBarRangeInfo = ProgressBarRangeInfo(done, 0f..1f) },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxSize().padding(if (done != null) gap else 0.dp).clip(RoundedCornerShape(corner)), Alignment.Center) {
            Thumbnail(item.uri, Modifier.matchParentSize())
            if (done != null) {
                Working(Modifier.matchParentSize(), seed = (item.id % 997).toFloat())
                Text(Rules.percent(done, item.durationMs), color = Color.White, style = MaterialTheme.typography.titleSmall.copy(shadow = Shadow(Color.Black.copy(alpha = 0.7f), blurRadius = 8f)))
            } else if (item.onTheWay() != null && !held && item.status != Status.PAUSED) {
                Working(Modifier.matchParentSize(), now = false, seed = (item.id % 997).toFloat())
            }
            if (item.status == Status.REVIEW) {
                // The same green tick that marks a compressed video under Videos.
                Box(Modifier.align(Alignment.BottomEnd).padding(4.dp).size(22.dp).clip(CircleShape).background(Color(0xFF1E8E3E)), Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_compressed), "Compressed", Modifier.size(14.dp), tint = Color.White)
                }
            }
            if (item.status == Status.PAUSED || held) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.65f)), Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_pause), "Paused", Modifier.size(18.dp), tint = Color.White)
                }
            }
        }
    }
}

/** Three dots with less common actions behind them. */
@Composable
fun More(actions: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(painterResource(R.drawable.ic_more), "More") }
        DropdownMenu(open, { open = false }) {
            actions.forEach { (label, run) -> DropdownMenuItem({ Text(label) }, { open = false; run() }) }
        }
    }
}

private enum class Sort(val label: String) { DATE("Date"), SIZE("File size"), RATE("Size per second (bitrate)") }

/** Which videos the list holds, in the order of its tags. */
private enum class Show(val label: String) { OPEN("All uncompressed"), WORTH("Worth compressing"), ALL("All") }

/** Videos that have a smaller copy, or have been replaced by one. */
private val COMPRESSED = listOf(Status.DONE, Status.REVIEW, Status.REPLACING, Status.RESTORING)

/** What is chosen on a page of videos, and how far down it is. */
private class LibraryView(start: Show) {
    val sort = mutableStateOf(Sort.DATE)
    val showing = mutableStateOf(start)
    val minimum = mutableFloatStateOf(0f)
    val folder = mutableStateOf("")
    val grid = LazyGridState()
}

private val videosPage = LibraryView(Show.OPEN)

/** What the files themselves say, read once each. It is all there is after a new install. */
private val notes = androidx.compose.runtime.mutableStateMapOf<String, Marker.Kind>()
private val looked = java.util.Collections.synchronizedSet(HashSet<String>())

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun Library(startWithOlder: Boolean, settingsPage: () -> Unit = {}, queued: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val store = Store.get(context)
    val version by store.changes.collectAsState()
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val check = rememberBatteryCheck()
    var inspecting by rememberSaveable { mutableStateOf<Long?>(null) }
    inspecting?.let { Inspect(it) { inspecting = null } }
    var all by remember { mutableStateOf(Media.last) }
    // Videos is found as it was left; "Older videos" from Home starts fresh each time.
    val left = remember { if (startWithOlder) LibraryView(Show.WORTH) else videosPage }
    var sort by left.sort
    var showing by left.showing
    val worthwhileOnly = showing == Show.WORTH
    var filtering by remember { mutableStateOf(false) }
    var minimum by left.minimum
    var folder by left.folder
    var choosingFolder by remember { mutableStateOf(false) }
    var defining by remember { mutableStateOf(false) }
    var threshold by remember { mutableIntStateOf(settings.browseThreshold) }
    var chosen by remember { mutableStateOf(setOf<android.net.Uri>()) }
    val predictions = remember { mutableStateMapOf<android.net.Uri, String>() }
    var small by remember { mutableStateOf(Small.all(context)) }

    LaunchedEffect(Unit) { all = withContext(Dispatchers.IO) { Media.library(context) } }
    LaunchedEffect(all) {
        withContext(Dispatchers.IO) {
            for (video in all.orEmpty()) {
                ensureActive()
                val key = Small.key(video.uri, video.size, video.modified)
                if (key !in looked) {
                    Marker.kind(context, video.uri)?.let { notes[key] = it }
                    looked += key
                }
            }
        }
    }
    val known = remember(version) { store.get(*Status.entries.toTypedArray()).associateBy { it.uri } }
    val watched = remember { settings.folders }
    // Found to be as small as it gets: by a test run here, or by the work itself.
    fun asSmall(video: Video) = Small.key(video.uri, video.size, video.modified).let { it in small || notes[it] == Marker.Kind.SMALL } ||
        known[video.uri]?.let { it.status == Status.SKIPPED && Rules.alreadySmall(it.note) } == true
    fun isCompressed(video: Video) = known[video.uri]?.status in COMPRESSED ||
        notes[Small.key(video.uri, video.size, video.modified)] == Marker.Kind.COMPRESSED
    val shown = all.orEmpty()
        .filter { folder == "" || it.folder == folder }
        .filter { it.bitrate >= minimum * 1_000_000 }
        // A ticked one stays in sight, even when the check has just found it not worth it.
        .filter { showing != Show.OPEN || !isCompressed(it) && (!asSmall(it) || it.uri in chosen) }
        .filter {
            !worthwhileOnly || (
                // Watched folders are for the automatic work; here the folder is chosen on the page.
                (!startWithOlder || Rules.isWatched(it.folder, watched)) && it.uri !in known && !isCompressed(it) && (!asSmall(it) || it.uri in chosen) &&
                    Rules.isAboveThreshold(it.size, it.durationMs, it.width, it.height, 30f, threshold)
                )
        }
        .sortedByDescending { if (sort == Sort.RATE) it.bitrate else if (sort == Sort.SIZE) it.size else it.created }
    // Anything can be picked for deleting; only supported ones can be compressed.
    val picked = shown.filter { it.uri in chosen }
    // Finished ones and the one in progress can be picked for deleting, not compressed again.
    val selected = picked.filter { it.supported && Rules.canCompress(known[it.uri]?.status) }
    // Picking a video checks it right away. Large selections wait for the button.
    var checkAll by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf<android.net.Uri?>(null) }
    val toCheck = selected.filter { predictions[it.uri] == null || predictions[it.uri] == CHECKING }
    // The one being worked on stays until it is done or unticked; unticking it ends the work at once.
    val next = toCheck.firstOrNull { it.uri == checking }
        ?: toCheck.firstOrNull().takeIf { checkAll || toCheck.size <= 5 }
    LaunchedEffect(next?.uri) {
        val video = next ?: run { checkAll = false; return@LaunchedEffect }
        checking = video.uri
        predictions[video.uri] = CHECKING
        try {
            val found = predictText(context, video)
            predictions[video.uri] = found
            if (found != COULD_NOT) {
                Small.set(context, Small.key(video.uri, video.size, video.modified), found == NOT_WORTH)
                small = Small.all(context)
            }
        } finally {
            // Stopped halfway: nothing is left saying it is still being worked out.
            if (predictions[video.uri] == CHECKING) predictions.remove(video.uri)
        }
    }

    // Counts each "Compress now", so that a second one gives the message its full time again.
    var added by remember { mutableStateOf(0) }
    var said by remember { mutableStateOf(false) }
    LaunchedEffect(added) {
        if (added == 0) return@LaunchedEffect
        said = true
        delay(6_000)
        said = false
    }
    fun add(urgent: Boolean, spec: Spec? = null) {
        scope.launch {
            withContext(Dispatchers.IO) { Media.enqueue(context, selected, urgent, spec) }
            chosen = emptySet()
            view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            // Started right away, the user stays here and carries on choosing.
            if (urgent) added++ else queued()
        }
    }

    val grid = left.grid
    var asking by remember { mutableStateOf(false) }
    val delete = rememberDeleteRequest()
    var confirmDelete by remember { mutableStateOf(false) }
    // The one being compressed right now is left alone.
    val deletable = picked.filter { known[it.uri]?.status.let { s -> s != Status.ENCODING && s != Status.REPLACING && s != Status.RESTORING } }
    if (confirmDelete) {
        val kept = deletable.count { known[it.uri]?.backup != null }
        val videos = if (deletable.size == 1) "1 video" else "${deletable.size} videos"
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete $videos?") },
            text = {
                Text(
                    "${size(deletable.sumOf { it.size })} is deleted from this phone for good" +
                        (if (kept > 0) ", together with the kept original${if (kept == 1) "" else "s"} of $kept" else "") +
                        ". This can't be undone. Copies backed up elsewhere, such as in Google Photos, are not touched by Archivist." +
                        (if (deletable.size < picked.size) " The one being compressed right now stays." else ""),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    delete(deletable.map { it.uri }) { gone ->
                        chosen = chosen - gone.toSet()
                        scope.launch {
                            all = withContext(Dispatchers.IO) {
                                Replacer.forget(context, gone)
                                Media.library(context)
                            }
                        }
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
    var previewing by remember { mutableStateOf<Video?>(null) }
    // The list as it was when one was opened: it must not shift while being swiped through.
    var row by remember { mutableStateOf(emptyList<Video>()) }
    previewing?.let { video ->
        Preview(
            video, known[video.uri], video.uri in chosen,
            select = { chosen = if (video.uri in chosen) chosen - video.uri else chosen + video.uri },
            compress = { previewing = null; chosen = setOf(video.uri); asking = true },
            gainsLittle = asSmall(video),
            limit = { defining = true },
            settings = settingsPage,
            deleted = {
                chosen = chosen - video.uri
                scope.launch { all = withContext(Dispatchers.IO) { Media.library(context) } }
            },
            row = row, show = { previewing = it },
        ) { previewing = null }
    }
    if (asking) {
        HowNow(selected.map { Length(it.durationMs, it.width * it.height * 30f, it.hdr, it.width, it.height) }, selected.any { it.hdr }, { asking = false }) { spec ->
            check { add(true, spec) }
        }
    }

    Column {
        if (filtering) {
            ModalBottomSheet(onDismissRequest = { filtering = false }) {
                Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                    Heading("Sort by")
                    Chips(Sort.entries.map { it to it.label }, sort) { sort = it }
                    Heading(if (minimum < 1) "Any bitrate" else "At least ${minimum.toInt()} Mbit/s")
                    Slider(minimum, { minimum = it }, valueRange = 0f..80f)
                }
            }
        }
        if (choosingFolder) {
            ModalBottomSheet(onDismissRequest = { choosingFolder = false }) {
                val folders = all.orEmpty().groupBy { it.folder }.toSortedMap()
                LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                    item { Box(Modifier.padding(horizontal = 24.dp)) { Heading("Folder") } }
                    items(listOf("") + folders.keys, key = { it }) { name ->
                        val videos = if (name == "") all.orEmpty() else folders[name].orEmpty()
                        ListItem(
                            headlineContent = { Text(if (name == "") "All folders" else name.trimEnd('/')) },
                            supportingContent = { Text("${if (videos.size == 1) "1 video" else "${videos.size} videos"} · ${size(videos.sumOf { it.size })}") },
                            trailingContent = { RadioButton(folder == name, null) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.selectable(folder == name, role = Role.RadioButton) {
                                folder = name; chosen = emptySet(); choosingFolder = false
                            },
                        )
                    }
                }
            }
        }
        if (defining) {
            ModalBottomSheet(onDismissRequest = { defining = false }) {
                Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val large = all.orEmpty().filter { Rules.isAboveThreshold(it.size, it.durationMs, it.width, it.height, 30f, threshold) }
                    Text("What is worth compressing?", style = MaterialTheme.typography.headlineSmall)
                    Text("Videos that use a lot of data for every second. Those shrink the most. You decide where the line is.")
                    Text("Above ${threshold / 1_000_000} Mbit/s", style = MaterialTheme.typography.titleMedium)
                    Slider(threshold / 1_000_000f, { threshold = it.roundToInt() * 1_000_000; settings.browseThreshold = threshold }, valueRange = 5f..40f)
                    Text("Only for looking through Videos. Automatic compressing has its own limit in Settings.", style = MaterialTheme.typography.bodySmall)
                    Text(Rules.LIMIT_WHY, style = MaterialTheme.typography.titleSmall)
                    Text(Rules.limitInWords(threshold), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${if (large.size == 1) "1 video" else "${large.size} videos"} on this phone, ${size(large.sumOf { it.size })}",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        // Months only make sense while the newest come first.
        val groups = if (sort == Sort.DATE) shown.groupBy { month(it.created) } else mapOf(null to shown)
        // What the scroll handle says at each place in the grid, in the grid's own order.
        val places = buildList {
            add("")
            groups.forEach { (month, videos) ->
                if (month != null) add(month)
                videos.forEach {
                    add(month ?: if (sort == Sort.SIZE) size(it.size) else "${it.bitrate / 1_000_000} Mbit/s")
                }
            }
        }
        val selecting = picked.isNotEmpty()
        fun toggle(uri: android.net.Uri) { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); chosen = if (uri in chosen) chosen - uri else chosen + uri }
        Box(Modifier.weight(1f)) {
            LazyVerticalGrid(
                GridCells.Fixed(2), Modifier.fillMaxSize(), grid,
                contentPadding = PaddingValues(top = LocalTopSpace.current, bottom = if (picked.isEmpty()) LocalDockSpace.current else 12.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                item("top", { GridItemSpan(maxLineSpan) }) {
                    Column {
                        Title("Videos")
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Show.entries.forEach { one -> Tag(one.label, showing == one) { showing = one; chosen = emptySet() } }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = { choosingFolder = true }, modifier = Modifier.weight(1f, fill = false)) {
                                Icon(painterResource(R.drawable.ic_folder), null, Modifier.padding(end = 8.dp))
                                Text(if (folder == "") "All folders" else folder.trimEnd('/').substringAfterLast('/'), maxLines = 1)
                            }
                            TextButton(onClick = { filtering = true }) {
                                Icon(painterResource(R.drawable.ic_filter), null, Modifier.padding(end = 8.dp))
                                Text(if (minimum < 1) "Sort and filter" else "Filtered")
                            }
                            IconButton(onClick = { defining = true }) { Icon(painterResource(R.drawable.ic_gear), "Change what is worth compressing") }
                        }
                        // Only once something is ticked: before that there is nothing to do with all of them.
                        if (picked.isNotEmpty()) {
                            Row {
                                TextButton(onClick = { chosen = shown.map { it.uri }.toSet() }) { Text("Select all ${shown.size}") }
                                TextButton(onClick = { chosen = emptySet() }) { Text("Clear selection") }
                            }
                        }
                        if (all == null) {
                            Text("Looking…")
                        } else if (shown.isEmpty()) {
                            Text(if (worthwhileOnly) if (startWithOlder) "Nothing left to do here. Your watched folders have no large videos waiting." else "No videos above your limit are waiting here." else if (showing == Show.OPEN) "Every video here is compressed already." else "No videos found.")
                        }
                    }
                }
                groups.forEach { (month, videos) ->
                    if (month != null) item(month, { GridItemSpan(maxLineSpan) }, "month") {
                        val uris = videos.map { it.uri }.toSet()
                        val whole = chosen.containsAll(uris)
                        Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(month, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${if (videos.size == 1) "1 video" else "${videos.size} videos"} · ${size(videos.sumOf { it.size })}",
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // The same circle as on a video, here for the whole month.
                            Box(
                                Modifier.toggleable(whole, role = Role.Checkbox) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    chosen = if (whole) chosen - uris else chosen + uris
                                }.semantics { contentDescription = "Select $month" }.padding(8.dp)
                                    .size(24.dp).clip(CircleShape)
                                    .background(if (whole) MaterialTheme.colorScheme.primary else Color.Transparent)
                                    .border(1.5.dp, if (whole) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (whole) Text("✓", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    items(videos, { it.uri.toString() }, contentType = { "video" }) { video ->
                        val item = known[video.uri]
                        Tile(
                            Modifier.animateItem(), video, item, predictions[video.uri], video.uri in chosen,
                            small = asSmall(video),
                            noted = notes[Small.key(video.uri, video.size, video.modified)] == Marker.Kind.COMPRESSED,
                            unlikely = !video.supported || item?.status == Status.SKIPPED ||
                                item == null && !Rules.isAboveThreshold(video.size, video.durationMs, video.width, video.height, 30f, threshold),
                            open = {
                                when {
                                    selecting -> toggle(video.uri)
                                    // The one being compressed opens what is happening to it.
                                    item?.status == Status.ENCODING || item?.status == Status.PAUSED -> inspecting = item.id
                                    else -> { row = shown; previewing = video }
                                }
                            },
                        ) { toggle(video.uri) }
                    }
                }
            }
            ScrollHandle(grid, places, Modifier.matchParentSize().padding(top = LocalTopSpace.current, bottom = LocalDockSpace.current))
            Added(said, Modifier.align(Alignment.BottomCenter).padding(bottom = if (picked.isEmpty()) LocalDockSpace.current else 8.dp)) {
                said = false
                queued()
            }
        }
        // The buttons slide in and out rather than pushing the grid in one step.
        Column(Modifier.animateContentSize()) { if (picked.isNotEmpty()) {
            if (toCheck.size > 5 && !checkAll) {
                TextButton(onClick = { checkAll = true }) { Text("Check what ${toCheck.size} videos would save") }
            }
            Row(Modifier.padding(bottom = LocalDockSpace.current), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { asking = true }, enabled = selected.isNotEmpty()) { Text("Compress now (${selected.size})") }
                OutlinedButton(onClick = { add(false) }, enabled = selected.isNotEmpty()) { Text("Tonight") }
                TextButton(onClick = { confirmDelete = true }, enabled = deletable.isNotEmpty()) {
                    Text("Delete", color = if (deletable.isEmpty()) Color.Unspecified else MaterialTheme.colorScheme.error)
                }
            }
        } }
    }
}

/** Says that videos went into the queue, with the way there. */
@Composable
private fun Added(shown: Boolean, modifier: Modifier, open: () -> Unit) {
    AnimatedVisibility(shown, modifier, enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut()) {
        Surface(color = MaterialTheme.colorScheme.inverseSurface, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Added to queue", Modifier.weight(1f))
                TextButton(onClick = open, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)) { Text("Go to queue") }
            }
        }
    }
}

private fun month(seconds: Long): String =
    java.time.Instant.ofEpochSecond(seconds).atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("LLLL yyyy"))

/**
 * One video in the grid. Everything said about it sits in the same place on every tile: where it
 * stands at the top left, the box to select it at the top right, its size and length below.
 * Tapping opens it, holding selects it.
 */
@Composable
private fun Tile(modifier: Modifier, video: Video, item: Item?, estimate: String?, chosen: Boolean, small: Boolean, noted: Boolean, unlikely: Boolean, open: () -> Unit, select: () -> Unit) {
    val shape = RoundedCornerShape(6.dp)
    val inset by animateDpAsState(if (chosen) 8.dp else 0.dp, quick(140), label = "chosen")
    val mark = when (item?.status) {
        null -> null
        Status.PLANNED -> if (item.urgent) "Up next" else "Queued"
        Status.ENCODING -> "Compressing"
        Status.PAUSED -> "Paused"
        Status.REVIEW, Status.REPLACING, Status.RESTORING -> "Check"
        // These two are shown as a small round sign instead.
        Status.DONE, Status.SKIPPED -> null
        Status.REJECTED, Status.RESTORED -> "Original kept"
    }
    Box(
        modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(onClickLabel = "Open", onLongClickLabel = "Select", onLongClick = select, onClick = open)
            .semantics {
                contentDescription = listOfNotNull(
                    video.name, mark, "Compressed".takeIf { item?.status == Status.DONE || noted }, "Already small".takeIf { small },
                    "Not recommended".takeIf { unlikely && !small },
                ).joinToString(", ")
            },
    ) {
        Box(Modifier.fillMaxSize().padding(inset).clip(shape)) {
            Thumbnail(video.uri, Modifier.fillMaxSize())
            val working = item?.onTheWay()
            // A veil of the moving pattern over the one being compressed.
            if (working != null) Working(Modifier.matchParentSize(), now = working, seed = ((item?.id ?: 17L) % 997).toFloat())
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(56.dp)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f)))),
            )
            Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text(size(video.size), color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    Text(
                        "${video.bitrate / 1_000_000} Mbit/s" + if (video.hdr) " · HDR" else "",
                        color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.labelSmall, maxLines = 1,
                    )
                }
                Text(
                    "${video.durationMs / 60_000}:%02d".format(video.durationMs / 1000 % 60),
                    color = Color.White, style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        Column(Modifier.align(Alignment.TopStart).padding(8.dp).padding(end = 36.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Small, filled and without a ring, so it is never taken for the box that selects.
            if (item?.status == Status.DONE || noted) Sign(R.drawable.ic_compressed, Color(0xFF1E8E3E))
            // The same sign without the green: nothing to gain, but not Archivist's work.
            else if (small) Sign(R.drawable.ic_compressed, Color.Black.copy(alpha = 0.6f))
            else if (unlikely) Sign(R.drawable.ic_not_recommended, Color.Black.copy(alpha = 0.6f))
            if (mark != null) Label(mark)
            if (estimate != null && estimate != NOT_WORTH) Label(estimate)
        }
        Box(
            Modifier.align(Alignment.TopEnd).toggleable(chosen, role = Role.Checkbox) { select() }.padding(8.dp)
                .size(24.dp).clip(CircleShape)
                .background(if (chosen) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.25f))
                .border(1.5.dp, Color.White.copy(alpha = 0.9f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (chosen) Text("✓", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** A handle at the edge to run through a long list, saying where you are while you hold it. */
@Composable
private fun ScrollHandle(grid: LazyGridState, places: List<String>, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var held by remember { mutableFloatStateOf(0f) }
    var recently by remember { mutableStateOf(false) }
    LaunchedEffect(grid.isScrollInProgress, dragging) {
        if (grid.isScrollInProgress || dragging) recently = true else { delay(1500); recently = false }
    }
    val visible = grid.layoutInfo.visibleItemsInfo.size
    val last = (places.size - visible).coerceAtLeast(1)
    // The count on screen changes while scrolling; a drag in progress must not start over for it.
    val end by rememberUpdatedState(last)
    // Short lists do not need one.
    if (places.size <= visible + 6 || visible == 0) return
    val at = if (dragging) held else (grid.firstVisibleItemIndex.toFloat() / last).coerceIn(0f, 1f)
    val shown by animateFloatAsState(if (recently) 1f else 0f, quick(), label = "handle")
    BoxWithConstraints(modifier) {
        if (shown == 0f) return@BoxWithConstraints
        val height = 52.dp
        val room = maxHeight - height
        val roomPx = with(LocalDensity.current) { room.toPx() }.coerceAtLeast(1f)
        Row(
            Modifier.align(Alignment.TopEnd).offset { IntOffset(12.dp.roundToPx(), (at * roomPx).roundToInt()) }.alpha(shown),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (dragging) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, shadowElevation = 4.dp) {
                    Text(
                        places.getOrElse((at * (places.size - 1)).roundToInt()) { "" }.ifEmpty { "Top" },
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall,
                    )
                }
                Spacer(Modifier.width(12.dp))
            }
            Box(
                Modifier.size(width = 36.dp, height = height).pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { held = (grid.firstVisibleItemIndex.toFloat() / end).coerceIn(0f, 1f); dragging = true },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    ) { change, amount ->
                        change.consume()
                        held = (held + amount / room.toPx()).coerceIn(0f, 1f)
                        scope.launch { grid.scrollToItem((held * end).roundToInt()) }
                    }
                },
                contentAlignment = Alignment.CenterEnd,
            ) {
                Box(Modifier.size(width = 6.dp, height = height).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
            }
        }
    }
}

@Composable
private fun Sign(icon: Int, colour: Color) = Box(Modifier.size(20.dp).clip(CircleShape).background(colour), contentAlignment = Alignment.Center) {
    Icon(painterResource(icon), null, Modifier.size(14.dp), tint = Color.White)
}

/** Small white text on the picture. */
@Composable
private fun Label(text: String) = Text(
    text, color = Color.White, style = MaterialTheme.typography.labelMedium,
    modifier = Modifier.background(Color.Black.copy(alpha = 0.6f), MaterialTheme.shapes.extraSmall).padding(horizontal = 6.dp, vertical = 2.dp),
)

/** What decides how long a video takes: its length, its pixels per second and whether it is HDR. */
class Length(val millis: Long, val pixels: Float, val hdr: Boolean, val width: Int, val height: Int)

/**
 * Asks how to compress right now, starting from the last answer. [videos] are length in
 * milliseconds and pixels per second, to say how long it would take.
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun HowNow(videos: List<Length>, hdr: Boolean, close: () -> Unit, start: (Spec) -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val view = LocalView.current
    val last = remember { settings.nowSpec }
    var effort by remember { mutableStateOf(last.effort.takeIf { last.software }) }
    var sdr by remember { mutableStateOf(last.sdr) }
    // The resolution is asked afresh each time: a smaller picture is never carried over by accident.
    var shortSide by remember { mutableIntStateOf(0) }
    val largest = videos.maxOfOrNull { minOf(it.width, it.height) } ?: 0
    val sizes = listOf(0 to "Don't change") + SMALLER.filter { it < largest * 0.95f }.map { it to if (it == 2160) "4K" else "${it}p" }
    fun resized(video: Length) = Spec(true, RECOMMENDED_EFFORT, 0f, 0, shortSide).outputSize(video.width, video.height)
    // Seen by its full height at once, so the button is never hidden.
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Text("Compress now", style = MaterialTheme.typography.headlineSmall)
            Choice("Video chip", "Quickest. Files are larger than with Fast at the same picture", effort == null) { effort = null }
            EFFORTS.forEach { e ->
                // Each video at its own speed: HDR takes much longer.
                val times = videos.map {
                    val (w, h) = resized(it)
                    val kept = if (it.width > 0 && it.height > 0) w.toDouble() * h / (it.width.toDouble() * it.height) else 1.0
                    Benchmark.seconds(context, e, (it.millis / 1000.0 * it.pixels * kept / (1920 * 1080)).toLong(), it.hdr)
                }
                val smaller = ((1 - Tuning.sizeAgainstFast(e)) * 100).roundToInt()
                val text = listOfNotNull(
                    if (e == RECOMMENDED_EFFORT) "Small files at the best speed" else "Usually about $smaller % smaller than Fast",
                    times.filterNotNull().takeIf { it.size == times.size }?.let { "takes ${duration(it.sum())}" },
                )
                Choice(e.replaceFirstChar { it.uppercase() }, text.joinToString(", "), effort == e) { effort = e }
            }
            if (sizes.size > 1) {
                Text("Resolution", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                Chips(sizes, shortSide) { shortSide = it }
                val one = videos.singleOrNull()
                val note = listOfNotNull(
                    one?.let { resized(it).let { (w, h) -> "$w × $h." } },
                    "The detail taken away cannot be brought back.".takeIf { shortSide != 0 },
                )
                if (note.isNotEmpty()) Text(note.joinToString(" "), style = MaterialTheme.typography.bodySmall)
            }
            if (hdr) HdrToggle(sdr) { sdr = it }
            Button(modifier = Modifier.fillMaxWidth().padding(top = 16.dp), onClick = {
                val spec = settings.spec(effort != null).copy(
                    effort = effort ?: settings.effort, crf = settings.crfFor(effort ?: settings.effort), sdr = if (hdr) sdr else last.sdr,
                )
                settings.nowSpec = spec.copy(shortSide = settings.shortSide)
                // The one moment the user sets the work off themselves.
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                close()
                start(spec.copy(shortSide = shortSide))
            }) { Text("Start") }
        }
    }
}

/** Short sides offered in "Compress now", where smaller than the video's own. */
internal val SMALLER = listOf(2160, 1440, 1080, 720, 480)

private const val CHECKING = "Estimating saved space"
private const val NOT_WORTH = "not worth compressing"
private const val COULD_NOT = "could not be checked"

private suspend fun predictText(context: android.content.Context, video: Video): String = try {
    val settings = Settings(context)
    val item = Item(
        uri = video.uri, name = video.name, size = video.size, modified = video.modified,
        durationMs = video.durationMs, width = video.width, height = video.height, fps = 30f,
    )
    val forecast = Predictor.predict(context, item, settings.fit(settings.spec(settings.softwareAtNight), item.width, item.height))
    forecast.describe()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    COULD_NOT
}

/** true: being compressed. false: asked for now, so it follows. null: neither. */
private fun Item.onTheWay(): Boolean? = if (status == Status.ENCODING) true else if (urgent && status == Status.PLANNED) false else null
