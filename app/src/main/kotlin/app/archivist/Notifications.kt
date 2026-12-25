package app.archivist

import android.net.Uri
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.format.Formatter

object Notifications {
    const val EVENING = 1
    const val MORNING = 2
    const val WORKING = 3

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

    fun morning(context: Context) {
        val items = Store.get(context).get(Status.REVIEW)
        if (items.isEmpty()) return
        val freed = Formatter.formatShortFileSize(context, items.sumOf { it.size - it.outputSize })
        manager(context).notify(
            MORNING,
            builder(context, "ask")
                .setContentTitle("I compressed these videos for you. Check if they're okay.")
                .setContentText("${plural(items.size)}, $freed can be freed.")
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
        if (now) builder.addAction(action(context, "Finish tonight", Scheduler.broadcast(context, Scheduler.FINISH)))
        manager(context).notify(PAUSED, builder.build())
    }

    fun cancelPaused(context: Context) = manager(context).cancel(PAUSED)

    private const val PAUSED = 5

    fun working(context: Context, text: String): Notification {
        manager(context)
        return builder(context, "work").setContentTitle("Compressing videos").setContentText(text).setOngoing(true).build()
    }

    /** A progress bar in the notification shade, updated while a video is compressed. */
    fun progress(context: Context, running: Running, startedByUser: Boolean) {
        manager(context)
        val builder = builder(context, "work")
            .setContentTitle((if (running.hot) "Cooling down, " else "Compressing: ") + running.describe(System.currentTimeMillis()))
            .setContentText(listOfNotNull(running.name, running.more.takeIf { it > 0 }?.let { "$it more waiting" }).joinToString(" · "))
            .addAction(action(context, "Pause", Scheduler.broadcast(context, Scheduler.PAUSE)))
            .setProgress(100, (running.done * 100).toInt(), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open(context, "queue"))
        // Android 16's "Live Update", also shown in the status bar. Google reserves it for work the user started.
        if (startedByUser && Build.VERSION.SDK_INT >= 36) {
            builder.extras.putBoolean("android.requestPromotedOngoing", true)
            builder.setShortCriticalText("${(running.done * 100).toInt()} %")
        }
        manager(context).notify(WORKING, builder.build())
    }

    fun cancelProgress(context: Context) = manager(context).cancel(WORKING)

    fun result(context: Context, item: Item, text: String) {
        val done = text.startsWith("Ready")
        manager(context).notify(
            100 + item.id.toInt(),
            builder(context, "ask")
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
        val page = Intent(Intent.ACTION_VIEW, Uri.parse(Updates.release(update)))
        manager.notify(
            NEWS,
            builder(context, "news")
                .setContentTitle("Archivist ${update.version} is ready")
                .setContentText("Tap to get the new version.")
                .setContentIntent(PendingIntent.getActivity(context, NEWS, page, PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build(),
        )
        return true
    }

    private const val NEWS = 4

    fun cancelEvening(context: Context) = manager(context).cancel(EVENING)
}
