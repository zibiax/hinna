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
/** Favorite-stop widget config meaning "the closest stop, wherever I am" (also the default) */
const val NEAREST = "nearest"
val BOARD_KEY = stringPreferencesKey("board")

fun Departure.toRow() = BoardRow(line, destination, mode, time.epochSecond, cancelled, realtime)

class WidgetRefreshWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val c = applicationContext.container
        // Each kind on its own: one failing must not leave the others stale
        val given = inputData.getDouble("lat", Double.NaN).takeUnless { it.isNaN() }?.let { la ->
            la to inputData.getDouble("lon", 0.0)
        }
        val here = Here(c, given)
        val results = listOf(
            runCatching { refreshFavorites(applicationContext, c, here) },
            runCatching { refreshNearby(applicationContext, c, here) },
            runCatching { refreshCommute(applicationContext, c) },
        )
        WidgetLocation.sync(applicationContext)
        return if (results.any { it.exceptionOrNull().let { e -> e != null && e !is kotlinx.coroutines.CancellationException } }) Result.retry()
        else Result.success()
    }

    companion object {
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "widget-refresh", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WidgetRefreshWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build()
            )
        }

        /** Refresh now; [at] is a position just received (saves waiting for a new fix). */
        fun now(context: Context, at: android.location.Location? = null) {
            val data = androidx.work.Data.Builder()
            if (at != null) data.putDouble("lat", at.latitude).putDouble("lon", at.longitude)
            WorkManager.getInstance(context).enqueueUniqueWork(
                "widget-refresh-now", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<WidgetRefreshWorker>().setInputData(data.build())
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

/** The position for this refresh, looked up once and shared by the widgets that need it. */
class Here(private val c: Container, private val given: Pair<Double, Double>?) {
    private var done = false
    private var value: Pair<Pair<Double, Double>?, String?> = null to null
    suspend fun get(): Pair<Pair<Double, Double>?, String?> {
        if (!done) { value = widgetPosition(c, given); done = true }
        return value
    }
}

/** A starred stop this close beats the generally closest station */
private const val FAVORITE_NEAR_M = 600

/** "Within reason": the closest stop worth showing. A nearby favorite first; else the top stop
 *  of the app's Nearby ranking (rail counts as closer than buses, hidden modes are skipped)
 *  that has something leaving within the hour. */
private suspend fun closestStop(c: Container, at: Pair<Double, Double>): Stop? {
    val here = android.location.Location("here").apply { latitude = at.first; longitude = at.second }
    fun dist(s: Stop) = here.distanceTo(android.location.Location("s").apply { latitude = s.lat; longitude = s.lon })
    c.favorites.current().map { it to dist(it) }.filter { it.second <= FAVORITE_NEAR_M }.minByOrNull { it.second }
        ?.let { (s, d) -> return s.copy(distanceM = d.toInt()) }
    val settings = c.settings.current()
    val stops = c.backend.nearbyStops(at.first, at.second, 3_000)
    val perMode = closestPerMode(stops).filterKeys { it !in settings.hiddenModes }
    val ranked = se.martin.hinna.ui.nearby.orderModes(perMode, settings.preferredModes).map { perMode.getValue(it).first() }.distinctBy { it.key() }
    val hour = Instant.now().plusSeconds(3600)
    for (s in ranked.take(4)) {
        val deps = runCatching { c.backend.departures(s) }.getOrDefault(emptyList())
        if (deps.any { !it.cancelled && it.time.isBefore(hour) }) return s
    }
    return ranked.firstOrNull()
}

suspend fun refreshFavorites(context: Context, c: Container, here: Here) {
    val widget = FavoriteStopWidget()
    for (id in ids(context, FavoriteStopWidget::class.java)) {
        val prefs = getAppWidgetState(context, PreferencesGlanceStateDefinition, id)
        // No stop chosen (the launcher may skip the setup screen) = follow you
        val fixed = prefs[CONFIG_KEY]?.takeIf { it != NEAREST }?.let { runCatching { json.decodeFromString<Stop>(it) }.getOrNull() }
        val now = System.currentTimeMillis()
        val board = runCatching {
            var note: String? = null
            val stop = fixed ?: run {
                val (at, locNote) = here.get()
                note = locNote
                at?.let { closestStop(c, it) }
            } ?: return@runCatching Board("Closest stop", emptyList(), note ?: "No stops within 3 km", now)
            val title = if (fixed != null) stop.name else "📍 ${stop.name}" + (stop.walkMinutes?.let { ", $it min walk" } ?: "")
            Board(title, listOf(BoardSection(null, c.backend.departures(stop).take(10).map { it.toRow() })), note, updatedAt = now)
        }.getOrElse { Board(fixed?.name ?: "Closest stop", emptyList(), updatedAt = now, error = it.message) }
        save(context, widget, id, board)
    }
}

/** Where the Nearby widget should look: a position just handed over, a fresh fix, a recent
 *  last-known one, or (with a note saying how old it is) where Hinna was last opened. */
private suspend fun widgetPosition(c: Container, given: Pair<Double, Double>?): Pair<Pair<Double, Double>?, String?> {
    if (given != null) return given to null
    val now = System.currentTimeMillis()
    val recent = c.location.lastKnown()?.takeIf { now - it.time < 2 * 60_000 }
    val fix = recent ?: c.location.current(20_000)
        ?: c.location.lastKnown()?.takeIf { now - it.time < 15 * 60_000 }
    if (fix != null) {
        c.settings.saveLastLocation(fix.latitude, fix.longitude)
        return (fix.latitude to fix.longitude) to null
    }
    val saved = c.settings.lastLocation() ?: return null to (
        if (!c.location.hasPermission()) "Open Hinna and allow location" else "Open Hinna once to get your location")
    val at = c.settings.lastLocationAt()
    val old = at == null || now - at > 30 * 60_000
    val why = if (!c.location.hasBackgroundPermission()) "Allow location all the time in Hinna's settings to follow you"
        else "No position right now"
    return saved to (if (old) "Where you were ${at?.let { se.martin.hinna.ui.common.clockFmt.format(Instant.ofEpochMilli(it)) } ?: "earlier"}. $why" else null)
}

suspend fun refreshNearby(context: Context, c: Container, here: Here) {
    val list = ids(context, NearbyWidget::class.java)
    if (list.isEmpty()) return
    val settings = c.settings.current()
    val (loc, locNote) = here.get()
    val board = if (loc == null) Board("Nearby", emptyList(), locNote, System.currentTimeMillis())
    else runCatching {
        // "Within reason": stops you could walk to (the app's own limit for far rail stations)
        val stops = c.backend.nearbyStops(loc.first, loc.second, 3_000)
        if (stops.isEmpty()) return@runCatching Board("Nearby", emptyList(), locNote ?: "No stops within 3 km", System.currentTimeMillis())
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
        Board("Nearby", sections, locNote, updatedAt = System.currentTimeMillis())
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
