package app.archivist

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
            Rules.expectedSize(it.durationMs, Rules.scaled(settings.quality.bitrateAt1080p60, it.width, it.height, it.fps))
        }
        val size = { bytes: Long -> Formatter.formatShortFileSize(context, bytes) }
        val asks = !settings.compressIfIgnored
        val text = "${size(total)}, expected to become about ${size(expected)}. Quality: ${settings.quality.label}."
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
            .addAction(action(context, "Stop", Scheduler.broadcast(context, Scheduler.STOP)))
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

    fun cancelEvening(context: Context) = manager(context).cancel(EVENING)
}
