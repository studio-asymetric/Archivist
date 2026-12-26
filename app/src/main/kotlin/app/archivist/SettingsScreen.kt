package app.archivist

import androidx.compose.runtime.rememberCoroutineScope
import android.content.Context
import androidx.compose.runtime.saveable.rememberSaveable
import android.app.UiModeManager
import androidx.compose.foundation.clickable
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import kotlin.math.roundToInt

@Composable
private fun Toggle(text: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Switch(on, set)
        Spacer(Modifier.width(12.dp))
        Text(text)
    }
}

/** Setup on first run, settings later. Changes are saved as they are made, once set up. */
@Composable
fun SettingsScreen(first: Boolean, back: (() -> Unit)? = null, done: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    // Saved too, so the page keeps its place when a change of theme rebuilds it.
    var version by rememberSaveable { mutableIntStateOf(0) }
    fun changed(block: () -> Unit) {
        block()
        version++
    }
    // Looked at again on every return, in case it was allowed in the phone's settings.
    var readable by remember(Phone.returns) { mutableStateOf(Media.canRead(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        readable = Media.canRead(context)
    }
    val all by produceState<List<Video>?>(null, readable) {
        value = if (readable) withContext(Dispatchers.IO) { Media.library(context) } else emptyList()
    }
    var advanced by remember { mutableStateOf(false) }

    fun time(t: LocalTime, set: (LocalTime) -> Unit) {
        android.app.TimePickerDialog(context, { _, h, m -> changed { set(LocalTime.of(h, m)) } }, t.hour, t.minute, true).show()
    }

    // Changes count right away. The evening notification follows them when this page is left.
    DisposableEffect(Unit) {
        onDispose {
            if (settings.setupDone) {
                Scheduler.scheduleEvening(context)
                fileWork.launch { Scheduler.replan(context) }
            }
        }
    }

    // Held outside, or every change would send the page back to its top.
    val scroll = rememberScrollState()
    key(version) {
        Column(Modifier.verticalScroll(scroll).padding(top = LocalTopSpace.current, bottom = LocalDockSpace.current), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Title(if (first) "Set up Archivist" else "Settings", back)
            if (first) Text("Videos are compressed on this phone while it charges. Nothing is replaced until you say so.")
            // The update card was closed: this is the way back to it.
            val away = remember(Phone.returns) { Updates.putAway(context) }
            val go = LocalGo.current
            if (away != null && !first) Panel(onClick = { Updates.bringBack(context); Phone.returns++; go("home") }) {
                Column(Modifier.padding(16.dp)) {
                    Text("Version ${away.version} is ready", style = MaterialTheme.typography.titleMedium)
                    Text("Tap to see it", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            if (!readable || !Media.canReadLocation(context)) {
                Button(onClick = { ask.launch(Media.permissions()) }) { Text("Allow access to videos") }
            }
            // Grouped by the question each part answers.
            Group("Which videos")
            Section {
                WatchedFolders(all, settings.folders) { changed { settings.folders = it } }
                Line()
                Toggle("Only new videos, from the day Archivist was installed", settings.onlyNew) { changed { settings.onlyNew = it } }
                if (settings.onlyNew) {
                    Toggle("When there is nothing new, work back through older ones", settings.olderWhenQuiet) {
                        changed { settings.olderWhenQuiet = it }
                    }
                    Text("Newest first, and it waits while 20 results are unchecked.", style = MaterialTheme.typography.bodySmall)
                }
                Line()
                var threshold by remember { mutableFloatStateOf(settings.threshold / 1_000_000f) }
                Heading("Only large ones: above ${threshold.roundToInt()} Mbit/s")
                Slider(threshold, { threshold = it; settings.threshold = it.roundToInt() * 1_000_000 }, valueRange = 5f..40f)
                Text("Only for automatic compressing. The filter in Videos has its own limit.", style = MaterialTheme.typography.bodySmall)
                Text(Rules.LIMIT_WHY, style = MaterialTheme.typography.titleSmall)
                Text(Rules.limitInWords((threshold.roundToInt()) * 1_000_000), style = MaterialTheme.typography.bodySmall)
            }

            Group("How they are compressed")
            Section {
                if (settings.softwareAtNight) {
                    EffortChoice(settings) { changed(it) }
                    Line()
                    Quality(settings) { changed(it) }
                    Line()
                }
                HdrToggle(settings.hdrToSdr) { changed { settings.hdrToSdr = it } }
                Line()
                TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide advanced" else "Advanced: quality test, encoder and resolution") }
                if (advanced) Advanced(settings) { changed(it) }
            }

            Group("Tags in video files")
            Section {
                Spacer(Modifier.height(12.dp))
                Toggle("Tag compressed videos", settings.tagCompressed) { changed { settings.tagCompressed = it } }
                Text(
                    "So a video is never compressed twice, even after a new install. It is a tiny note at the end of the file; picture and sound are not touched.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Line()
                Spacer(Modifier.height(4.dp))
                Toggle("Tag originals kept because they would barely shrink", settings.tagSmall) { changed { settings.tagSmall = it } }
                Text(
                    "So they are not tried again, even after a new install. The note changes the original file, so a backup app such as Google Photos may upload it a second time.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Group("When")
            Section {
                Value("I usually plug in at", "${settings.plugInTime}") {
                    time(settings.plugInTime) { settings.plugInTime = it; settings.learnHours = false }
                }
                Toggle("Learn this from my charging", settings.learnHours) { changed { settings.learnHours = it } }
                Line()
                Value("I wake up at", "${settings.wakeTime}") { time(settings.wakeTime) { settings.wakeTime = it } }
                Line()
                Toggle("If I ignore the evening notification, compress anyway", settings.compressIfIgnored) {
                    changed { settings.compressIfIgnored = it }
                }
            }

            Group("Originals")
            Section {
                var keep by remember { mutableFloatStateOf(settings.keepOriginalDays.toFloat()) }
                val days = keep.roundToInt()
                Heading("Keep originals for $days ${if (days == 1) "day" else "days"}")
                Slider(keep, { keep = it; settings.keepOriginalDays = it.roundToInt() }, valueRange = 0f..30f)
                Text(
                    if (days == 0) "Originals are deleted right away. You can't undo a replacement."
                    else "When you replace a video, Archivist keeps the original for this long, so you can undo it. After that, the original is deleted and the space is freed.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (days > 0) Text(
                    "Undo under Review, History. Your gallery does not show originals. If you remove Archivist, they stay in Download/Archivist Originals.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // Android keeps this choice for the app and applies it everywhere, also to the system bars.
            if (Build.VERSION.SDK_INT >= 31) {
                Group("Appearance")
                Section {
                    Heading("Theme")
                    val modes = listOf(UiModeManager.MODE_NIGHT_AUTO to "System", UiModeManager.MODE_NIGHT_NO to "Light", UiModeManager.MODE_NIGHT_YES to "Dark")
                    Chips(modes, settings.theme) { mode ->
                        changed { settings.theme = mode }
                        context.getSystemService(UiModeManager::class.java).setApplicationNightMode(mode)
                    }
                }
            }

            Group("Notifications")
            Section {
                Spacer(Modifier.height(12.dp))
                Toggle("Sound when a video from Compress now is ready", settings.readySound) { changed { settings.readySound = it } }
                Line()
                Spacer(Modifier.height(4.dp))
                Toggle("Remind me when the night's hours begin", settings.nightReminder) {
                    changed {
                        settings.nightReminder = it
                        if (!it) Notifications.cancelNight(context)
                    }
                }
                TextButton(onClick = { Notifications.settings(context) }) { Text("All notification settings on this phone") }
            }

            Group("This phone")
            Section {
                Spacer(Modifier.height(12.dp))
                NightSteps()
                SkipPopup()
                // Android has had this marker since version 16.
                if (Build.VERSION.SDK_INT >= 36) {
                    Toggle("Show progress in the status bar", settings.statusPill) { changed { settings.statusPill = it } }
                    Text("The small pill at the top while a video you started compresses. The notification stays.", style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { NightReady.help(context) }) { Text("Phone stops apps at night? Help for your brand") }
                Line()
                Toggle("Send crash reports automatically", settings.sendCrashes) { changed { settings.sendCrashes = it } }
                Text(
                    "If Archivist crashes, it sends what it was doing and your phone model. No videos, names or places.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!first) {
                var reporting by rememberSaveable { mutableStateOf(false) }
                OutlinedButton(onClick = { reporting = true }, modifier = Modifier.fillMaxWidth()) { Text("Send report") }
                if (reporting) SendReport { reporting = false }
                Text(
                    "Archivist goes online only to check for a new version and to send reports. Videos never leave the phone.",
                    Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall,
                )
            }
            // The licence asks that people are told what they got.
            if (!first) Text(
                "Archivist ${BuildConfig.VERSION_NAME}. Free software (GPL 3) with the x265 encoder. No warranty.",
                Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall,
            )
            if (!first) {
                var licences by rememberSaveable { mutableStateOf(false) }
                TextButton(onClick = { licences = true }) { Text("Open source licences") }
                if (licences) Licences { licences = false }
            }
            if (first) Button(
                enabled = readable && settings.folders.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                onClick = {
                    // Only videos from now on go into the automatic round; older ones are offered separately.
                    settings.since = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()
                    settings.keepOriginalDays = settings.keepOriginalDays
                    settings.setupDone = true
                    Scheduler.scheduleEvening(context)
                    ChargeWorker.schedule(context)
                    done()
                },
            ) { Text("Start using Archivist") }
        }
    }
}

/** Names the panel below it. */
@Composable
private fun Group(text: String) = Text(
    text, Modifier.padding(start = 4.dp, top = 12.dp), color = MaterialTheme.colorScheme.primary,
    style = MaterialTheme.typography.titleSmall,
)

/** Separates two settings on one panel. */
@Composable
private fun Line() = HorizontalDivider(Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)

/** A setting with its current value on the right; tapping the row changes it. */
@Composable
private fun Value(label: String, value: String, change: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = change).padding(vertical = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(label, Modifier.weight(1f))
    Text(value, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

/** One subject of the settings, on its own panel. */
@Composable
private fun Section(content: @Composable ColumnScope.() -> Unit) = Panel {
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
}

/** How hard x265 works. The picture target is the same for all of them. */
@Composable
private fun EffortChoice(settings: Settings, changed: (() -> Unit) -> Unit) {
    val context = LocalContext.current
    // Say it for the kind of video this phone has actually been compressing.
    val hdr = EFFORTS.any { settings.realSpeed(it, true) > 0 }
    Heading("Effort")
    Text("The picture stays almost the same as the original at every level. More effort takes longer and usually makes a smaller file.")
    Text("Used at night. Compress now asks you each time.", style = MaterialTheme.typography.bodySmall)
    EFFORTS.forEach { effort ->
        val pick = { changed { settings.effort = effort } }
        val smaller = ((1 - Tuning.sizeAgainstFast(effort)) * 100).roundToInt()
        // Ten minutes of 1080p at 30 frames per second.
        val time = settings.expectedSpeed(effort, hdr).takeIf { it > 0 }?.let { "10 minutes of Full HD${if (hdr) " HDR" else ""} take ${duration((18_000 / it).toLong())}" }
        val size = if (effort == RECOMMENDED_EFFORT) null else "Usually about $smaller % smaller than Fast"
        Choice(
            effort.replaceFirstChar { it.uppercase() } + if (effort == RECOMMENDED_EFFORT) " (default)" else "",
            listOfNotNull(size, time).joinToString(". "), effort == settings.effort, pick,
        )
    }
    SpeedTest(changed)
}

/** One of several, with a line of explanation. */
@Composable
fun Choice(title: String, text: String, chosen: Boolean, pick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(chosen, role = Role.RadioButton, onClick = pick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(chosen, onClick = null)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title)
            if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun HdrToggle(on: Boolean, set: (Boolean) -> Unit) = Column {
    Heading("HDR videos")
    Toggle("Turn HDR into normal colours", on, set)
    Text("Not recommended. Doesn't save space.", style = MaterialTheme.typography.labelLarge)
    Text(
        "Only for screens and apps that show HDR badly. The extra brightness is gone for good.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun Advanced(settings: Settings, changed: (() -> Unit) -> Unit) {
    val engines = listOf(true to "Software (x265)", false to "Hardware (video chip)")

    if (settings.softwareAtNight) {
        val go = LocalGo.current
        Heading("Quality by video size")
        Text("Like HandBrake's RF: a lower number keeps more detail.", style = MaterialTheme.typography.bodySmall)
        Size.entries.forEach { SizeQuality(settings, it, changed) }
        OutlinedButton(onClick = { go("test") }) { Text("Test quality on one of your videos") }
    }

    Heading("Encoder at night")
    Chips(engines, settings.softwareAtNight) { changed { settings.softwareAtNight = it } }

    Heading("Resolution")
    Chips(RESOLUTIONS, settings.shortSide) { changed { settings.shortSide = it } }
}

/** Three choices that are enough for most; the numbers behind them are under Advanced. */
@Composable
private fun Quality(settings: Settings, changed: (() -> Unit) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val chosen = settings.preset
    Heading("Quality" + if (chosen == null) ": your own" else "")
    Chips(Preset.entries.map { it to it.label }, chosen) { preset ->
        scope.launch {
            withContext(fileWork.coroutineContext) { Size.entries.forEach { useQuality(context, it.usual + preset.step, it) } }
            changed {}
        }
    }
    Text(
        when (chosen) {
            Preset.SMALL -> "Noticeably smaller files. Fine detail softens a little."
            Preset.BALANCED -> "The recommended one: the copy stays close to what you shot."
            Preset.BEST -> "Keeps more detail, and saves less space."
            null -> "Set one by one under Advanced."
        },
        style = MaterialTheme.typography.bodySmall,
    )
}

/** The same numbers as HandBrake's quality slider, one for each size, with better picture to the right. */
@Composable
private fun SizeQuality(settings: Settings, size: Size, changed: (() -> Unit) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var picked by remember { mutableFloatStateOf(settings.quality(size).toFloat()) }
    val rf = picked.roundToInt()
    Text("${size.label}: RF $rf" + if (rf == size.usual) " (usual)" else "", style = MaterialTheme.typography.bodyMedium)
    Slider(
        -picked, { picked = -it },
        onValueChangeFinished = {
            scope.launch {
                withContext(fileWork.coroutineContext) { useQuality(context, picked.roundToInt(), size) }
                changed {}
            }
        },
        valueRange = -QUALITY_RANGE.last.toFloat()..-QUALITY_RANGE.first.toFloat(),
        steps = QUALITY_RANGE.last - QUALITY_RANGE.first - 1,
    )
}

/**
 * Takes a new number to the videos of this size that have not been started, including ones queued
 * with their own choices. A started video keeps its number, or its finished parts would be lost.
 */
internal fun useQuality(context: Context, quality: Int, size: Size = Size.FHD) {
    val settings = Settings(context)
    val change = quality - settings.quality(size)
    if (change == 0) return
    val store = Store.get(context)
    store.get(Status.PLANNED, Status.PAUSED, Status.ENCODING).forEach { item ->
        // Read before the setting changes: this is what a started video is being made with.
        val spec = NightWorker.specFor(context, item)
        val (w, h) = spec.outputSize(item.width, item.height)
        if (item.status == Status.ENCODING || Encoder.parts(context, item) != null) {
            store.save(item.copy(spec = spec.copy(auto = false).encode()))
        } else if (item.spec != null && Size.of(minOf(w, h)) == size) {
            store.save(item.copy(spec = spec.copy(crf = (spec.crf + change).coerceAtLeast(14f)).encode()))
        }
    }
    settings.setQuality(size, quality)
}

@Composable
private fun SpeedTest(changed: (() -> Unit) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var measuring by remember { mutableStateOf<String?>(null) }
    OutlinedButton(
        enabled = measuring == null,
        onClick = {
            measuring = "Starting…"
            scope.launch {
                Benchmark.run(context) { measuring = "Measuring $it…" }
                measuring = null
                changed { }
            }
        },
    ) { Text(measuring ?: "Test this phone's speed (about 2 minutes)") }
}
