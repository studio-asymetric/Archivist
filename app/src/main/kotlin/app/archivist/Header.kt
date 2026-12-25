package app.archivist

import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Size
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

val HEADER = 56.dp
private val FADE = 16.dp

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
    private var depth = 0f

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
 * colour keeps the clock and battery readable, and the name while it shows.
 */
@Composable
fun Header(scroll: HeaderScroll, name: Boolean) {
    val page = MaterialTheme.colorScheme.background
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    Box(
        Modifier.fillMaxWidth().height(status + HEADER + FADE).drawBehind {
            val shown = if (name) (HEADER.toPx() + scroll.offset).coerceAtLeast(0f) else 0f
            val solid = status.toPx() + shown
            val end = solid + FADE.toPx()
            drawRect(
                Brush.verticalGradient(
                    0f to page.copy(alpha = 0.92f),
                    (solid - status.toPx() / 2).coerceAtLeast(0f) / end to page.copy(alpha = 0.88f),
                    1f to page.copy(alpha = 0f),
                    startY = 0f, endY = end,
                ),
                size = Size(size.width, end),
            )
        },
    ) {
        if (name) {
            Box(Modifier.padding(top = status).height(HEADER).clipToBounds()) {
                Box(Modifier.offset { IntOffset(0, scroll.offset.roundToInt()) }.fillMaxSize().padding(horizontal = 16.dp), Alignment.CenterStart) {
                    Text("Archivist", style = MaterialTheme.typography.titleLarge.copy(
                        fontFamily = MaterialTheme.typography.headlineLarge.fontFamily, fontWeight = MaterialTheme.typography.headlineLarge.fontWeight,
                    ))
                }
            }
        }
    }
}
