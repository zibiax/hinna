package se.martin.hinna.disruptions

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import se.martin.hinna.Container
import se.martin.hinna.MainActivity
import se.martin.hinna.R
import se.martin.hinna.container
import se.martin.hinna.model.Disruption
import se.martin.hinna.model.DisruptionQuery
import se.martin.hinna.model.WatchStop
import java.util.concurrent.TimeUnit

const val CHANNEL_DISRUPTIONS = "disruptions"
const val EXTRA_OPEN_DISRUPTIONS = "open_disruptions"

/** What the user follows: lines they chose, plus their favorite stops. */
suspend fun watchQuery(c: Container, here: Pair<Double, Double>?): DisruptionQuery = DisruptionQuery(
    lat = here?.first, lon = here?.second,
    lines = c.follows.current(),
    stops = c.favorites.current().map { WatchStop(it.country, it.id, it.name, it.lat, it.lon) },
)

/**
 * Checks followed lines and favorite stops every 15 minutes (WorkManager runs on Android's own
 * JobScheduler, so this works without Google push) and notifies each new disruption once.
 */
class DisruptionWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext.container
        val q = watchQuery(c, null)
        if (q.lines.isEmpty() && q.stops.isEmpty()) return Result.success()
        val found = runCatching { c.backend.disruptions(q) }.getOrElse { return Result.retry() }
            .filter { it.match == "line" || it.match == "stop" }
        val fresh = c.follows.markNew(found.map { it.id })
        found.filter { it.id in fresh }.take(5).forEach { notify(applicationContext, it) }
        return Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            ensureChannel(context)
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "disruption-check", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<DisruptionWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build()
            )
        }
    }
}

fun ensureChannel(context: Context) {
    if (Build.VERSION.SDK_INT < 26) return
    val nm = context.getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(
        NotificationChannel(CHANNEL_DISRUPTIONS, "Disruptions", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Disruptions on lines you follow and at your favorite stops"
        }
    )
}

fun canNotify(context: Context) = Build.VERSION.SDK_INT < 33 ||
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

private fun notify(context: Context, d: Disruption) {
    if (!canNotify(context)) return
    val lines = d.lines.take(4).joinToString(", ") { it.line }
    val title = if (lines.isNotEmpty()) "Line $lines: ${d.title}" else d.title
    val open = PendingIntent.getActivity(
        context, d.id.hashCode(),
        Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN_DISRUPTIONS, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val n = NotificationCompat.Builder(context, CHANNEL_DISRUPTIONS)
        .setSmallIcon(R.drawable.ic_disruption)
        .setContentTitle(title)
        .setContentText(d.description.ifBlank { d.stops.firstOrNull()?.name ?: "" })
        .setStyle(NotificationCompat.BigTextStyle().bigText(d.description.ifBlank { d.title }))
        .setPriority(if (d.severity == "severe") NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
        .setContentIntent(open)
        .setAutoCancel(true)
        .build()
    runCatching { NotificationManagerCompat.from(context).notify(d.id.hashCode(), n) }
}
