package app.archivist

import android.os.Build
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
    HOME("Home", R.drawable.ic_home, R.drawable.ic_home_on, "home", "queue", "tonight"),
    VIDEOS("Videos", R.drawable.ic_videos, R.drawable.ic_videos_on, "library", "older"),
    REVIEW("Review", R.drawable.ic_review, R.drawable.ic_review_on, "review", "history"),
    SETTINGS("Settings", R.drawable.ic_settings, R.drawable.ic_settings_on, "settings");

    companion object {
        /** Pages opened from another page, without header and dock. */
        fun inside(screen: String) = screen == "queue" || screen == "tonight"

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
                val scale by animateFloatAsState(if (pressed) 0.9f else 1f, label = "press")
                val spot by animateColorAsState(if (here) colours.primary.copy(alpha = 0.12f) else Color.Transparent, label = "spot")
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

/** Room the update bar takes above the dock. */
val BAR_SPACE = 60.dp

/** A small pill above the dock that says a newer version is out. It waits to be asked. */
@Composable
fun UpdateBar(update: Update, backdrop: Backdrop, open: () -> Unit, later: () -> Unit) {
    val colours = MaterialTheme.colorScheme
    Surface(
        Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp).widthIn(max = 384.dp).fillMaxWidth().height(52.dp)
            .shadow(10.dp, CircleShape).clip(CircleShape).frosted(backdrop),
        shape = CircleShape,
        color = colours.surfaceContainerLowest.copy(alpha = if (Build.VERSION.SDK_INT >= 31) 0.72f else 1f),
        border = BorderStroke(1.dp, colours.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Row(Modifier.padding(start = 20.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Version ${update.version} is ready", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            TextButton(onClick = later, colors = ButtonDefaults.textButtonColors(contentColor = colours.onSurfaceVariant)) { Text("Later") }
            Button(onClick = open) { Text("Update") }
        }
    }
}

/** Switches between the two halves of one place. */
@Composable
fun Halves(first: String, second: String, onSecond: Boolean, pick: (Boolean) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        listOf(first, second).forEachIndexed { i, label ->
            SegmentedButton(
                selected = onSecond == (i == 1),
                onClick = { pick(i == 1) },
                shape = SegmentedButtonDefaults.itemShape(i, 2),
            ) { Text(label) }
        }
    }
}
