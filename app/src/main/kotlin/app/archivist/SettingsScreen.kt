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
            Heading("Quality")
            Chips(Quality.entries.map { it to it.label }, settings.quality.takeIf { settings.crf == it.crf }) {
                changed { settings.quality = it }
            }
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
                Text("Optional. It helps pick the right effort for one night.")
                SpeedTest(settings) { changed(it) }
            }
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide advanced" else "Advanced") }
            if (advanced) Advanced(settings) { changed(it) }

            PhoneSettings()
            TextButton(onClick = { open(context, Intent.ACTION_VIEW, "https://dontkillmyapp.com") }) {
                Text("Phone stops apps at night? Help for your brand")
            }
            Button(
                enabled = readable && settings.folders.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                onClick = {
                    // Only videos from now on go into the automatic round; older ones are offered separately.
                    if (!settings.setupDone) settings.since = System.currentTimeMillis() / 1000
                    settings.setupDone = true
                    Scheduler.scheduleEvening(context)
                    ChargeWorker.schedule(context)
                    done()
                },
            ) { Text(if (first) "Save" else "Done") }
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

    // The video chip has neither an effort setting nor a quality number, so they are hidden.
    if (settings.softwareAtNight || settings.softwareNow) {
        var effort by remember { mutableFloatStateOf(EFFORTS.indexOf(settings.effort).toFloat()) }
        val name = EFFORTS[effort.roundToInt()]
        Heading("Effort: $name")
        Slider(effort, { effort = it; settings.effort = EFFORTS[it.roundToInt()] }, valueRange = 0f..4f, steps = 3)
        // Ten minutes of 1080p60 is 36 000 frames.
        val seconds = Benchmark.seconds(context, name, 36_000)
        Text(seconds?.let { "10 minutes of 1080p60 video takes about ${duration(it)} here." } ?: "Run the speed test to see how long this takes.")
        var crf by remember { mutableFloatStateOf(settings.crf.toFloat()) }
        Heading("Quality number: ${crf.roundToInt()}")
        Text("Lower is better and larger. 21 to 23 is high quality. The size depends on the video; the Library can predict it.")
        Slider(crf, { crf = it; settings.crf = it.roundToInt() }, valueRange = 16f..30f, steps = 13)
        SpeedTest(settings, changed)
    }
    if (!settings.softwareAtNight || !settings.softwareNow) {
        val bytes = Rules.expectedSize(600_000, settings.quality.bitrateAt1080p60)
        Text("With the video chip, 10 minutes of 1080p60 becomes about ${size(bytes)}.")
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
                val best = Benchmark.run(context) { measuring = "Measuring $it…" }
                measuring = null
                changed { settings.effort = best }
            }
        },
    ) { Text(measuring ?: "Test this phone's speed (about 2 minutes)") }
    Text("Recommended for a normal night: ${Benchmark.recommend(context)}")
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
