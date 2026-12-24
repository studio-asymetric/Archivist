package app.archivist

import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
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
fun SettingsScreen(first: Boolean, done: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    var version by remember { mutableIntStateOf(0) }
    fun changed(block: () -> Unit) {
        block()
        version++
    }
    var readable by remember { mutableStateOf(Media.canRead(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        readable = Media.canRead(context)
    }
    val available = remember(readable) { if (readable) Media.folders(context) else emptyList() }
    var advanced by remember { mutableStateOf(false) }

    fun time(t: LocalTime, set: (LocalTime) -> Unit) {
        android.app.TimePickerDialog(context, { _, h, m -> changed { set(LocalTime.of(h, m)) } }, t.hour, t.minute, true).show()
    }

    // Changes count right away. The evening notification follows them when this page is left.
    DisposableEffect(Unit) {
        onDispose { if (settings.setupDone) Scheduler.scheduleEvening(context) }
    }

    key(version) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Title(if (first) "Set up Archivist" else "Settings")
            if (first) Text("Videos are compressed on this phone while it charges. Nothing is replaced until you say so.")
            if (!readable || !Media.canReadLocation(context)) {
                Button(onClick = { ask.launch(Media.permissions()) }) { Text("Allow access to videos") }
            }
            Heading("Folders to watch")
            if (readable && available.isEmpty()) Text("No videos found on this phone yet.")
            available.forEach { folder ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(folder in settings.folders, { on ->
                        changed { settings.folders = if (on) settings.folders + folder else settings.folders - folder }
                    })
                    Text(folder.trimEnd('/'))
                }
            }
            Heading("Compression")
            Text("The picture is kept almost the same as the original, and the app picks how hard to work on it. There is nothing to choose.")
            Heading("Your night")
            TextButton(onClick = { time(settings.plugInTime) { settings.plugInTime = it; settings.learnHours = false } }) {
                Text("I usually plug in at ${settings.plugInTime}")
            }
            TextButton(onClick = { time(settings.wakeTime) { settings.wakeTime = it } }) { Text("I wake up at ${settings.wakeTime}") }
            Toggle("Learn my plug-in time", settings.learnHours) { changed { settings.learnHours = it } }
            var keep by remember { mutableFloatStateOf(settings.keepOriginalDays.toFloat()) }
            Text("Keep originals for ${keep.roundToInt()} ${if (keep.roundToInt() == 1) "day" else "days"}")
            Slider(keep, { keep = it; settings.keepOriginalDays = it.roundToInt() }, valueRange = 0f..30f)
            Toggle("If I ignore the evening notification, compress anyway", settings.compressIfIgnored) {
                changed { settings.compressIfIgnored = it }
            }

            if (first) {
                Heading("Speed of this phone")
                Text("Optional. It helps pick the highest effort that fits one night.")
                SpeedTest(settings) { changed(it) }
            }
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide advanced" else "Advanced") }
            if (advanced) Advanced(settings) { changed(it) }

            PhoneSettings()
            TextButton(onClick = { open(context, Intent.ACTION_VIEW, "https://dontkillmyapp.com") }) {
                Text("Phone stops apps at night? Help for your brand")
            }
            if (first) Button(
                enabled = readable && settings.folders.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                onClick = {
                    // Only videos from now on go into the automatic round; older ones are offered separately.
                    settings.since = System.currentTimeMillis() / 1000
                    settings.setupDone = true
                    Scheduler.scheduleEvening(context)
                    ChargeWorker.schedule(context)
                    done()
                },
            ) { Text("Start using Archivist") }
        }
    }
}

@Composable
private fun Advanced(settings: Settings, changed: (() -> Unit) -> Unit) {
    val context = LocalContext.current
    val engines = listOf(true to "Software (x265)", false to "Hardware (video chip)")

    Heading("Encoder at night")
    Chips(engines, settings.softwareAtNight) { changed { settings.softwareAtNight = it } }
    Heading("Encoder for Compress now")
    Chips(engines, settings.softwareNow) { changed { settings.softwareNow = it } }

    // The video chip has no effort setting, so it is hidden when nothing uses x265.
    if (settings.softwareAtNight || settings.softwareNow) {
        Heading("Effort")
        Text("More effort takes longer and makes a smaller file. The picture stays the same.")
        val choices = listOf<Pair<String?, String>>(null to "Automatic") + EFFORTS.map { it to it }
        Chips(choices, settings.effortChoice) { changed { settings.effortChoice = it } }
        // Ten minutes of 1080p60 is 36 000 frames.
        val name = settings.effort
        val seconds = Benchmark.seconds(context, name, 36_000)
        Text(seconds?.let { "$name: 10 minutes of 1080p60 video takes about ${duration(it)} here." } ?: "Run the speed test to see how long $name takes.")
        SpeedTest(settings, changed)
    }
    Heading("Resolution")
    Chips(RESOLUTIONS, settings.shortSide) { changed { settings.shortSide = it } }
    var threshold by remember { mutableFloatStateOf(settings.threshold / 1_000_000f) }
    Heading("Compress videos above ${threshold.roundToInt()} Mbit/s")
    Text("For 1080p at 60 frames per second. Other sizes are scaled to match.")
    Slider(threshold, { threshold = it; settings.threshold = it.roundToInt() * 1_000_000 }, valueRange = 5f..40f)
}

@Composable
private fun SpeedTest(settings: Settings, changed: (() -> Unit) -> Unit) {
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
    Text("Fits a normal night: ${Benchmark.recommend(context)}")
}

@Composable
fun PhoneSettings() {
    val context = LocalContext.current
    fun request(action: String) {
        if (!open(context, action, "package:${context.packageName}")) {
            Toast.makeText(context, "Not available on this phone", Toast.LENGTH_SHORT).show()
        }
    }
    Column {
        if (!context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)) {
            OutlinedButton(onClick = { request(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) }) {
                Text("Let it work all night")
            }
        }
        if (Build.VERSION.SDK_INT >= 31 && !MediaStore.canManageMedia(context)) {
            OutlinedButton(onClick = { request(android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA) }) {
                Text("Skip Android's pop-up when replacing (optional)")
            }
        }
    }
}
