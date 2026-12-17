package se.martin.hinna.widget

import android.content.Context
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import se.martin.hinna.App
import se.martin.hinna.Container
import se.martin.hinna.container
import se.martin.hinna.data.json
import se.martin.hinna.model.Departure
import se.martin.hinna.model.Stop
import se.martin.hinna.model.TransitMode
import se.martin.hinna.model.TripPlace
import se.martin.hinna.model.TripRequest
import se.martin.hinna.ui.nearby.closestPerMode
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/** What a widget shows. Stored in the widget's own Glance state so it re-renders reactively. */
@Serializable
data class BoardRow(
    val line: String, val dest: String, val mode: String, val epoch: Long, val cancelled: Boolean = false, val realtime: Boolean = true,
    /** Rows with the same key are one platform / one line+direction: the widget shows the next one only. */
    val key: String? = null,
    /** Which other stop this leaves from, when merged in from a nearby stop ("Fredhäll"). */
    val note: String? = null,
)

@Serializable
data class BoardSection(val title: String? = null, val rows: List<BoardRow>)

@Serializable
data class Board(val title: String, val sections: List<BoardSection>, val note: String? = null, val updatedAt: Long, val error: String? = null)

@Serializable
data class CommuteConfig(val from: TripPlace, val to: TripPlace, val swapAfterNoon: Boolean = true)

val CONFIG_KEY = stringPreferencesKey("config")
val BOARD_KEY = stringPreferencesKey("board")

fun Departure.toRow() = BoardRow(line, destination, mode, time.epochSecond, cancelled, realtime)

class WidgetRefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = runCatching {
        val c = applicationContext.container
        refreshFavorites(applicationContext, c)
        refreshNearby(applicationContext, c)
        refreshCommute(applicationContext, c)
    }.fold({ Result.success() }, { Result.retry() })

    companion object {
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "widget-refresh", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WidgetRefreshWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build()
            )
        }

        fun now(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "widget-refresh-now", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<WidgetRefreshWorker>()
                    .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build()
            )
        }

        private var lastKick = 0L

        /** Called when the app itself fetched departures: keeps widgets fresh at most every 2 min. */
        fun kick(@Suppress("UNUSED_PARAMETER") c: Container) {
            val t = System.currentTimeMillis()
            if (t - lastKick < 120_000) return
            lastKick = t
            now(App.instance)
        }
    }
}

class RefreshAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        WidgetRefreshWorker.now(context)
    }
}

private suspend fun save(context: Context, widget: GlanceAppWidget, id: GlanceId, board: Board) {
    updateAppWidgetState(context, id) { it[BOARD_KEY] = json.encodeToString(board) }
    widget.update(context, id)
}

private suspend fun ids(context: Context, cls: Class<out GlanceAppWidget>) =
    GlanceAppWidgetManager(context).getGlanceIds(cls)

suspend fun refreshFavorites(context: Context, c: Container) {
    val widget = FavoriteStopWidget()
    for (id in ids(context, FavoriteStopWidget::class.java)) {
        val prefs = getAppWidgetState(context, PreferencesGlanceStateDefinition, id)
        val stop = prefs[CONFIG_KEY]?.let { runCatching { json.decodeFromString<Stop>(it) }.getOrNull() }
            ?: c.favorites.current().firstOrNull() ?: continue
        val board = runCatching {
            Board(stop.name, listOf(BoardSection(null, c.backend.departures(stop).take(10).map { it.toRow() })),
                updatedAt = System.currentTimeMillis())
        }.getOrElse { Board(stop.name, emptyList(), updatedAt = System.currentTimeMillis(), error = it.message) }
        save(context, widget, id, board)
    }
}

suspend fun refreshNearby(context: Context, c: Container) {
    val list = ids(context, NearbyWidget::class.java)
    if (list.isEmpty()) return
    val settings = c.settings.current()
    val loc = c.location.lastKnown()?.let { it.latitude to it.longitude } ?: c.settings.lastLocation()
    val board = if (loc == null) Board("Nearby", emptyList(), "Open Hinna once to get your location", System.currentTimeMillis())
    else runCatching {
        val stops = c.backend.nearbyStops(loc.first, loc.second, 3_000)
        val perMode = closestPerMode(stops).filterKeys { it !in settings.hiddenModes }
        val modes = se.martin.hinna.ui.nearby.orderModes(perMode, settings.preferredModes)
        val now = Instant.now()
        val depCache = mutableMapOf<String, List<Departure>>()
        suspend fun depsOf(s: Stop) = depCache.getOrPut(s.key()) { runCatching { c.backend.departures(s) }.getOrDefault(emptyList()) }
        val sections = modes.map { m ->
            val first = perMode.getValue(m).first()
            val rows = if (m == TransitMode.BUS || m == TransitMode.TRAM) {
                // Same as the app: each line + direction from the nearest stop that serves it
                val owner = mutableMapOf<String, Stop>()
                val out = mutableListOf<BoardRow>()
                for (s in perMode.getValue(m).take(4)) {
                    val walk = s.walkMinutes ?: 0
                    for (d in depsOf(s).filter { it.transitMode == m }.sortedBy { it.time }) {
                        val key = d.line + "|" + d.destination
                        val o = owner.getOrPut(key) { s }
                        if (o.key() != s.key()) continue
                        if (s.key() != first.key() && d.minutesUntil(now) < walk) continue
                        if (out.count { it.key == key } >= 3) continue   // a few ahead, so the widget stays right between refreshes
                        out += d.toRow().copy(key = key, note = if (s.key() != first.key()) s.name else null)
                    }
                }
                out
            } else {
                depsOf(first).filter { it.transitMode == m }.sortedBy { it.time }
                    .map { d -> d.toRow().copy(key = d.platform ?: (d.line + "|" + d.destination)) }
                    .groupBy { it.key }.values.flatMap { it.take(3) }
            }
            Triple(m, first, BoardSection("${m.emoji} ${first.name}, ${first.walkMinutes ?: 1} min walk", rows.sortedBy { it.epoch }))
        }.let { all ->
            // Same rules as the app: something leaving within the hour, and no far modes when a close one exists
            val hour = now.plusSeconds(3600).epochSecond
            se.martin.hinna.ui.nearby.worthShowing(all, { it.first }, { it.second },
                { t -> t.third.rows.any { r -> !r.cancelled && r.epoch in now.epochSecond..hour } },
                { t -> t.third.rows.any { r -> !r.cancelled && r.epoch >= now.epochSecond } })
        }.take(3).map { it.third }
        Board("Nearby", sections, updatedAt = System.currentTimeMillis())
    }.getOrElse { Board("Nearby", emptyList(), updatedAt = System.currentTimeMillis(), error = it.message) }
    list.forEach { save(context, NearbyWidget(), it, board) }
}

suspend fun refreshCommute(context: Context, c: Container) {
    for (id in ids(context, CommuteWidget::class.java)) {
        val prefs = getAppWidgetState(context, PreferencesGlanceStateDefinition, id)
        val cfg = prefs[CONFIG_KEY]?.let { runCatching { json.decodeFromString<CommuteConfig>(it) }.getOrNull() } ?: continue
        val swap = cfg.swapAfterNoon && ZonedDateTime.now().hour >= 12
        val (from, to) = if (swap) cfg.to to cfg.from else cfg.from to cfg.to
        val title = "${from.name} → ${to.name}"
        val board = runCatching {
            val trips = c.backend.trips(TripRequest(from, to, stepFree = c.settings.current().stepFree))
            val now = Instant.now()
            val rows = trips.filter { (it.startTime ?: now) >= now.minusSeconds(60) }.take(3).mapNotNull { t ->
                val ride = t.firstRide ?: return@mapNotNull null
                BoardRow(ride.line ?: "", "arrive ${t.endTime?.let { e -> se.martin.hinna.ui.common.clockFmt.format(e) } ?: ""}",
                    ride.mode, (t.startTime ?: now).epochSecond)
            }
            val b = trips.firstOrNull()?.legs?.firstOrNull { it.boarding != null }?.boarding
            val note = b?.let { "${TransitMode.of(trips.first().legs.first { l -> l.boarding != null }.mode).emoji} board ${it.part}" +
                (it.car?.let { car -> " · car $car" } ?: "") }
            Board(title, listOf(BoardSection(null, rows)), note, System.currentTimeMillis())
        }.getOrElse { Board(title, emptyList(), updatedAt = System.currentTimeMillis(), error = it.message) }
        save(context, CommuteWidget(), id, board)
    }
}
