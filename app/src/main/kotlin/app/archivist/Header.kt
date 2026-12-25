package app.archivist

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private val HEIGHT = 56.dp

/**
 * Moves the header together with the page: scrolling down pushes it out, and it comes back after
 * scrolling up for half a screen, or at the very top.
 */
class HeaderScroll(private val height: Float, private val halfScreen: Float) : NestedScrollConnection {
    /** 0 is fully visible, minus the height is gone. */
    var offset by mutableFloatStateOf(0f)
        private set
    private var up = 0f

    private fun move(by: Float): Offset {
        val before = offset
        offset = (offset + by).coerceIn(-height, 0f)
        return Offset(0f, offset - before)
    }

    fun show() {
        offset = 0f
        up = 0f
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (available.y < 0) {
            up = 0f
            return move(available.y)
        }
        up += available.y
        return if (up > halfScreen) move(available.y) else Offset.Zero
    }

    /** Whatever the page could not use means it is at the top. */
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (available.y > 0) move(available.y) else Offset.Zero
}

@Composable
fun rememberHeaderScroll(): HeaderScroll {
    val height = with(LocalDensity.current) { HEIGHT.toPx() }
    val half = LocalWindowInfo.current.containerSize.height / 2f
    return remember(height, half) { HeaderScroll(height, half) }
}

/** Logo and name. Takes up less room the further it is pushed out. */
@Composable
fun Header(scroll: HeaderScroll) {
    Row(
        Modifier.clipToBounds().layout { measurable, constraints ->
            val row = measurable.measure(constraints)
            val offset = scroll.offset.roundToInt()
            layout(row.width, (row.height + offset).coerceAtLeast(0)) { row.place(0, offset) }
        }.fillMaxWidth().height(HEIGHT),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_logo), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
        Text("Archivist", Modifier.padding(start = 12.dp), style = MaterialTheme.typography.titleLarge.copy(
            fontFamily = MaterialTheme.typography.headlineLarge.fontFamily, fontWeight = MaterialTheme.typography.headlineLarge.fontWeight,
        ))
    }
}
