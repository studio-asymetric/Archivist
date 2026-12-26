package app.archivist

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.animateContentSize
import android.os.Build
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** The places in the dock. [screens] are the pages that belong to a place, the first is its main page. */
enum class Place(val label: String, val icon: Int, val iconOn: Int, vararg val screens: String) {
    HOME("Home", R.drawable.ic_home, R.drawable.ic_home_on, "home", "settings"),
    VIDEOS("Videos", R.drawable.ic_videos, R.drawable.ic_videos_on, "library", "older"),
    QUEUE("Queue", R.drawable.ic_queue, R.drawable.ic_queue_on, "queue", "tonight"),
    REVIEW("Review", R.drawable.ic_review, R.drawable.ic_review_on, "review", "history");

    companion object {
        /** Pages opened from another page, without header and dock. */
        fun inside(screen: String) = screen == "settings"

        fun of(screen: String) = entries.firstOrNull { screen in it.screens } ?: HOME
    }
}

/** Room that a page leaves free at its end, so nothing stays hidden behind the dock. */
val LocalDockSpace = compositionLocalOf { 0.dp }
val DOCK_SPACE = 88.dp

/**
 * A pill that floats over the page and shows which place you are in. Only icons: the names are
 * read out by screen readers.
 */
@Composable
fun Dock(screen: String, backdrop: Backdrop, go: (String) -> Unit) {
    val waiting = items(Status.REVIEW, Status.REPLACING).size
    val colours = MaterialTheme.colorScheme
    Surface(
        Modifier.navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 12.dp).widthIn(max = 384.dp).fillMaxWidth().height(64.dp)
            .shadow(10.dp, CircleShape).clip(CircleShape).frosted(backdrop),
        shape = CircleShape,
        color = colours.surfaceContainerLowest.copy(alpha = if (Build.VERSION.SDK_INT >= 31) 0.72f else 1f),
        border = BorderStroke(1.dp, colours.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Row(Modifier.padding(6.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Place.entries.forEach { place ->
                val here = Place.of(screen) == place
                val touch = remember { MutableInteractionSource() }
                val pressed by touch.collectIsPressedAsState()
                val scale by animateFloatAsState(if (pressed) 0.9f else 1f, quick(120), label = "press")
                val spot by animateColorAsState(if (here) colours.primary.copy(alpha = 0.12f) else Color.Transparent, quick(), label = "spot")
                Box(
                    Modifier.weight(1f).fillMaxHeight().scale(scale).background(spot, CircleShape)
                        .selectable(here, touch, null, role = Role.Tab) { go(place.screens[0]) },
                    contentAlignment = Alignment.Center,
                ) {
                    BadgedBox(badge = { if (place == Place.REVIEW && waiting > 0) Badge { Text("$waiting") } }) {
                        Icon(
                            painterResource(if (here) place.iconOn else place.icon), place.label, Modifier.size(26.dp),
                            tint = if (here) colours.primary else colours.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * A panel above the dock, in its style, that says a newer version is out and what it brings.
 * It covers nothing for good: pages leave room for it, and "Later" puts it away.
 */
@Composable
fun UpdatePanel(update: Update, backdrop: Backdrop, modifier: Modifier, later: () -> Unit) {
    val context = LocalContext.current
    val state by Installer.state.collectAsState()
    // Android's question comes up by itself, once.
    var asked by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(state) {
        val ask = (state as? Installer.State.Handed)?.ask ?: return@LaunchedEffect
        if (asked != System.identityHashCode(ask)) {
            asked = System.identityHashCode(ask)
            context.startActivity(ask)
        }
    }
    // Android may check the app for a minute or more. Tapping again in that time would start it
    // over, so the button waits, and only much later offers Android's question once more.
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(state, Phone.returns) {
        slow = false
        if ((state as? Installer.State.Handed)?.ask != null) {
            delay(90_000)
            slow = true
        }
    }
    // Back from Android's settings with the permission: carry straight on.
    LaunchedEffect(Phone.returns) {
        if (state == Installer.State.Allow && context.packageManager.canRequestPackageInstalls()) Installer.start(context, update)
    }
    val colours = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(28.dp)
    // Pulled down it follows the finger, and far or fast enough it is put away, like "Later".
    val pulled = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var height by remember { mutableIntStateOf(1) }
    Surface(
        modifier.onSizeChanged { height = it.height }.offset { IntOffset(0, pulled.value.roundToInt()) }
            .draggable(
                rememberDraggableState { dy -> scope.launch { pulled.snapTo((pulled.value + dy).coerceAtLeast(0f)) } },
                Orientation.Vertical,
                onDragStopped = { speed ->
                    if (pulled.value > height / 3 || speed > 1500f) {
                        pulled.animateTo(height.toFloat(), quick(140))
                        later()
                    } else {
                        pulled.animateTo(0f, quick(180))
                    }
                },
            )
            .padding(horizontal = 16.dp).padding(bottom = 8.dp).widthIn(max = 384.dp).fillMaxWidth()
            .shadow(10.dp, shape).clip(shape).frosted(backdrop),
        shape = shape,
        color = colours.surfaceContainerLowest.copy(alpha = if (Build.VERSION.SDK_INT >= 31) 0.86f else 1f),
        border = BorderStroke(1.dp, colours.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column {
            // The same moving field as while compressing.
            Box(Modifier.fillMaxWidth().height(72.dp), contentAlignment = Alignment.Center) {
                WorkingField(Modifier.matchParentSize())
                WorkingDots(Modifier.matchParentSize())
                // Says that it can be pulled.
                Box(Modifier.align(Alignment.TopCenter).padding(top = 8.dp).size(36.dp, 4.dp).background(colours.onSurfaceVariant.copy(alpha = 0.4f), CircleShape))
            }
            Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Version ${update.version} is ready", style = MaterialTheme.typography.titleMedium)
                if (update.news.isNotEmpty()) {
                    Column(Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        update.news.forEach { Text("•  $it", style = MaterialTheme.typography.bodySmall, color = colours.onSurfaceVariant) }
                    }
                }
                Column(Modifier.animateContentSize(quick(220)), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val now = state
                    val note = when (now) {
                        is Installer.State.Loading -> "Downloading, ${(now.done * 100).toInt()} %"
                        Installer.State.Allow -> "Android first needs your OK for Archivist to install its updates."
                        Installer.State.Saving -> "Saving where your video is, so it carries on from exactly there."
                        is Installer.State.Handed ->
                            if (slow) "Still not installed. Android's question can be opened again."
                            else "Android is installing it. If it asks, tap Update. If it offers to scan the app, tap Scan app, then Install. A scan can take a minute."
                        is Installer.State.Ready -> now.why
                        is Installer.State.Failed -> now.why
                        else -> null
                    }
                    if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = if (now is Installer.State.Failed) colours.error else colours.onSurface)
                    if (now is Installer.State.Loading) {
                        val done by animateFloatAsState(now.done, tween(300, easing = LinearEasing), label = "download")
                        LinearProgressIndicator(progress = { done }, modifier = Modifier.fillMaxWidth().padding(end = 8.dp))
                    }
                    if (now == Installer.State.Saving || now is Installer.State.Handed && !slow) LinearProgressIndicator(Modifier.fillMaxWidth().padding(end = 8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        TextButton(onClick = later, colors = ButtonDefaults.textButtonColors(contentColor = colours.onSurfaceVariant)) { Text("Later") }
                        val allow = now == Installer.State.Allow
                        Button(
                            onClick = {
                                val ask = (now as? Installer.State.Handed)?.ask
                                when {
                                    allow -> Installer.allow(context)
                                    ask != null && Installer.waiting(context) -> { slow = false; context.startActivity(ask) }
                                    else -> Installer.start(context, update)
                                }
                            },
                            enabled = now !is Installer.State.Loading && now != Installer.State.Saving && (now !is Installer.State.Handed || slow),
                        ) {
                            Text(
                                when (now) {
                                    Installer.State.Idle -> "Download and install"
                                    is Installer.State.Loading -> "Downloading…"
                                    Installer.State.Allow -> "Allow"
                                    Installer.State.Saving -> "Saving…"
                                    is Installer.State.Failed -> "Try again"
                                    is Installer.State.Handed -> if (slow) "Open it again" else "Installing…"
                                    is Installer.State.Ready -> "Install"
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The way back to a newer version whose card was closed; it stands last on its page. */
@Composable
fun UpdateCard(open: () -> Unit) {
    val context = LocalContext.current
    val away = remember(Phone.returns, Updates.turns) { Updates.putAway(context) } ?: return
    Panel(onClick = { Updates.bringBack(context); Phone.returns++; open() }) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text("Version ${away.version} is ready", style = MaterialTheme.typography.titleMedium)
            Text("Tap to install it", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** Switches between the two halves of one place. */
@Composable
fun Halves(first: String, second: String, onSecond: Boolean, pick: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tag(first, !onSecond) { pick(false) }
        Tag(second, onSecond) { pick(true) }
    }
}

/** A tag to filter by: a plain grey block, solid when it is the one in use. */
@Composable
fun Tag(label: String, on: Boolean, pick: () -> Unit) {
    val colours = MaterialTheme.colorScheme
    val ground by animateColorAsState(if (on) colours.primary else colours.surfaceVariant, quick(140), label = "tag")
    val ink by animateColorAsState(if (on) colours.onPrimary else colours.onSurface, quick(140), label = "ink")
    Surface(selected = on, onClick = pick, shape = RoundedCornerShape(8.dp), color = ground, contentColor = ink) {
        Text(label, Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelLarge)
    }
}
