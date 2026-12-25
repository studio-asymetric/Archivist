package app.archivist

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

/** The places in the dock. [screens] are the pages that belong to a place, the first is its main page. */
enum class Place(val label: String, val icon: Int, vararg val screens: String) {
    HOME("Home", R.drawable.ic_home, "home", "queue", "tonight"),
    VIDEOS("Videos", R.drawable.ic_videos, "library", "older"),
    REVIEW("Review", R.drawable.ic_review, "review", "history"),
    SETTINGS("Settings", R.drawable.ic_settings, "settings");

    companion object {
        /** Pages opened from another page, without header and dock. */
        fun inside(screen: String) = screen == "queue" || screen == "tonight"

        fun of(screen: String) = entries.firstOrNull { screen in it.screens } ?: HOME
    }
}

/** Shows which place you are in. */
@Composable
fun Dock(screen: String, go: (String) -> Unit) {
    val waiting = items(Status.REVIEW, Status.REPLACING).size
    NavigationBar {
        Place.entries.forEach { place ->
            NavigationBarItem(
                selected = Place.of(screen) == place,
                onClick = { go(place.screens[0]) },
                icon = {
                    BadgedBox(badge = { if (place == Place.REVIEW && waiting > 0) Badge { Text("$waiting") } }) {
                        Icon(painterResource(place.icon), null)
                    }
                },
                label = { Text(place.label) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primary,
                ),
            )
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
