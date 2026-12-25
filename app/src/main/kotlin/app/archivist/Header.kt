package app.archivist

import android.os.Build
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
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

val HEADER = 56.dp
/** How far the glass behind the status bar reaches below the status bar and the name. */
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
 * Lies over the top of the page. Lists scroll behind the status bar and blur away there, like
 * behind the dock, so the clock and battery stay readable. At the very top there is nothing to
 * blur and titles stay sharp.
 */
@Composable
fun Header(scroll: HeaderScroll, name: Boolean, backdrop: Backdrop) {
    val page = MaterialTheme.colorScheme.background
    val status = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    // Where the solid part ends: below the status bar, or below the name while it shows.
    fun Density.edge() = status.toPx() + if (name) (HEADER.toPx() + scroll.offset).coerceAtLeast(0f) else 0f
    Box(Modifier.fillMaxWidth().height(status + HEADER + BELOW)) {
        val blurs = Build.VERSION.SDK_INT >= 31
        if (blurs) {
            Box(Modifier.matchParentSize().graphicsLayer { alpha = scroll.deep }) {
                // Each step blurs more and ends higher: strength of the blur, then where it fades out.
                Blurred(backdrop, 1.5f, 8f, 36f) { edge() }
                Blurred(backdrop, 3.35f, -4f, 24f) { edge() }
                Blurred(backdrop, 6.9f, -18f, 12f) { edge() }
                Blurred(backdrop, 13.8f, -34f, 0f) { edge() }
            }
        }
        // A light tint of the page on top. Without blur it has to do the whole job.
        Box(
            Modifier.matchParentSize().graphicsLayer { alpha = scroll.deep }.drawBehind {
                val strength = if (blurs) 0.64f else 0.94f
                val colours = List(13) { val t = it / 12f; page.copy(alpha = strength * (1 - t * t * t * (t * (t * 6 - 15) + 10))) }
                val end = if (blurs) 32.dp else 26.dp
                drawRect(Brush.verticalGradient(colours, startY = edge() - 36.dp.toPx(), endY = edge() + end.toPx()))
            },
        )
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

/**
 * The page blurred by [sigma] dp, showing fully down to [from] dp past the edge and not at all
 * from [to] dp past it.
 */
@Composable
private fun BoxScope.Blurred(backdrop: Backdrop, sigma: Float, from: Float, to: Float, edge: Density.() -> Float) {
    if (Build.VERSION.SDK_INT < 31) return
    val behind = rememberGraphicsLayer()
    var at by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier.matchParentSize().onGloballyPositioned { at = it.positionInRoot() }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawBehind {
                // Android takes a radius where design tools give the sigma of the blur.
                val radius = (sigma * density - 0.5f) / 0.577f
                behind.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
                behind.record { translate(backdrop.origin.x - at.x, backdrop.origin.y - at.y) { drawLayer(backdrop.page) } }
                drawLayer(behind)
                val mask = List(7) { val t = it / 6f; Color.Black.copy(alpha = 1 - t * t * (3 - 2 * t)) }
                drawRect(
                    Brush.verticalGradient(mask, startY = edge() + from.dp.toPx(), endY = edge() + to.dp.toPx()),
                    blendMode = BlendMode.DstIn,
                )
            },
    )
}
