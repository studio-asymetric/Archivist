package app.archivist

import android.util.LruCache
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/** Replacing must finish even if the screen is closed. */
val fileWork = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

@Composable
fun items(vararg status: Status): List<Item> {
    val store = Store.get(LocalContext.current)
    val version by store.changes.collectAsState()
    // The workers run in the same process, so this also updates while they work.
    return remember(version) { store.get(*status) }
}

@Composable
fun size(bytes: Long): String = Formatter.formatShortFileSize(LocalContext.current, bytes)

/** The headline of a page. Pages inside a place also get a way [back]. */
@Composable
fun Title(text: String, back: (() -> Unit)? = null) {
    Row(Modifier.padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) {
            IconButton(onClick = back, modifier = Modifier.offset(x = (-12).dp).size(40.dp)) { Icon(painterResource(R.drawable.ic_back), "Back") }
        }
        Text(text, style = MaterialTheme.typography.headlineLarge, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
fun Heading(text: String) =
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))

fun duration(seconds: Long): String = when {
    seconds < 60 -> "under a minute"
    seconds < 3600 -> "about ${seconds / 60} min"
    else -> "about ${seconds / 3600} h ${seconds / 60 % 60} min"
}

/** A page over everything, so header and dock are out of the way. */
@Composable
fun FullPage(back: () -> Unit, content: @Composable () -> Unit) {
    Dialog(back, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // The window starts with white status icons; on a light page they need to be dark.
        val window = (LocalView.current.parent as DialogWindowProvider).window
        val light = !isSystemInDarkTheme()
        SideEffect {
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        }
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) { content() }
        }
    }
}

/** Takes the app to another page, so that something that has finished can lead on to what comes next. */
val LocalGo = staticCompositionLocalOf<(String) -> Unit> { {} }

/**
 * What a tap on a video did: play stays in the middle while it is paused, and pause shows for a
 * moment when it carries on.
 */
@Composable
fun PlayMark(playing: Boolean, modifier: Modifier = Modifier) {
    var toggled by remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(playing) {
        if (!playing) {
            toggled = true
            shown = true
        } else if (toggled) {
            delay(600)
            shown = false
        }
    }
    AnimatedVisibility(shown, modifier, enter = fadeIn(quick(90)), exit = fadeOut(quick(200))) {
        Icon(
            painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play), if (playing) "Playing" else "Paused", tint = Color.White,
            modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape).padding(14.dp).size(36.dp),
        )
    }
}

/**
 * A row of choices where one is picked. A row that reaches the screen's edges through [modifier]
 * gets [inset] so that its first and last choice still line up with the page.
 */
@Composable
fun <T> Chips(options: List<Pair<T, String>>, chosen: T?, modifier: Modifier = Modifier, inset: Dp = 0.dp, pick: (T) -> Unit) {
    Row(modifier.horizontalScroll(rememberScrollState()).padding(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) -> FilterChip(value == chosen, { pick(value) }, { Text(label) }) }
    }
}

/** Asks Android once for permission to change these videos, then runs [block]. A refusal changes nothing. */
@Composable
fun rememberWriteRequest(): (List<Item>, (List<Item>) -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode == Activity.RESULT_OK) pending?.invoke()
        pending = null
    }
    return { items, block ->
        val present = items.filter { Media.stat(context, it.uri) != null }
        items.filter { it !in present }.forEach {
            Store.get(context).save(it.copy(status = Status.SKIPPED, note = "The original no longer exists"))
        }
        if (present.isNotEmpty()) {
            pending = { block(present) }
            val request = MediaStore.createWriteRequest(context.contentResolver, present.map { it.uri })
            launcher.launch(IntentSenderRequest.Builder(request.intentSender).build())
        }
    }
}

/** Has Android delete these videos for good, then runs [block] for the ones that went. A refusal changes nothing. */
@Composable
fun rememberDeleteRequest(): (List<Uri>, (List<Uri>) -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode == Activity.RESULT_OK) pending?.invoke()
        pending = null
    }
    return { asked, block ->
        // Android takes at most this many in one request.
        val uris = asked.take(2000)
        pending = { block(uris.filter { Media.stat(context, it) == null }) }
        val request = MediaStore.createDeleteRequest(context.contentResolver, uris)
        launcher.launch(IntentSenderRequest.Builder(request.intentSender).build())
    }
}

/** Pictures of videos already on screen once, up to 40 MB of them. */
private val thumbnails = object : LruCache<Uri, Bitmap>(40_000_000) {
    override fun sizeOf(key: Uri, value: Bitmap) = value.byteCount
}

@Composable
fun Thumbnail(uri: Uri, modifier: Modifier = Modifier.fillMaxWidth().height(160.dp), whole: Boolean = false) {
    val context = LocalContext.current
    // One seen a moment ago is there at once, without fading in again.
    val kept = remember(uri) { thumbnails.get(uri) }
    val image by produceState(kept, uri) {
        if (kept == null) value = withContext(Dispatchers.IO) {
            runCatching { context.contentResolver.loadThumbnail(uri, Size(640, 360), null) }.getOrNull()
                ?.also { thumbnails.put(uri, it) }
        }
    }
    Box(modifier) {
        val shown by animateFloatAsState(if (image == null) 0f else 1f, quick(), label = "picture")
        image?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), alpha = shown, contentScale = if (whole) ContentScale.Fit else ContentScale.Crop) }
    }
}

fun open(context: android.content.Context, action: String, data: String): Boolean =
    runCatching { context.startActivity(Intent(action, Uri.parse(data))) }.isSuccess

/** Says that the time left is not known yet, and visibly works on it. */
@Composable
fun Calculating() = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
    Text("Calculating time left", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
