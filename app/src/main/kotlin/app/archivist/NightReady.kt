package app.archivist

import android.app.ActivityManager
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
import android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
import android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA
import android.provider.Settings.EXTRA_APP_PACKAGE
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/**
 * Counts every return to the app. What the phone allows is changed outside it, so anything that
 * shows such a setting reads this and looks again.
 */
object Phone {
    var returns by mutableIntStateOf(0)
}

/** One thing the phone has to allow. [done] is null when Android cannot tell us. */
class Step(val title: String, val how: String, val done: Boolean?, val button: String, val open: (Context) -> Unit)

/** What stands between Archivist and a night of work. */
object NightReady {
    /** Makers known to close apps at night on top of Android's own rules, and where they hide the switch. */
    private val BRANDS = mapOf(
        "samsung" to "Settings, Battery, Background usage limits: add Archivist to \"Never sleeping apps\".",
        "xiaomi" to "Press and hold the Archivist icon, App info: turn on Autostart, and set Battery saver to \"No restrictions\".",
        "redmi" to "Press and hold the Archivist icon, App info: turn on Autostart, and set Battery saver to \"No restrictions\".",
        "poco" to "Press and hold the Archivist icon, App info: turn on Autostart, and set Battery saver to \"No restrictions\".",
        "huawei" to "Settings, Battery, App launch: set Archivist to manage by hand and switch all three on.",
        "honor" to "Settings, Battery, App launch: set Archivist to manage by hand and switch all three on.",
        "oppo" to "App info, Battery usage: allow background activity and auto-launch.",
        "realme" to "App info, Battery usage: allow background activity and auto-launch.",
        "oneplus" to "App info, Battery usage: allow background activity, and turn on auto-launch if it is there.",
        "vivo" to "Settings, Battery: allow Archivist high background power use, and turn on Autostart.",
    )

    private fun brand() = Build.MANUFACTURER.lowercase()

    private fun prefs(context: Context) = context.getSharedPreferences("night", Context.MODE_PRIVATE)

    private fun show(context: Context, action: String, data: String? = "package:${context.packageName}", more: Intent.() -> Unit = {}) {
        val intent = Intent(action).apply { if (data != null) this.data = Uri.parse(data); more() }
        runCatching { context.startActivity(intent) }
            .onFailure { Toast.makeText(context, "Open this in your phone's settings", Toast.LENGTH_LONG).show() }
    }

    fun steps(context: Context): List<Step> {
        val power = context.getSystemService(PowerManager::class.java)
        val activity = context.getSystemService(ActivityManager::class.java)
        val bucket = context.getSystemService(UsageStatsManager::class.java).appStandbyBucket
        // 45 is Android's "restricted" drawer, where jobs run about once a day.
        val restricted = activity.isBackgroundRestricted || bucket >= 45
        val list = mutableListOf(
            Step(
                "Run all night", "Without this Android stops the work every few minutes. Tap Allow.",
                power.isIgnoringBatteryOptimizations(context.packageName), "Allow",
            ) { show(it, ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) },
            Step(
                "Notifications", "So you get the evening question, progress and the morning review.",
                context.getSystemService(NotificationManager::class.java).areNotificationsEnabled(), "Turn on",
            ) { show(it, ACTION_APP_NOTIFICATION_SETTINGS, null) { putExtra(EXTRA_APP_PACKAGE, context.packageName) } },
        )
        if (restricted) list += Step(
            "Remove the battery restriction", "In the page that opens: Battery (or App battery usage), then Unrestricted.",
            false, "Open",
        ) { show(it, ACTION_APPLICATION_DETAILS_SETTINGS) }
        BRANDS[brand()]?.let { how ->
            val confirmed = prefs(context).getBoolean("brand", false)
            list += Step(
                "Your ${Build.MANUFACTURER} phone's own switch", how,
                if (confirmed) true else null, "Open",
            ) { show(it, ACTION_APPLICATION_DETAILS_SETTINGS) }
        }
        return list
    }

    fun confirmBrand(context: Context) {
        prefs(context).edit().putBoolean("brand", true).apply()
        Phone.returns++
    }

    fun help(context: Context) = show(
        context, Intent.ACTION_VIEW, "https://dontkillmyapp.com/" + if (brand() in BRANDS) brand() else "",
    )

    /** The night was wanted: from now it should start. */
    fun planned(context: Context) {
        if (!prefs(context).contains("planned")) prefs(context).edit().putLong("planned", System.currentTimeMillis()).apply()
    }

    /** It started, or is no longer wanted. */
    fun answered(context: Context) = prefs(context).edit().remove("planned").apply()

    /** True when a night went by without the work ever starting. */
    fun missed(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val planned = prefs(context).getLong("planned", 0)
        return planned != 0L && now - planned > 20 * 3_600_000L
    }
}

/** The steps with their state. [onlyOpen] leaves out what is already allowed. */
@Composable
fun NightSteps(onlyOpen: Boolean = false) {
    val context = LocalContext.current
    val returns = Phone.returns
    val steps = remember(returns) { NightReady.steps(context) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        steps.filter { !onlyOpen || it.done != true }.forEach { step ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(step.title, style = MaterialTheme.typography.titleSmall)
                    if (step.done != true) Text(step.how, style = MaterialTheme.typography.bodySmall)
                }
                if (step.done == true) {
                    Icon(painterResource(R.drawable.ic_review_on), "Done", tint = MaterialTheme.colorScheme.primary)
                } else {
                    OutlinedButton(onClick = { step.open(context) }) { Text(step.button) }
                }
            }
            // Android cannot say whether a maker's own switch is on, so the person does.
            if (step.done == null) TextButton(onClick = { NightReady.confirmBrand(context) }) { Text("I've done this") }
        }
    }
}

/** On the home screen, only while something is still in the way. */
@Composable
fun NightCard() {
    val context = LocalContext.current
    val returns = Phone.returns
    val open = remember(returns) { NightReady.steps(context).any { it.done != true } }
    val missed = remember(returns) { NightReady.missed(context) }
    if (!open && !missed) return
    Panel {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (missed) "Last night nothing ran" else "Let it work at night", style = MaterialTheme.typography.titleMedium)
            if (missed) Text(
                "Was the phone plugged in and left alone? If it was, your phone may be closing Archivist.",
                style = MaterialTheme.typography.bodyMedium,
            )
            NightSteps(onlyOpen = true)
            if (missed) TextButton(onClick = { NightReady.help(context) }) { Text("Help for your phone") }
        }
    }
}

/** Not needed for night work, but saves a tap each morning. */
@Composable
fun SkipPopup() {
    val context = LocalContext.current
    val returns = Phone.returns
    val allowed = remember(returns) { Build.VERSION.SDK_INT < 31 || MediaStore.canManageMedia(context) }
    if (!allowed) {
        OutlinedButton(onClick = {
            runCatching {
                context.startActivity(Intent(ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:${context.packageName}")))
            }.onFailure { Toast.makeText(context, "Not available on this phone", Toast.LENGTH_SHORT).show() }
        }) { Text("Skip Android's pop-up when replacing (optional)") }
    }
}
