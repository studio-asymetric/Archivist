package app.archivist

import androidx.compose.foundation.lazy.rememberLazyListState
import android.text.format.DateUtils
import android.provider.MediaStore
import android.os.Build
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalView
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private var screen by mutableStateOf("home")

    override fun onStart() {
        super.onStart()
        // Opening the app gives it Android's daily allowance for long work back.
        Settings(this).longModeAgain = 0
        Settings(this).longNowAgain = 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A change of theme builds the screen anew; stay on the same page then.
        screen = savedInstanceState?.getString("screen") ?: intent.getStringExtra("screen") ?: "home"
        val app = applicationContext
        fileWork.launch { Replacer.recover(app); Replacer.markEarlier(app); Replacer.purge(app) }
        if (Settings(this).setupDone) {
            Scheduler.scheduleEvening(this)
            ChargeWorker.schedule(this)
        }

        setContent {
            ArchivistTheme {
                var setup by remember { mutableStateOf(!Settings(app).setupDone) }
                // The quality test opens over whatever page asked for it, and closes back to it.
                var testing by rememberSaveable { mutableStateOf(false) }
                val go = { to: String -> if (to == "test") testing = true else screen = to }
                LaunchedEffect(screen) {
                    if (screen == "test") {
                        testing = true
                        screen = "home"
                    }
                }
                if (testing && !setup) QualityTestPage { testing = false }
                BackHandler(enabled = !setup && screen != "home") {
                    screen = Place.of(screen).screens[0].takeIf { it != screen } ?: "home"
                }
                // Pages further inside a place have their own way back, so header and dock make room.
                val inside = Place.inside(screen)
                val header = rememberHeaderScroll()
                LaunchedEffect(screen, setup) { header.show() }
                val dock = !setup && !inside
                // The app's name belongs to the home screen only.
                val named = !setup && screen == "home"
                // Asked on every opening; a failed check stays silent.
                var update by remember { mutableStateOf<Update?>(null) }
                LaunchedEffect(Phone.returns) { update = withContext(Dispatchers.IO) { Updates.check(app, opened = true) } }
                // Not during setup, and not while someone is deciding about videos.
                val notice = update?.takeIf { dock && Place.of(screen) != Place.REVIEW }
                var panelHeight by remember { mutableStateOf(0.dp) }
                val density = LocalDensity.current
                val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + if (named) HEADER else 0.dp
                val backdrop = rememberBackdrop()
                val page = MaterialTheme.colorScheme.background
                Surface(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalGo provides go, LocalDockSpace provides if (dock) DOCK_SPACE + bottom + (if (notice != null) panelHeight else 0.dp) else 0.dp, LocalTopSpace provides top) {
                        Column(
                            Modifier.fillMaxSize().backdrop(backdrop, page).padding(bottom = if (dock) 0.dp else bottom).imePadding()
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                                .padding(horizontal = 16.dp).nestedScroll(header),
                        ) {
                            if (setup) {
                                SettingsScreen(first = true) { setup = false; screen = "home" }
                            } else {
                                AnimatedContent(
                                    screen, Modifier.fillMaxSize(),
                                    // The new page arrives at once, without moving; the old one is out of its way.
                                    transitionSpec = { (fadeIn(quick(180)) togetherWith fadeOut(quick(70))) using null },
                                    contentKey = { if (it == "tonight") "queue" else it }, label = "page",
                                ) { page ->
                                    // Each page keeps its own room at the top while it fades, so nothing shifts.
                                    val room = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + if (page == "home") HEADER else 0.dp
                                    CompositionLocalProvider(LocalTopSpace provides room) {
                                        when (page) {
                                            "settings" -> SettingsScreen(first = false, back = { screen = "home" }) {}
                                            "queue", "tonight" -> Queue { screen = "review" }
                                            "library", "older" -> Library(page == "older", { screen = "settings" }) { screen = "queue" }
                                            "review", "history" -> {
                                                val title: @Composable () -> Unit = {
                                                    Column {
                                                        Title("Review")
                                                        Halves("To check", "History", page == "history") { screen = if (it) "history" else "review" }
                                                        Spacer(Modifier.height(8.dp))
                                                    }
                                                }
                                                if (page == "history") History(title) { go("settings") } else Review(title)
                                            }
                                            else -> Home(go)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Box { Header(header, name = named) { screen = "settings" } }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            // What it showed stays on it while it slides away.
                            val shown = remember { mutableStateOf<Update?>(null) }
                            if (notice != null) shown.value = notice
                            AnimatedVisibility(
                                notice != null,
                                enter = fadeIn(quick(320, 300)) + slideInVertically(quick(320, 300)) { it / 2 },
                                exit = fadeOut(quick(140)) + slideOutVertically(quick(140)) { it / 2 },
                            ) {
                                shown.value?.let {
                                    val measured = Modifier.onSizeChanged { size -> panelHeight = with(density) { size.height.toDp() } }
                                    UpdatePanel(it, backdrop, measured) {
                                        Installer.letGo()
                                        Updates.dismiss(app, it)
                                        update = null
                                    }
                                }
                            }
                            AnimatedVisibility(dock, enter = slideInVertically(quick(240)) { it }, exit = slideOutVertically(quick(160)) { it }) { Dock(screen, backdrop, go) }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Phone.returns++
        Notifications.tidy(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("screen", screen)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        screen = intent.getStringExtra("screen") ?: "home"
    }
}

@Composable
private fun Home(go: (String) -> Unit) {
    val context = LocalContext.current
    val queue = items(Status.PLANNED, Status.ENCODING, Status.PAUSED)
    val review = items(Status.REVIEW, Status.REPLACING)
    val done = items(Status.DONE)
    val scope = rememberCoroutineScope()
    var older by remember { mutableStateOf(0) }
    var confirmPurge by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        older = withContext(Dispatchers.IO) {
            Media.scan(context)
            val settings = Settings(context)
            val store = Store.get(context)
            val watched = settings.folders
            Media.library(context).count {
                Rules.isWatched(it.folder, watched) && it.supported && store.byUri(it.uri) == null &&
                    Rules.isAboveThreshold(it.size, it.durationMs, it.width, it.height, 30f, settings.browseThreshold)
            }
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(top = LocalTopSpace.current + 8.dp, bottom = LocalDockSpace.current), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NightCard()
        Status()
        AcceptChanged()
        MarkEarlier()
        Appearing(review.size.takeIf { it > 0 }) { count ->
            Button(onClick = { go("review") }, modifier = Modifier.fillMaxWidth()) {
                Text(if (count == 1) "Check 1 finished video" else "Check $count finished videos")
            }
        }
        // At once what is in the queue, then what the night should really manage.
        val plan by produceState<NightPlan?>(null, queue.map { listOf(it.id, it.status, it.urgent, it.spec) }, review.size, older) {
            value = withContext(Dispatchers.IO) { NightPlan.of(context) }
        }
        val stopped = queuePaused()
        val tonight = plan?.tonight?.size ?: queue.count { !it.urgent && it.status != Status.PAUSED }
        Link(R.drawable.ic_queue, "Queue", if (stopped) "Paused by you" else if (tonight == 0) "Nothing planned for tonight" else "$tonight tonight, from ${Settings(context).plugInTime}") { go("queue") }
        Appearing(older.takeIf { it > 0 }) { Link(R.drawable.ic_older, "Older videos", "$it could be compressed") { go("older") } }

        val kept = done.filter { it.backup != null }
        val waiting = queue.filter { it.status != Status.PAUSED }
        val finished = review + done
        Panel {
            Column(Modifier.fillMaxWidth().dots().padding(16.dp)) {
                // Nothing is freed until the user has said yes, so the two are never added up.
                val ready = review.sumOf { it.size - it.outputSize }.coerceAtLeast(0)
                val freed = done.filter { it.backup == null }.sumOf { it.size - it.outputSize }
                Text(if (review.isNotEmpty()) "Ready to free" else "Space freed", style = MaterialTheme.typography.titleMedium)
                // Counts up to the new number rather than switching to it.
                val shown by animateFloatAsState((if (review.isNotEmpty()) ready else freed).toFloat(), tween(900), label = "saved")
                Text(size(shown.toLong()), style = MaterialTheme.typography.displaySmall)
                if (review.isNotEmpty()) {
                    Text("Once you check them under Review." + if (freed > 0) " Freed so far: ${size(freed)}." else "", style = MaterialTheme.typography.bodyMedium)
                }
                if (waiting.isNotEmpty()) {
                    val count = if (waiting.size == 1) "1 video waiting" else "${waiting.size} videos waiting"
                    // Guessed from what finished videos on this phone came down to; no guess before the first.
                    val share = finished.takeIf { it.isNotEmpty() }?.let { f -> f.sumOf { it.size - it.outputSize }.toDouble() / f.sumOf { it.size } }
                    Text(
                        count + (share?.let { ", about ${size((waiting.sumOf { it.size } * it).toLong())} to save" } ?: ""),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        if (kept.isNotEmpty()) {
            val until = kept.maxOf { it.replacedAt } + Settings(context).keepOriginalDays * 86_400_000L
            Text("${size(kept.sumOf { it.size })} more is freed when kept originals are deleted, by ${DateFormat.getDateInstance().format(Date(until))}.")
            if (StatFs(context.filesDir.path).availableBytes < 5_000_000_000) {
                OutlinedButton(onClick = { confirmPurge = true }) { Text("Storage is low. Delete kept originals now") }
            }
        }
        SkipPopup()
        UpdateCard {}
    }
    if (confirmPurge) {
        AlertDialog(
            onDismissRequest = { confirmPurge = false },
            title = { Text("Delete kept originals?") },
            text = { Text("The compressed videos stay. You will no longer be able to restore the originals.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPurge = false
                    scope.launch(Dispatchers.IO) { Replacer.purge(context, Long.MAX_VALUE) }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmPurge = false }) { Text("Keep them") } },
        )
    }
}

/** Originals are never deleted for a video that changed afterwards, unless the user says so. */
@Composable
private fun AcceptChanged() {
    val context = LocalContext.current
    var rounds by remember { mutableStateOf(0) }
    var waiting by remember { mutableStateOf(emptyList<Item>()) }
    LaunchedEffect(rounds) { waiting = fileWork.async { Replacer.changed(context) }.await() }
    Appearing(waiting.size.takeIf { it > 0 }) { count ->
        Panel {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (count == 1) "1 video changed after replacing" else "$count videos changed after replacing", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Their originals are still kept. If they play as they should, accept them; the originals are then deleted as usual.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    waiting.take(5).joinToString("\n") { it.name } + if (count > 5) "\nand ${count - 5} more" else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = {
                    val items = waiting
                    fileWork.launch { Replacer.accept(context, items) }
                    rounds++
                }) { Text("Accept them") }
            }
        }
    }
}

/** Where Android wants a yes before writing to videos: asks once for the ones compressed earlier. */
@Composable
private fun MarkEarlier() {
    val context = LocalContext.current
    val write = rememberWriteRequest()
    var rounds by remember { mutableStateOf(0) }
    var waiting by remember { mutableStateOf(emptyList<Item>()) }
    // In line behind the marking that needs no asking.
    // With "media management" allowed Android does not ask, so there is nothing to ask here either.
    val silent = Build.VERSION.SDK_INT >= 31 && MediaStore.canManageMedia(context)
    fun note() = write(waiting.take(2000)) {
        fileWork.launch {
            Replacer.markEarlier(context)
            Replacer.tag(context, it)
        }
        rounds++
    }
    LaunchedEffect(rounds) {
        waiting = fileWork.async { Replacer.unmarked(context) + Replacer.untagged(context) }.await()
        // Once: what is still waiting after that is left for the next time the app is opened.
        if (silent && rounds == 0 && waiting.isNotEmpty()) note()
    }
    Appearing(waiting.size.takeIf { it > 0 && !silent }) { count ->
        Panel {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val small = Settings(context).tagSmall
                val kind = if (small) "finished" else "compressed"
                Text(if (count == 1) "Mark 1 $kind video" else "Mark $count $kind videos", style = MaterialTheme.typography.titleMedium)
                Text(
                    (if (small) "Compressed, or not worth it. " else "") +
                        "A tiny note at the end of each file, so Archivist leaves it alone, even after a new install.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = { note() }) { Text("Mark them") }
            }
        }
    }
}

/** A row that opens another page. */
@Composable
private fun Link(icon: Int, title: String, text: String, open: () -> Unit) {
    Panel(onClick = open) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.padding(end = 14.dp).size(44.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) { Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.primary) }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
            // Says "there is more behind this".
            Icon(painterResource(R.drawable.ic_next), null, Modifier.padding(start = 8.dp), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

/** What is happening right now, or how the last video ended. */
@Composable
private fun Status() {
    val context = LocalContext.current
    val running by NightWorker.running.collectAsState()
    val waiting = items(Status.PLANNED, Status.ENCODING)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    val active = running
    val last by NightWorker.finished.collectAsState()
    val store = Store.get(context)
    val view = LocalView.current
    val go = LocalGo.current
    LaunchedEffect(last) { if (last?.fresh(System.currentTimeMillis()) == true) view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
    // A video that has just finished stays for a moment, with what it saved.
    val justDone = last?.takeIf { it.fresh(now) }?.let { store.byId(it.id) }?.takeIf { it.status == Status.REVIEW }
    val paused = items(Status.PAUSED)
    val stopped = queuePaused()
    var inspecting by rememberSaveable { mutableStateOf<Long?>(null) }
    inspecting?.let { Inspect(it) { inspecting = null } }
    // What a tap opens: the video being worked on, else one that was paused.
    val open = active?.id ?: paused.firstOrNull()?.id
    Panel(Modifier.clip(MaterialTheme.shapes.medium).clickable(enabled = open != null || justDone != null) {
        // A finished video leads on to its check.
        if (justDone != null) go("review") else inspecting = open
    }) {
        AnimatedContent(
            if (justDone != null) "done" else if (active != null) "working" else "idle",
            transitionSpec = { fadeIn(quick(200, 40)) togetherWith fadeOut(quick(90)) }, label = "status",
        ) { state ->
            // What is on its way out keeps showing what it showed.
            val shownActive = remember { mutableStateOf(active) }.also { if (active != null) it.value = active }.value
            val shownDone = remember { mutableStateOf(justDone) }.also { if (justDone != null) it.value = justDone }.value
            Column(Modifier.fillMaxWidth()) {
                // The waves run while something is being compressed.
                if (state == "working") {
                    Box(Modifier.fillMaxWidth().height(112.dp), contentAlignment = Alignment.Center) {
                        WorkingField(Modifier.matchParentSize(), seed = ((shownActive?.id ?: 17L) % 997).toFloat())
                        WorkingDots(Modifier.matchParentSize(), seed = ((shownActive?.id ?: 17L) % 997).toFloat())
                    }
                }
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state == "done" && shownDone != null) {
                        Text("Done. Saves ${size(shownDone.size - shownDone.outputSize)}", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                        Text("${shownDone.name} · ${size(shownDone.size)} → ${size(shownDone.outputSize)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LinearProgressIndicator(progress = { 1f }, modifier = Modifier.fillMaxWidth())
                        Text("Tap to check it", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    } else if (state == "working" && shownActive != null) {
                        Text(shownActive.headline(Encoder.hot, now), style = MaterialTheme.typography.titleMedium)
                        if (shownActive.still > 0) Text(Stall.ADVICE, style = MaterialTheme.typography.bodySmall)
                        if (shownActive.secondsLeft(now) == null) Calculating()
                        Text(shownActive.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val progress by animateFloatAsState(shownActive.done, tween(900, easing = LinearEasing), label = "progress")
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Text("Tap to look inside", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    } else {
                        val title = when {
                            stopped -> "You paused the queue"
                            waiting.any { it.urgent } -> "Starting…"
                            waiting.isEmpty() && paused.isNotEmpty() -> "Paused by you. Tap to look inside."
                            waiting.isNotEmpty() -> now.let { Night.why(context, false, false) }
                            else -> "Nothing is being compressed"
                        }
                        Text(title, style = MaterialTheme.typography.titleMedium)
                        if (stopped) Button(onClick = { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM); Scheduler.resume(context) }) { Text("Resume") }
                        if (!stopped && waiting.any { !it.urgent } && Night.isNow(context)) Text(Night.waiting(context), style = MaterialTheme.typography.bodyMedium)
                        Settings(context).lastResult?.let { Text("Last: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
    }
}

/** Grows into place when there is something to show, and folds away when there no longer is. */
@Composable
private fun <T : Any> Appearing(value: T?, content: @Composable (T) -> Unit) {
    val kept = remember { mutableStateOf(value) }
    if (value != null) kept.value = value
    // Gone entirely when hidden, so it leaves no gap between its neighbours.
    val state = remember { MutableTransitionState(value != null) }
    state.targetState = value != null
    if (state.currentState || state.targetState) {
        AnimatedVisibility(state, enter = expandVertically(quick(240)) + fadeIn(quick(180)), exit = shrinkVertically(quick(180)) + fadeOut(quick(110))) { kept.value?.let { content(it) } }
    }
}

@Composable
private fun History(title: @Composable () -> Unit, settings: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var sort by remember { mutableStateOf(Settings(context).historySort) }
    val found = items(Status.DONE, Status.RESTORING, Status.RESTORED, Status.REJECTED, Status.SKIPPED)
    val all = remember(found, sort) {
        sortHistory(found, sort) { Past(it.id, it.compressedAt, if (it.status == Status.DONE) it.size - it.outputSize else 0, it.name) }
    }
    val list = rememberLazyListState()
    val write = rememberWriteRequest()
    LaunchedEffect(all.size) { Notifications.seenHistory(context) }
    val scope = rememberCoroutineScope()
    val check = rememberBatteryCheck()
    var viewing by remember { mutableStateOf<Pair<Item, Video>?>(null) }
    var asking by remember { mutableStateOf<Item?>(null) }
    viewing?.let { (opened, video) ->
        val store = Store.get(context)
        Preview(video, store.byId(opened.id), false, select = null, compress = { viewing = null; asking = opened }, close = { viewing = null }, settings = settings)
    }
    asking?.let { item ->
        HowNow(listOf(Length(item.durationMs, item.width * item.height * item.fps, false, item.width, item.height)), hdr = true, close = { asking = null }) { spec ->
            check {
                Store.get(context).save(item.copy(urgent = true, status = Status.PLANNED, spec = spec.encode(), note = null))
                Scheduler.compressNow(context)
            }
        }
    }
    val open: (Item) -> Unit = { item ->
        scope.launch {
            val video = Media.last?.firstOrNull { it.uri == item.uri }
                ?: withContext(Dispatchers.IO) { Media.library(context).firstOrNull { it.uri == item.uri } }
            if (video != null) viewing = item to video
            else Toast.makeText(context, "This video is no longer on the phone", Toast.LENGTH_SHORT).show()
        }
    }
    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(top = LocalTopSpace.current, bottom = LocalDockSpace.current)) {
            item {
                title()
                if (all.size > 1) Chips(HistorySort.entries.map { it to it.label }, sort, Modifier.fillMaxWidth()) {
                    sort = it
                    Settings(context).historySort = it
                    // Start from the top of the new order, not wherever the first row went.
                    scope.launch { list.scrollToItem(0) }
                }
                if (all.isEmpty()) {
                    val go = LocalGo.current
                    Text("Nothing here yet.")
                    Button(onClick = { go("library") }, Modifier.padding(top = 12.dp)) { Text("Pick videos") }
                }
            }
            items(all, key = { it.id }) { item ->
                val text = when (item.status) {
                    Status.DONE -> "Replaced, ${size(item.size)} → ${size(item.outputSize)}"
                    Status.RESTORED -> "Original restored"
                    Status.RESTORING -> item.note ?: "Putting the original back"
                    Status.REJECTED -> "You kept the original"
                    else -> item.note ?: "Skipped"
                }
                Row(Modifier.animateItem().fillMaxWidth().clickable(onClickLabel = "Open") { open(item) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Thumbnail(item.uri, Modifier.size(56.dp).clip(RoundedCornerShape(6.dp)))
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(item.name)
                        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (item.compressedAt > 0) Text(
                            DateUtils.formatDateTime(context, item.compressedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                        if ((item.status == Status.DONE || item.status == Status.RESTORING) && item.backup != null) {
                            val unfinished = item.status == Status.RESTORING
                            TextButton(onClick = {
                                write(listOf(item)) {
                                    fileWork.launch {
                                        runCatching { if (unfinished) Replacer.recover(context) else Replacer.restore(context, item) }
                                            .onFailure {
                                                Report.error(context, "Could not restore", it)
                                                withContext(Dispatchers.Main) { Toast.makeText(context, "Not restored: ${it.message}", Toast.LENGTH_LONG).show() }
                                            }
                                    }
                                }
                            }) { Text(if (unfinished) "Try again" else "Restore") }
                        }
                }
            }
        }
}
