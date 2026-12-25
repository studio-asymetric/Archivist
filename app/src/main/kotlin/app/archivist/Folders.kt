package app.archivist

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private fun videos(count: Int) = if (count == 1) "1 video" else "$count videos"
private fun name(path: String) = path.trimEnd('/').substringAfterLast('/')

/** The folders Archivist looks after, each with a way to remove it, and a button to add more. */
@Composable
fun WatchedFolders(all: List<Video>?, watched: Set<String>, change: (Set<String>) -> Unit) {
    var adding by remember { mutableStateOf(false) }
    Heading("Folders to watch")
    if (watched.isEmpty()) Text("None yet. Add the folders whose new videos should be compressed.")
    watched.sorted().forEach { folder ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_folder), null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                Text(name(folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                val inside = all?.count { it.folder.startsWith(folder) }
                Text(
                    listOfNotNull(folder.trimEnd('/').takeIf { '/' in it }, inside?.let(::videos)).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { change(watched - folder) }) { Icon(painterResource(R.drawable.ic_close), "Remove ${name(folder)}") }
        }
    }
    OutlinedButton(onClick = { adding = true }) {
        Icon(painterResource(R.drawable.ic_add), null, Modifier.padding(end = 8.dp).size(20.dp))
        Text("Add folder")
    }
    if (adding) FolderBrowser(all, watched, { adding = false }) { change(Rules.addFolder(watched, it)); adding = false }
}

/** Walks through the folders that have videos in them, starting at the top of the phone's storage. */
@Composable
private fun FolderBrowser(all: List<Video>?, watched: Set<String>, close: () -> Unit, add: (String) -> Unit) {
    var here by remember { mutableStateOf("") }
    val up = { if (here == "") close() else here = Rules.parentFolder(here) }
    FullPage(up) {
        Column(Modifier.fillMaxSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = up) { Icon(painterResource(R.drawable.ic_back), "Back") }
                Text(
                    if (here == "") "Add folder" else name(here), Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.headlineMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = close) { Text("Cancel") }
            }
            Text(
                if (here == "") "Folders with videos on this phone" else here.trimEnd('/').replace("/", " / "),
                Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val inside = all.orEmpty().filter { it.folder.startsWith(here) }
            val folders = remember(all, here) { Rules.subfolders(inside.map { it.folder }, here) }
            LazyColumn(Modifier.weight(1f)) {
                if (all == null) item { Text("Looking…") } else if (inside.isEmpty()) item { Text("No videos found on this phone yet.") }
                items(folders, { it }) { folder ->
                    val content = inside.filter { it.folder.startsWith(folder) }
                    Row(
                        Modifier.fillMaxWidth().clickable { here = folder }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Thumbnail(content.maxBy { it.created }.uri, Modifier.size(56.dp).clip(MaterialTheme.shapes.medium))
                        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                            Text(name(folder), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                videos(content.size) + if (Rules.isWatched(folder, watched)) " · already added" else "",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(painterResource(R.drawable.ic_folder), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val direct = inside.count { it.folder == here }
                if (here != "" && direct > 0) item {
                    Text(if (folders.isEmpty()) videos(direct) + " in this folder" else "and ${videos(direct)} directly in this folder", Modifier.padding(vertical = 12.dp))
                }
            }
            if (here != "") {
                val already = Rules.isWatched(here, watched)
                if (!already && folders.isNotEmpty()) {
                    Text("Folders inside it are included.", style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = { add(here) }, enabled = !already, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                    Text(if (already) "Already added" else "Add ${name(here)}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
