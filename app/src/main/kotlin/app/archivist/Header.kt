package app.archivist

import androidx.compose.foundation.layout.offset
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** As tall as a page name with its room, so "Archivist" sits where the other names do. */
val HEADER = 72.dp
/** How far the fade behind the status bar reaches below the status bar and the name. */
private val BELOW = 36.dp

/** How much room lists leave at their top, for the status bar and the header lying over them. */
val LocalTopSpace = compositionLocalOf { 0.dp }

/**
 * Moves the header together with the page: scrolling down pushes it out, and it comes back after
 * scrolling up for half a screen, or at the top. It only watches; the page scrolls underneath.
 */
class HeaderScroll(private val height: Float, private val halfScreen: Float) : NestedScrollConnection {
    /** 0 is fully visible, minus the height is gone. */
    var offset by mutableFloatStateOf(0f)
        private set
    private var up = 0f
    /** How far the page is from its top. */
    private var depth by mutableFloatStateOf(0f)

    /** 0 at the top of the page, 1 once something has scrolled under the status bar. */
    val deep get() = (depth / height).coerceIn(0f, 1f)

    fun show() {
        offset = 0f
        up = 0f
        depth = 0f
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        val moved = consumed.y
        // Something left over going up means the page is at its top.
        depth = if (available.y > 0) 0f else (depth - moved).coerceAtLeast(0f)
        if (moved < 0) up = 0f else up += moved
        var next = if (moved < 0 || up > halfScreen) offset + moved else offset
        if (available.y > 0) next += available.y
        // Near the top the header is never further away than the room left for it.
        offset = next.coerceIn(-height, 0f).coerceAtLeast(-depth.coerceAtMost(height))
        return Offset.Zero
    }
}

@Composable
fun rememberHeaderScroll(): HeaderScroll {
    val height = with(LocalDensity.current) { HEADER.toPx() }
    val half = LocalWindowInfo.current.containerSize.height / 2f
    return remember(height, half) { HeaderScroll(height, half) }
}

/**
 * Lies over the top of the page. Lists scroll behind the status bar; a soft fade of the page
 * colour keeps the clock and battery readable. At the very top there is nothing to fade and
 * titles stay clear.
 */
@Composable
fun Header(scroll: HeaderScroll, name: Boolean, settings: () -> Unit) {
    val page = MaterialTheme.colorScheme.background
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    // Where the solid part ends: below the status bar, or below the name while it shows.
    fun Density.edge() = status.toPx() + if (name) (HEADER.toPx() + scroll.offset).coerceAtLeast(0f) else 0f
    Box(Modifier.fillMaxWidth().height(status + HEADER + BELOW)) {
        Box(
            Modifier.matchParentSize().graphicsLayer { alpha = scroll.deep }.drawBehind {
                val colours = List(13) { val t = it / 12f; page.copy(alpha = 0.8f * (1 - t * t * t * (t * (t * 6 - 15) + 10))) }
                drawRect(Brush.verticalGradient(colours, startY = edge() - 36.dp.toPx(), endY = edge() + 26.dp.toPx()))
            },
        )
        if (name) {
            Box(Modifier.padding(top = status).height(HEADER).clipToBounds()) {
                Box(Modifier.offset { IntOffset(0, scroll.offset.roundToInt()) }.fillMaxSize().padding(horizontal = 16.dp), Alignment.CenterStart) {
                    // As large as the names of the other pages.
                    Text("Archivist", style = MaterialTheme.typography.headlineLarge, maxLines = 1)
                    IconButton(settings, Modifier.align(Alignment.CenterEnd).offset(x = 12.dp)) {
                        Icon(painterResource(R.drawable.ic_gear), "Settings")
                    }
                }
            }
        }
    }
}
