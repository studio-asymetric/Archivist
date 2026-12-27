package app.archivist

import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.material3.Button
import android.content.Context
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class Section(val title: String, val empty: String) {
    NOW("Compressing now", "Drag a video here to compress it now"),
    NEXT("Up next", "Videos to compress right after this one"),
    TONIGHT("Tonight", "Videos for while the phone charges"),
}

/** One line of the list: a heading, a video, a hint in an empty section, or the night's controls. */
/** Follows the pause of the whole queue. */
@Composable
fun queuePaused(): Boolean {
    val context = LocalContext.current
    val version by Store.get(context).changes.collectAsState()
    return remember(version) { Scheduler.paused(context) }
}

private sealed class Line(val key: Any) {
    class Head(val section: Section) : Line("head-${section.name}")
    class Video(val id: Long) : Line(id)
    class Empty(val section: Section) : Line("empty-${section.name}")
    class Night : Line("night")
}

private fun section(item: Item) = when {
    item.status == Status.ENCODING -> Section.NOW
    item.urgent -> Section.NEXT
    else -> Section.TONIGHT
}

/** [starting] stands under "Compressing now" already, while the work on it is still getting ready. */
private fun lines(items: List<Item>, starting: Long? = null): List<Line> = buildList {
    Section.entries.forEach { s ->
        add(Line.Head(s))
        val here = items.filter { (if (it.id == starting) Section.NOW else section(it)) == s }
        if (here.isEmpty()) add(Line.Empty(s)) else here.forEach { add(Line.Video(it.id)) }
    }
    if (items.any { section(it) == Section.TONIGHT }) add(Line.Night())
}

/** The section a line at [index] stands in: that of the closest heading above it. */
private fun sectionAt(lines: List<Line>, index: Int) =
    lines.take(index + 1).filterIsInstance<Line.Head>().lastOrNull()?.section ?: Section.NOW

/**
 * Puts the queue in the order shown: [next] and [tonight] are the videos of those sections from top
 * to bottom. [now], when given, is compressed right away and whatever ran before waits behind it.
 */
private fun arrange(context: Context, next: List<Long>, tonight: List<Long>, now: Long? = null) {
    val store = Store.get(context)
    val running = store.get(Status.ENCODING).firstOrNull()?.takeIf { now != null && it.id != now }
    val urgent = listOfNotNull(now) + listOfNotNull(running?.id) + next.filter { it != now && it != running?.id }
    var toNight = false
    var position = 0L
    fun place(id: Long, isUrgent: Boolean) {
        val item = store.byId(id) ?: return
        position++
        if (id == running?.id) return
        // Finished parts only count with the settings they were made with.
        val spec = if (item.urgent != isUrgent && Encoder.parts(context, item) != null) {
            NightWorker.specFor(context, item).encode()
        } else {
            item.spec
        }
        val status = when {
            id == now -> Status.PLANNED
            // Moved out of "Compressing now" by hand: it stops and waits there.
            item.status == Status.ENCODING && item.urgent != isUrgent -> Status.PLANNED
            else -> item.status
        }
        if (item.urgent && !isUrgent) toNight = true
        store.save(item.copy(urgent = isUrgent, position = position, spec = spec, status = status))
    }
    urgent.forEach { place(it, true) }
    tonight.filter { it != now }.forEach { place(it, false) }
    // Last, so that the one to take its place is already first in line.
    running?.let {
        store.byId(it.id)?.let { item ->
            val spec = if (!item.urgent) NightWorker.specFor(context, item).encode() else item.spec
            store.save(item.copy(urgent = true, position = 2, spec = spec, status = Status.PLANNED))
        }
    }
    carryOn(context, night = toNight)
}

/** Makes sure something is working on what was just rearranged. */
private fun carryOn(context: Context, night: Boolean) {
    val app = context.applicationContext
    val store = Store.get(app)
    if (store.get(Status.PLANNED).any { it.urgent }) thread { Scheduler.ensureNow(app) }
    if (night && store.get(Status.PLANNED).any { !it.urgent }) Scheduler.startNight(app)
}

private class Ask(val title: String, val text: String, val yes: String, val run: () -> Unit)

/** Everything that waits, in the order it will happen. Drag to reorder, swipe to take out. */
@Composable
fun Queue(review: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val store = Store.get(context)
    val settings = remember { Settings(context) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val unchecked = items(Status.REVIEW)
    val queue = items(Status.PLANNED, Status.ENCODING, Status.PAUSED)
    val byId = queue.associateBy { it.id }
    val running by NightWorker.running.collectAsState()
    val check = rememberBatteryCheck()
    var effort by remember { mutableStateOf<String?>(null) }
    var asking by remember { mutableStateOf<Item?>(null) }
    var confirm by remember { mutableStateOf<Ask?>(null) }
    var removed by remember { mutableStateOf<Item?>(null) }
    // New videos join the list while it is looked at, and the older ones that follow are named.
    var looked by remember { mutableIntStateOf(0) }
    // Each waiting video shows its own effort and size, to be changed.
    var editing by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        looked++
        onPauseOrDispose { }
    }
    val plan by produceState<NightPlan?>(null, looked, queue.map { listOf(it.id, it.status, it.urgent, it.spec) }, unchecked.size, removed?.id) {
        value = withContext(Dispatchers.IO) {
            Media.scan(context)
            NightPlan.of(context)
        }
    }
    val later = plan?.later.orEmpty()
    var inspecting by rememberSaveable { mutableStateOf<Long?>(null) }
    inspecting?.let { Inspect(it) { inspecting = null } }
    // A waiting video opens like it does under Videos.
    var viewing by remember { mutableStateOf<Pair<Item, Video>?>(null) }
    viewing?.let { (opened, video) ->
        Preview(video, store.byId(opened.id), false, select = null, compress = { viewing = null; asking = opened }) { viewing = null }
    }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }

    fun tick(kind: Int) = view.performHapticFeedback(kind)

    // Finished parts of a removed video go only once there is no taking it back.
    fun forget() {
        removed?.let { Encoder.drop(context, it) }
        removed = null
    }
    LaunchedEffect(removed?.id) {
        if (removed != null) {
            delay(5_000)
            forget()
        }
    }
    DisposableEffect(Unit) { onDispose { removed?.let { Encoder.drop(context, it) } } }

    fun takeOut(item: Item) {
        forget()
        val fresh = store.byId(item.id) ?: return
        store.save(fresh.copy(status = Status.SKIPPED, note = "You removed it"))
        removed = fresh
    }

    fun undo() {
        val item = removed ?: return
        removed = null
        store.save(item.copy(status = if (item.status == Status.ENCODING) Status.PLANNED else item.status))
        carryOn(context, night = !item.urgent)
    }

    // While a video is held, the list shows where it would land, not what is stored.
    var held by remember { mutableStateOf<Long?>(null) }
    var moving by remember { mutableStateOf<List<Line>?>(null) }
    var offset by remember { mutableFloatStateOf(0f) }
    // The one before still has to stop, which takes a moment. The next one is shown as chosen meanwhile.
    val stopped = queuePaused()
    // How far the half-done ones are.
    val partly by produceState(emptyMap<Long, Int>(), queue) {
        value = withContext(Dispatchers.IO) {
            queue.mapNotNull { item -> Encoder.parts(context, item)?.takeIf { it.files.isNotEmpty() }?.let { item.id to it.files.size * 100 / it.total } }.toMap()
        }
    }
    val starting = if (stopped || queue.any { it.status == Status.ENCODING }) null else queue.firstOrNull { it.urgent && it.status == Status.PLANNED }?.id
    val shown = moving ?: lines(queue, starting)
    val list = rememberLazyListState()

    fun ids(order: List<Line>, wanted: Section) = order.indices
        .filter { order[it] is Line.Video && sectionAt(order, it) == wanted }
        .map { (order[it] as Line.Video).id }

    /** Swaps the held video with the line it is over now. */
    fun follow() {
        val order = moving ?: return
        val visible = list.layoutInfo.visibleItemsInfo
        val own = visible.firstOrNull { it.key == held } ?: return
        val from = order.indexOfFirst { it.key == held }
        // The list has not caught up with the last swap yet.
        // The title stands above the lines, so the list counts one further.
        if (own.index != from + 1) return
        val centre = own.offset + offset + own.size / 2f
        val over = visible.firstOrNull { it.key != held && centre > it.offset && centre < it.offset + it.size } ?: return
        val to = over.index - 1
        if (to <= 0 || to >= order.size || order[to] is Line.Night) return
        // Only pass a line once past its middle, or two lines would keep changing places.
        // A heading starts another section: going past one takes a firmer push.
        val crossing = order[to] is Line.Head
        val share = if (!crossing) 0.5f else if (to > from) 0.9f else 0.1f
        val line = over.offset + over.size * share
        if (if (to > from) centre < line else centre > line) return
        moving = order.toMutableList().apply { add(to, removeAt(from)) }
        val landed = if (to > from) over.offset + over.size - own.size else over.offset
        offset -= landed - own.offset
        tick(if (crossing) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK)
    }

    fun drop() {
        val id = held
        val order = moving
        held = null
        offset = 0f
        val item = id?.let { byId[it] }
        if (order == null || item == null) {
            moving = null
            return
        }
        val from = section(item)
        val to = sectionAt(order, order.indexOfFirst { it.key == id })
        // One that is starting is still first in line.
        val next = ids(order, Section.NOW).filter { it == starting && it != id } + ids(order, Section.NEXT)
        val tonight = ids(order, Section.TONIGHT)
        if (to != from) tick(HapticFeedbackConstants.CONFIRM)
        // Kept as dropped until it is stored, or until the question is answered.
        fun done() { moving = null }
        when {
            from == Section.NOW && to == Section.NOW -> done()
            from == Section.NOW -> confirm = Ask(
                "Stop compressing it?",
                "${item.name} moves to ${to.title.lowercase()}. The finished parts are kept.",
                "Move",
            ) { arrange(context, next, tonight) }
            to == Section.NOW -> {
                val other = queue.firstOrNull { it.status == Status.ENCODING }
                val start = {
                    check {
                        arrange(context, next, tonight, now = id)
                        Scheduler.resume(context)
                        Scheduler.resumeOne(context, id)
                    }
                }
                if (other == null) {
                    done()
                    start()
                } else {
                    confirm = Ask(
                        "Compress this one first?",
                        "${other.name} waits its turn again. Its finished parts are kept.",
                        "Switch",
                        start,
                    )
                }
            }
            else -> {
                arrange(context, next, tonight)
                done()
            }
        }
    }

    // Carries the list along when a video is held near its top or bottom.
    LaunchedEffect(held) {
        while (held != null) {
            val info = list.layoutInfo
            val own = info.visibleItemsInfo.firstOrNull { it.key == held }
            if (own != null) {
                val top = own.offset + offset
                val step = when {
                    top < info.viewportStartOffset + own.size -> -12f
                    top + own.size > info.viewportEndOffset - info.afterContentPadding - own.size -> 12f
                    else -> 0f
                }
                if (step != 0f) offset += list.scrollBy(step)
                follow()
            }
            delay(16)
        }
    }

    confirm?.let { ask ->
        AlertDialog(
            onDismissRequest = { confirm = null; moving = null },
            title = { Text(ask.title) },
            text = { Text(ask.text) },
            confirmButton = { TextButton(onClick = { confirm = null; moving = null; ask.run() }) { Text(ask.yes) } },
            dismissButton = { TextButton(onClick = { confirm = null; moving = null }) { Text("Cancel") } },
        )
    }
    asking?.let { item ->
        // The list does not know which videos are HDR, so the choice is always offered here.
        val isHdr by produceState(false, item.uri) {
            value = withContext(Dispatchers.IO) { runCatching { Media.probe(context, item.uri).let { p -> p.tenBit || p.hdr } }.getOrDefault(false) }
        }
        HowNow(listOf(Length(item.durationMs, item.width * item.height * item.fps, isHdr, item.width, item.height)), hdr = true, close = { asking = null }) { spec ->
            check {
                store.save(item.copy(urgent = true, status = Status.PLANNED, spec = spec.encode()))
                Scheduler.compressNow(context)
            }
        }
    }

    val open: (Item) -> Unit = { item ->
        if (item.status == Status.ENCODING || item.status == Status.PAUSED) inspecting = item.id else scope.launch {
            val video = Media.last?.firstOrNull { it.uri == item.uri }
                ?: withContext(Dispatchers.IO) { Media.library(context).firstOrNull { it.uri == item.uri } }
            if (video != null) viewing = item to video
            else Toast.makeText(context, "This video is no longer on the phone", Toast.LENGTH_SHORT).show()
        }
    }

    // The list runs on behind the dock, down to the edge of the screen.
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), list, PaddingValues(top = LocalTopSpace.current, bottom = LocalDockSpace.current + 8.dp)) {
            item("title") {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { Title("Queue") }
                        if (queue.any { it.status != Status.ENCODING && it.id != starting }) {
                            TextButton(onClick = { editing = !editing }) { Text(if (editing) "Done" else "Effort & resolution") }
                        }
                    }
                    if (queue.isEmpty() && unchecked.isEmpty() && later.isEmpty()) {
                        val go = LocalGo.current
                        Text("Nothing is waiting.")
                        Button(onClick = { go("library") }, Modifier.padding(top = 12.dp)) { Text("Pick videos") }
                        settings.lastResult?.let { Text("Last: $it", Modifier.padding(top = 8.dp)) }
                    }
                    // Part of the title's line of the list, so that dragging below counts as before.
                    AnimatedVisibility(stopped) {
                        Surface(Modifier.fillMaxWidth().padding(vertical = 8.dp), MaterialTheme.shapes.medium, MaterialTheme.colorScheme.secondaryContainer) {
                            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text("You paused the queue", style = MaterialTheme.typography.titleMedium)
                                    Text("Nothing is compressed until you resume.", style = MaterialTheme.typography.bodySmall)
                                }
                                Button(onClick = { tick(HapticFeedbackConstants.CONFIRM); Scheduler.resume(context) }) { Text("Resume") }
                            }
                        }
                    }
                    QualityTestRow()
                    if (unchecked.isNotEmpty()) ToCheck(unchecked, review)
                }
            }
            if (queue.isNotEmpty()) items(shown, key = { it.key }) { line ->
                when (line) {
                    is Line.Head -> Column(Modifier.animateItem()) {
                        if (line.section != Section.NOW) HorizontalDivider(Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            // Follows a video along while it is dragged. Held back ones take no time.
                            val here = ids(shown, line.section).filter { byId[it]?.status != Status.PAUSED }
                            val times = here.map { id -> running?.takeIf { it.id == id }?.secondsLeft(now) ?: plan?.times?.get(id) }
                            Total(line.section.title, times.filterNotNull().takeIf { it.isNotEmpty() && it.size == times.size }?.sum(), Modifier.weight(1f))
                            if (line.section == Section.NEXT && queue.any { it.urgent }) {
                                TextButton(onClick = { Scheduler.finishTonight(context) }) { Text("All to tonight") }
                            }
                        }
                    }
                    is Line.Empty -> Text(
                        line.section.empty, Modifier.animateItem().fillMaxWidth().padding(start = 4.dp, bottom = 12.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    is Line.Night -> Column(Modifier.animateItem().padding(top = 8.dp)) {
                        val tonight = queue.filter { section(it) == Section.TONIGHT && it.status == Status.PLANNED }
                        Text(if (stopped) "The queue is paused. Nothing starts until you resume." else if (Night.isNow(context)) Night.waiting(context) else "Starts from ${settings.plugInTime}, when the phone is charging and left alone.", style = MaterialTheme.typography.bodySmall)
                        plan?.let { p ->
                            val over = p.own.size - p.fits
                            val text = when {
                                p.work == null -> null
                                over > 0 -> "More than fits before ${p.until}: the last ${if (over == 1) "one carries" else "$over carry"} on the next night."
                                else -> "The whole night is ${duration(p.work)} of work, with room for ${duration(p.room)} before ${p.until}."
                            }
                            if (text != null) Text(text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall)
                        }
                        if (settings.softwareAtNight) {
                            Chips(listOf<Pair<String?, String>>(null to "Usual (${settings.effort.replaceFirstChar { it.uppercase() }})") + EFFORTS.map { it to it }, effort, Modifier.edgeToEdge(), EDGE) { picked ->
                                effort = picked
                                tonight.forEach {
                                    val spec = picked?.let { e -> settings.spec(true).copy(effort = e, crf = settings.crfFor(e)) }
                                    store.save(it.copy(spec = spec?.encode()))
                                }
                            }
                        }
                        Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                Scheduler.resume(context)
                                Scheduler.startNight(context)
                                Notifications.cancelEvening(context)
                                Toast.makeText(context, "Will start once charging and idle", Toast.LENGTH_LONG).show()
                            }) { Text("Compress tonight") }
                            TextButton(onClick = { Night.declined(context, true); Scheduler.stopNight(context); Notifications.cancelEvening(context) }) { Text("Not tonight") }
                        }
                    }
                    is Line.Video -> {
                        val item = byId[line.id] ?: return@items
                        val lifted = held == item.id
                        val active = running?.takeIf { it.id == item.id && item.status == Status.ENCODING }
                        val state = when {
                            item.status == Status.PAUSED -> "Paused by you"
                            stopped -> "Queue paused"
                            active != null -> "Compressing" + (active.secondsLeft(now)?.let { ", ${duration(it)} left" } ?: "")
                            item.id == starting || item.status == Status.ENCODING -> "Starting…"
                            // Read with [now], so the reason follows the phone.
                            else -> now.let { Night.why(context, item.urgent, running != null) }
                        }.let { said ->
                            partly[item.id]?.takeIf { active == null }?.let { "$it % done · $said" } ?: said
                        }
                        val place = if (lifted) {
                            Modifier.zIndex(1f).graphicsLayer { translationY = offset }.edgeToEdge()
                                .graphicsLayer { shadowElevation = 12f }
                        } else {
                            Modifier.animateItem().edgeToEdge()
                        }
                        val grip by rememberUpdatedState(item)
                        val start by rememberUpdatedState({
                            if (held == null) {
                                held = grip.id
                                moving = lines(queue, starting)
                                offset = 0f
                                tick(HapticFeedbackConstants.LONG_PRESS)
                            }
                        })
                        val move by rememberUpdatedState({ dy: Float -> offset += dy; follow() })
                        val end by rememberUpdatedState({ drop() })
                        // A row can leave the list while held, for instance when its video is done. Put it down then.
                        DisposableEffect(item.id) { onDispose { if (held == item.id) end() } }
                        // The one in progress keeps what it is being made with.
                        val tunable = editing && item.status != Status.ENCODING && item.id != starting
                        Swipe(
                            // Sliding a slider must not take the video out.
                            place, enabled = held == null && !editing,
                            armed = { tick(HapticFeedbackConstants.CONFIRM) },
                            away = {
                                if (item.status == Status.ENCODING) {
                                    confirm = Ask("Remove it from the queue?", "${item.name} stops being compressed.", "Remove") { takeOut(item) }
                                    false
                                } else {
                                    takeOut(item)
                                    true
                                }
                            },
                        ) {
                            Column(Modifier.background(if (lifted) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.background)) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable(onClickLabel = "Open") { open(item) }
                                    .padding(horizontal = EDGE, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    Modifier.size(width = 32.dp, height = 56.dp).pointerInput(item.id) {
                                        detectDragGestures(
                                            onDragStart = { start() },
                                            onDragEnd = { end() },
                                            onDragCancel = { end() },
                                        ) { change, amount -> change.consume(); move(amount.y) }
                                    },
                                    Alignment.CenterStart,
                                ) {
                                    Icon(painterResource(R.drawable.ic_drag), "Drag to move", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                QueuePicture(item, active?.done, stopped)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    // One being compressed says itself how long it still takes.
                                    // What it is doing or waiting for has a line of its own.
                                    state?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                    Facts(size(item.size), plan?.times?.get(item.id).takeIf { active == null })
                                    if (item.id == starting) LinearProgressIndicator(Modifier.padding(vertical = 6.dp).fillMaxWidth().height(3.dp))
                                    // Only what is most often wanted here; the rest is behind the dots.
                                    if (!editing) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        fun press(run: () -> Unit): () -> Unit = { tick(HapticFeedbackConstants.CONFIRM); run() }
                                        when {
                                            item.status == Status.ENCODING -> Action("Pause", press { Scheduler.pauseOne(context, item.id) })
                                            item.status == Status.PAUSED -> Action("Resume", press { Scheduler.resumeOne(context, item.id) })
                                            !item.urgent -> Action("Compress now", press { asking = item })
                                        }
                                        if (item.urgent) Action("To tonight", press { Scheduler.finishTonight(context, item.id) })
                                    }
                                }
                                val paused = item.status == Status.PAUSED
                                val here = section(item)
                                fun others(wanted: Section) = ids(lines(queue), wanted).filter { it != item.id }
                                More(
                                    listOfNotNull(
                                        ("Compress now" to { asking = item }).takeIf { !item.urgent && item.status != Status.ENCODING },
                                        ("Move to tonight" to { Scheduler.finishTonight(context, item.id) }).takeIf { item.urgent },
                                        ("Move to top" to {
                                            val next = if (here == Section.NEXT) listOf(item.id) + others(Section.NEXT) else others(Section.NEXT)
                                            val tonight = if (here == Section.TONIGHT) listOf(item.id) + others(Section.TONIGHT) else others(Section.TONIGHT)
                                            arrange(context, next, tonight)
                                        }).takeIf { here != Section.NOW },
                                        (if (paused) "Resume" to { Scheduler.resumeOne(context, item.id) }
                                        else "Pause this video" to { Scheduler.pauseOne(context, item.id) }),
                                        "Remove" to { takeOut(item) },
                                    ),
                                )
                            }
                            AnimatedVisibility(tunable) {
                                Tune(item, settings, Modifier.padding(start = EDGE + 32.dp, end = EDGE + 12.dp, bottom = 8.dp)) { spec ->
                                    tick(HapticFeedbackConstants.CLOCK_TICK)
                                    store.byId(item.id)?.takeIf { it.status != Status.ENCODING }
                                        ?.let { store.save(it.copy(spec = spec.encode())) }
                                }
                            }
                            }
                        }
                    }
                }
            }
            if (later.isNotEmpty()) {
                item("after") {
                    Column(Modifier.animateItem()) {
                        HorizontalDivider(Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Total(if (queue.isEmpty()) "Tonight" else if (plan?.work != null) "Also tonight" else "After that", plan?.laterTimes?.takeIf { it.isNotEmpty() }?.sum())
                        }
                        Text(
                            when {
                                plan?.work == null -> "Older videos from your folders, newest first" + if (queue.isEmpty()) "." else ", when the ones above are done."
                                queue.isEmpty() -> "Older videos that should fit before ${plan?.until}."
                                else -> "Older videos that should still fit before ${plan?.until}, when the ones above are done."
                            },
                            Modifier.padding(start = 4.dp, bottom = 8.dp),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                itemsIndexed(later, key = { _, it -> "later-${it.uri}" }) { index, item ->
                    Row(Modifier.animateItem().fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.width(32.dp))
                        // Not in the queue yet, so without the waves of those that are.
                        QueuePicture(item.copy(status = Status.SKIPPED), null)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Facts(size(item.size), plan?.laterTimes?.getOrNull(index))
                            Action("To tonight") {
                                tick(HapticFeedbackConstants.CONFIRM)
                                Media.promote(context, item)
                            }
                        }
                    }
                }
            }
        }
        AnimatedVisibility(removed != null, Modifier.align(Alignment.BottomCenter).padding(bottom = LocalDockSpace.current)) {
            Surface(color = MaterialTheme.colorScheme.inverseSurface, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Removed from the queue", Modifier.weight(1f))
                    TextButton(onClick = { undo() }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)) { Text("Undo") }
                }
            }
        }
    }
}

/** One video's effort and size, side by side. Further right is slower work and more picture. */
@Composable
internal fun Tune(item: Item, settings: Settings, modifier: Modifier, changed: (Spec) -> Unit) {
    val context = LocalContext.current
    val spec = NightWorker.specFor(context, item)
    val short = minOf(item.width, item.height)
    val sizes = SMALLER.filter { it < short * 0.95f }.sorted() + 0
    val size = sizes.indexOf(spec.shortSide).takeIf { it >= 0 } ?: sizes.lastIndex
    val effort = if (spec.software) EFFORTS.indexOf(spec.effort) + 1 else 0
    // What was made better than usual by hand stays that much better.
    fun set(software: Boolean, wanted: String, shortSide: Int) {
        fun usual(s: Spec) = s.outputSize(item.width, item.height).let { (w, h) -> settings.crfFor(s.effort, Size.of(minOf(w, h))) }
        val offset = if (spec.auto) 0f else spec.crf - usual(spec)
        val next = spec.copy(software = software, effort = wanted, shortSide = shortSide)
        changed(next.copy(crf = usual(next) + offset, auto = offset == 0f))
    }
    // Callers keep it in from the screen's edges, where a drag means "back" to Android.
    Column(modifier) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Dial(Modifier.weight(1f), effort, EFFORTS.size + 1, { if (it == 0) "Video chip" else EFFORTS[it - 1].replaceFirstChar(Char::uppercase) }) {
                set(it > 0, if (it == 0) spec.effort else EFFORTS[it - 1], spec.shortSide)
            }
            Dial(Modifier.weight(1f), size, sizes.size, { sizes[it].let { s -> if (s == 0) "${short}p, as it is" else if (s == 2160) "4K" else "${s}p" } }) {
                set(spec.software, spec.effort, sizes[it])
            }
        }
        if (Encoder.parts(context, item)?.files?.isNotEmpty() == true) {
            Text("A change starts this one over.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A slider over [count] choices, named above it while it is moved, stored when let go. */
@Composable
private fun Dial(modifier: Modifier, at: Int, count: Int, name: (Int) -> String, picked: (Int) -> Unit) = Column(modifier) {
    var place by remember(at, count) { mutableFloatStateOf(at.toFloat()) }
    val here = place.roundToInt().coerceIn(0, count - 1)
    Text(name(here), style = MaterialTheme.typography.labelMedium, maxLines = 1)
    Slider(
        place, { place = it },
        Modifier.systemGestureExclusion().semantics { stateDescription = name(here) },
        enabled = count > 1,
        valueRange = 0f..(count - 1).coerceAtLeast(1).toFloat(),
        steps = (count - 2).coerceAtLeast(0),
        onValueChangeFinished = {
            place = place.roundToInt().toFloat()
            val chosen = place.roundToInt().coerceIn(0, count - 1)
            if (chosen != at) picked(chosen)
        },
    )
}

/** What a row says about its video, with its working time small behind it. */
@Composable
private fun Facts(text: String, seconds: Long?) = Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    val colour = MaterialTheme.colorScheme.onSurfaceVariant
    Text(text, Modifier.weight(1f, fill = false).alignByBaseline(), style = MaterialTheme.typography.bodyMedium, color = colour)
    if (seconds != null) Text(duration(seconds).removePrefix("about "), Modifier.alignByBaseline(), style = MaterialTheme.typography.labelSmall, color = colour, maxLines = 1)
}

/** A section's name with the time its videos take together. */
@Composable
private fun Total(title: String, seconds: Long?, modifier: Modifier = Modifier) = Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(title, Modifier.alignByBaseline(), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    if (seconds != null) {
        Text(duration(seconds), Modifier.alignByBaseline(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The room every page keeps at its sides. */
private val EDGE = 16.dp

/** Reaches out to both screen edges, so a highlighted row does not stop short of them. */
private fun Modifier.edgeToEdge() = layout { measurable, constraints ->
    val out = EDGE.roundToPx()
    val row = measurable.measure(constraints.copy(minWidth = constraints.maxWidth + out * 2, maxWidth = constraints.maxWidth + out * 2))
    layout(constraints.maxWidth, row.height) { row.place(-out, 0) }
}

/** Finished videos nobody has looked at yet: the first few, and the way to all of them. */
@Composable
private fun ToCheck(items: List<Item>, review: () -> Unit) = Column(Modifier.padding(bottom = 4.dp)) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("To check", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        TextButton(onClick = review) { Text(if (items.size > 1) "Review all ${items.size}" else "Review") }
    }
    items.take(3).forEach { item ->
        Row(
            Modifier.edgeToEdge().fillMaxWidth().clickable(onClickLabel = "Review", onClick = review).padding(horizontal = EDGE, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(32.dp))
            // Nothing left to count: no ring and no percentage, only a tick on the picture.
            QueuePicture(item, null)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "Done, saves ${size(item.size - item.outputSize)}",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    HorizontalDivider(Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

/**
 * A row that can be pushed aside to the left to take it out. It drags behind the finger, so that
 * nothing leaves by accident.
 */
@Composable
private fun Swipe(modifier: Modifier, enabled: Boolean, armed: () -> Unit, away: () -> Boolean, content: @Composable () -> Unit) {
    var width by remember { mutableIntStateOf(1) }
    val x = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var pushed by remember { mutableFloatStateOf(0f) }
    fun far() = -pushed > width * 0.6f
    Box(modifier.onSizeChanged { width = it.width }) {
        if (x.value < 0f) {
            Box(
                Modifier.matchParentSize().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.errorContainer).padding(end = 20.dp),
                Alignment.CenterEnd,
            ) { Text("Remove", color = MaterialTheme.colorScheme.onErrorContainer) }
        }
        Box(
            Modifier.offset { IntOffset(x.value.roundToInt(), 0) }.draggable(
                rememberDraggableState { dx ->
                    val before = far()
                    pushed = (pushed + dx).coerceAtMost(0f)
                    // Past the line it gives way and follows the finger again.
                    if (far() && !before) armed()
                    val to = if (far()) pushed * 0.85f else pushed * 0.5f
                    scope.launch { x.snapTo(to) }
                },
                Orientation.Horizontal,
                enabled = enabled,
                onDragStarted = { pushed = 0f },
                onDragStopped = {
                    if (far() && away()) x.animateTo(-width.toFloat()) else x.animateTo(0f)
                    pushed = 0f
                },
            ),
        ) { content() }
    }
}

/** A small button under a queued video. */
@Composable
private fun Action(text: String, press: () -> Unit) = Surface(
    onClick = press, shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.secondaryContainer,
) { Text(text, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelMedium) }
