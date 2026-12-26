package app.archivist

import android.net.Uri
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.text.format.Formatter

object Notifications {
    const val EVENING = 1
    const val MORNING = 2
    const val WORKING = 3
    private const val NIGHT = 8

    private fun plural(n: Int) = if (n == 1) "1 video" else "$n videos"

    private fun manager(context: Context): NotificationManager {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("ask", "Evening plan and morning review", NotificationManager.IMPORTANCE_DEFAULT))
        manager.createNotificationChannel(NotificationChannel("work", "Compressing", NotificationManager.IMPORTANCE_LOW))
        return manager
    }

    private fun builder(context: Context, channel: String) =
        Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_stat)

    private fun open(context: Context, screen: String) = PendingIntent.getActivity(
        context, screen.hashCode(),
        Intent(context, MainActivity::class.java).putExtra("screen", screen)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(context: Context, label: String, intent: PendingIntent) =
        Notification.Action.Builder(null, label, intent).build()

    fun evening(context: Context, items: List<Item>) {
        val settings = Settings(context)
        val total = items.sumOf { it.size }
        val expected = items.sumOf {
            Rules.expectedSize(it.durationMs, Rules.scaled(Tuning.HARDWARE_BITRATE, it.width, it.height, it.fps))
        }
        val size = { bytes: Long -> Formatter.formatShortFileSize(context, bytes) }
        val asks = !settings.compressIfIgnored
        val text = "${size(total)}, expected to become about ${size(expected)}. Effort: ${settings.effort}."
        val builder = builder(context, "ask")
            .setContentTitle(plural(items.size) + if (asks) " can be compressed tonight" else " will be compressed tonight")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text + "\n" + items.take(5).joinToString("\n") { it.name }))
            .setContentIntent(open(context, "tonight"))
            .setAutoCancel(true)
        if (asks) builder.addAction(action(context, "Compress", Scheduler.broadcast(context, Scheduler.APPROVE)))
        builder.addAction(action(context, "Change", open(context, "tonight")))
        builder.addAction(action(context, "Not tonight", Scheduler.broadcast(context, Scheduler.DECLINE)))
        manager(context).notify(EVENING, builder.build())
    }

    /** Quiet, and gone as soon as the work starts. */
    fun night(context: Context) {
        if (!Settings(context).nightReminder) return
        manager(context).notify(
            NIGHT,
            builder(context, "work")
                .setContentTitle("It's compressing time")
                .setContentText(Night.waiting(context))
                .setStyle(Notification.BigTextStyle().bigText(Night.waiting(context)))
                .setContentIntent(open(context, "queue"))
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Android's own page for this app's notifications. */
    fun settings(context: Context) = context.startActivity(
        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName),
    )

    fun cancelNight(context: Context) = manager(context).cancel(NIGHT)

    fun report(context: Context, title: String, text: String) = manager(context).notify(
        MORNING,
        builder(context, "ask")
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open(context, if (Store.get(context).get(Status.REVIEW).isEmpty()) "queue" else "review"))
            .setAutoCancel(true)
            .build(),
    )

    fun morning(context: Context) {
        val items = Store.get(context).get(Status.REVIEW)
        if (items.isEmpty()) return
        Settings(context).remindedAt = System.currentTimeMillis()
        val full = items.sumOf { it.outputSize } >= Rules.UNCHECKED_LIMIT
        val freed = Formatter.formatShortFileSize(context, items.sumOf { it.size - it.outputSize })
        manager(context).notify(
            MORNING,
            builder(context, "ask")
                .setContentTitle("I compressed these videos for you. Check if they're okay.")
                .setContentText("${plural(items.size)}, $freed can be freed." + if (full) " No more are compressed until you check some." else "")
                .setContentIntent(open(context, "review"))
                .setAutoCancel(true)
                .build(),
        )
    }

    /** [now] when videos the user wanted right away are among them, which can be left to the night. */
    fun paused(context: Context, count: Int, now: Boolean) {
        val builder = builder(context, "work")
                .setContentTitle("Paused")
                .setContentText("${plural(count)} waiting. Finished parts are kept.")
                .addAction(action(context, "Resume", Scheduler.broadcast(context, Scheduler.RESUME)))
                .setContentIntent(open(context, "queue"))
        if (now) builder.addAction(action(context, "Move to tonight", Scheduler.broadcast(context, Scheduler.FINISH)))
        manager(context).notify(PAUSED, builder.build())
    }

    fun resumeTonight(context: Context, count: Int) = manager(context).notify(
        PAUSED,
        builder(context, "ask")
            .setContentTitle("Resume tonight?")
            .setContentText("${plural(count)} paused. Finished parts are kept.")
            .addAction(action(context, "Resume tonight", Scheduler.broadcast(context, Scheduler.RESUME_TONIGHT)))
            .setContentIntent(open(context, "queue"))
            .setAutoCancel(true)
            .build(),
    )

    fun cancelPaused(context: Context) = manager(context).cancel(PAUSED)

    private const val PAUSED = 5

    fun working(context: Context, text: String): Notification {
        manager(context)
        return builder(context, "work").setSmallIcon(R.drawable.ic_videos).setContentTitle("Compressing videos").setContentText(text).setOngoing(true).build()
    }

    /** A progress bar in the notification shade, updated while a video is compressed. */
    fun progress(context: Context, running: Running, startedByUser: Boolean, video: Uri) {
        manager(context)
        val builder = builder(context, "work")
            // Android insists on a small symbol; while working it is a plain video one, not the logo.
            .setSmallIcon(R.drawable.ic_videos)
            // The picture at the place in the video the work has got to.
            .setLargeIcon(frame(context, video, running))
            .setContentTitle((if (running.hot) "Cooling down, " else "Compressing: ") + running.describe(System.currentTimeMillis()))
            // Beside the picture the title has little room, so this goes on the line below.
            .setContentText(listOfNotNull(
                "Calculating time left".takeIf { running.secondsLeft(System.currentTimeMillis()) == null },
                running.name, running.more.takeIf { it > 0 }?.let { "$it more waiting" },
            ).joinToString(" · "))
            .addAction(action(context, "Pause", Scheduler.broadcast(context, Scheduler.PAUSE)))
        // Asked for right now: it can also be left to the night instead.
        if (startedByUser) builder.addAction(action(context, "Move to tonight", Scheduler.broadcast(context, Scheduler.FINISH)))
        builder
            .setProgress(100, (running.done * 100).toInt(), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open(context, "queue"))
        // Android 16's "Live Update", also shown in the status bar. Google reserves it for work the user started.
        if (startedByUser && Build.VERSION.SDK_INT >= 36 && Settings(context).statusPill) {
            builder.extras.putBoolean("android.requestPromotedOngoing", true)
            builder.setShortCriticalText("${(running.done * 100).toInt()} %")
        }
        manager(context).notify(WORKING, builder.build())
    }

    /** Read anew only every tenth of the way: once a second would take from the compressing. */
    private fun frame(context: Context, video: Uri, running: Running): Bitmap? {
        val key = running.id to (running.done * 10).toInt()
        shown?.let { (at, picture) -> if (at == key) return picture }
        val picture = runCatching {
            MediaMetadataRetriever().use {
                it.setDataSource(context, video)
                val millis = it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                it.getScaledFrameAtTime((millis * running.done).toLong().coerceAtLeast(1000) * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 384, 384)
            }
        }.getOrNull()
        shown = key to picture
        return picture
    }

    @Volatile private var shown: Pair<Pair<Long, Int>, Bitmap?>? = null

    fun cancelProgress(context: Context) = manager(context).cancel(WORKING)

    const val TESTING = 6
    private const val TESTED = 7

    fun testing(context: Context): Notification {
        manager(context)
        return builder(context, "work").setSmallIcon(R.drawable.ic_videos).setContentTitle("Making your quality test").setOngoing(true)
            .setContentIntent(open(context, "test")).build()
    }

    fun testReady(context: Context, name: String) = manager(context).notify(
        TESTED,
        builder(context, "ask").setContentTitle("Your quality test is ready").setContentText(name)
            .setContentIntent(open(context, "test")).setAutoCancel(true).build(),
    )

    fun seenTest(context: Context) = manager(context).cancel(TESTED)

    fun result(context: Context, item: Item, text: String) {
        val done = text.startsWith("Ready")
        // A channel's sound is fixed once it exists, so there is one of each.
        val loud = Settings(context).readySound
        val channel = if (loud) "ready_sound" else "ready_quiet"
        manager(context).createNotificationChannel(
            NotificationChannel(
                channel, if (loud) "Video ready, with sound" else "Video ready, silent",
                if (loud) NotificationManager.IMPORTANCE_DEFAULT else NotificationManager.IMPORTANCE_LOW,
            ),
        )
        manager(context).notify(
            RESULT + item.id.toInt(),
            builder(context, channel)
                .setContentTitle(item.name)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open(context, if (done) "review" else "history"))
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Once per version. False when notifications are off, so it can be said later. */
    fun newVersion(context: Context, update: Update): Boolean {
        val manager = manager(context)
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel("news", "New versions", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(
            NEWS,
            builder(context, "news")
                .setContentTitle("Archivist ${update.version} is ready")
                .setContentText("Tap to get the new version.")
                .setContentIntent(open(context, "home"))
                .setAutoCancel(true)
                .build(),
        )
        return true
    }

    private const val NEWS = 4

    /**
     * Takes away what has been dealt with, so that nothing about a sorted video stays hanging.
     * Called whenever anything changes, and when the app is opened.
     */
    fun tidy(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val shown = manager.activeNotifications.map { it.id }
        if (shown.isEmpty()) return
        val store = Store.get(context)
        shown.filter { it >= RESULT }.forEach {
            val status = store.byId((it - RESULT).toLong())?.status
            if (status != Status.REVIEW && status != Status.SKIPPED) manager.cancel(it)
        }
        if (MORNING in shown && store.get(Status.REVIEW).isEmpty()) manager.cancel(MORNING)
        if (PAUSED in shown && store.get(Status.PAUSED).isEmpty()) manager.cancel(PAUSED)
        if (EVENING in shown && store.get(Status.PLANNED).none { !it.urgent }) manager.cancel(EVENING)
    }

    /** History has been looked at, so "not compressed" has been read. */
    fun seenHistory(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val store = Store.get(context)
        manager.activeNotifications.filter { it.id >= RESULT && store.byId((it.id - RESULT).toLong())?.status == Status.SKIPPED }
            .forEach { manager.cancel(it.id) }
    }

    /** The newer version is now the installed one. */
    fun cancelNews(context: Context) = manager(context).cancel(NEWS)

    private const val RESULT = 100

    fun cancelEvening(context: Context) = manager(context).cancel(EVENING)
}
