package app.archivist

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Who made what Archivist is built from, and the licences that travel with the app. */
private val PARTS = listOf(
    Triple(
        "Archivist and x265",
        "Archivist is free software under the GNU GPL 3, with no warranty. It includes the x265 video encoder, © MulticoreWare and contributors, GPL 2 or later. The source of every release is on its GitHub releases page.",
        "gpl-3.0.txt",
    ),
    Triple(
        "Android libraries",
        "Jetpack (AndroidX, Compose, Media3, WorkManager), Kotlin and coroutines, and Guava, under the Apache License 2.0.",
        "apache-2.0.txt",
    ),
    Triple(
        "Strichpunkt Sans and Geist",
        "Strichpunkt Sans, the typeface of the headlines, and Geist, used for numbers, © 2024 The Geist Project Authors. Both under the SIL Open Font License 1.1.",
        "ofl-1.1.txt",
    ),
)

@Composable
fun Licences(back: () -> Unit) {
    val context = LocalContext.current
    // The texts are long, so they go in pieces that the list can draw one at a time.
    val pieces = remember {
        PARTS.flatMap { (name, about, file) ->
            val text = context.assets.open("licences/$file").bufferedReader().use { it.readText() }
            listOf(name to true, about to false) + text.split(Regex("\\r?\\n\\r?\\n")).map { it to false }
        }
    }
    FullPage(back) {
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Title("Open source licences", back) }
            items(pieces) { (text, heading) ->
                Text(text, style = if (heading) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodySmall)
            }
        }
    }
}
