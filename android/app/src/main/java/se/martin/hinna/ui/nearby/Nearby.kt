package se.martin.hinna.ui.nearby

import android.Manifest
import android.content.Intent
import android.location.Location
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import se.martin.hinna.Container
import se.martin.hinna.container
import se.martin.hinna.model.Departure
import se.martin.hinna.model.Stop
import se.martin.hinna.model.TransitMode
import se.martin.hinna.model.modeRadiusM
import se.martin.hinna.ui.common.DepartureRow
import se.martin.hinna.ui.common.ErrorBanner
import se.martin.hinna.ui.common.composeColor
import se.martin.hinna.ui.common.rememberNow
import se.martin.hinna.ui.common.WalkLine
import se.martin.hinna.widget.WidgetRefreshWorker

/** [from] says which other stop a departure leaves from, when it isn't [stop] (merged directions). */
data class ModeGroup(
    val mode: TransitMode, val stop: Stop, val departures: List<Departure>, val more: List<Stop>,
    val from: Map<String, Stop> = emptyMap(),
)

/** Modes where each direction often has its own stop (opposite sides of the street). */
private val mergedModes = setOf(TransitMode.BUS, TransitMode.TRAM)

/**
 * One card per mode that covers both directions: walk the nearest few stops of the mode (by
 * walking distance) and keep every line + direction from the closest stop that serves it.
 * Departures you can't walk to in time are dropped for the farther stops.
 */
fun mergeDirections(mode: TransitMode, stops: List<Stop>, deps: Map<String, List<Departure>>, now: java.time.Instant, max: Int = 5):
    Pair<List<Departure>, Map<String, Stop>> {
    val first = stops.first()
    val seen = mutableSetOf<String>()
    val rows = mutableListOf<Departure>()
    val from = mutableMapOf<String, Stop>()
    for (s in stops) {
        val walk = s.walkMinutes ?: 0
        for (d in deps[s.key()].orEmpty().filter { it.transitMode == mode }.sortedBy { it.time }) {
            val key = d.line + "|" + d.destination
            if (key in seen) continue
            if (s.key() != first.key() && d.minutesUntil(now) < walk) continue   // can't make it
            seen += key
            rows += d
            if (s.key() != first.key()) from[d.id] = s
        }
    }
    val shown = rows.sortedBy { it.time }.take(max)
    return shown to from.filterKeys { k -> shown.any { it.id == k } }
}

/** How far a mode's closest stop is, relative to how far people normally walk for that mode (1.0 = at the limit). */
fun reach(mode: TransitMode, stop: Stop): Double =
    (stop.effectiveM ?: 0).toDouble() / (modeRadiusM[mode] ?: 1000)

/**
 * Which modes are worth showing: only those with a departure within the hour, and when at least one
 * mode is within normal walking distance, none that are further than that (in the countryside a
 * nearby bus beats a train station 4 km away). If nothing is close, the far options still show.
 */
fun <T> worthShowing(
    groups: List<T>, mode: (T) -> TransitMode, stop: (T) -> Stop, hasSoonDeparture: (T) -> Boolean,
    hasAnyDeparture: (T) -> Boolean = { true },
): List<T> {
    val soon = groups.filter(hasSoonDeparture)
    val close = soon.filter { reach(mode(it), stop(it)) <= 1.0 }
    if (close.isNotEmpty()) return close
    if (soon.isNotEmpty()) return soon
    // Nothing leaves within the hour (countryside, late night): show the nearest options that have
    // a later departure rather than an empty screen
    return groups.filter(hasAnyDeparture).sortedBy { reach(mode(it), stop(it)) }.take(2)
}

/** Closest stop for each mode within that mode's walking radius (guide §9.1a). */
data class FavoriteRow(val stop: Stop, val departures: List<Departure>)

data class NearbyState(
    val loading: Boolean = true,
    val needsPermission: Boolean = false,
    val waitingForFix: Boolean = false,
    val groups: List<ModeGroup> = emptyList(),
    val favorites: List<FavoriteRow> = emptyList(),
    val error: String? = null,
)

/**
 * Order modes by how close their nearest stop is relative to how far people walk for that mode:
 * 400 m to a bus (500 m radius) is "farther" than 600 m to the metro (1200 m radius).
 * Preferred modes get a mild boost rather than always winning.
 */
fun orderModes(perMode: Map<TransitMode, List<Stop>>, preferred: Set<TransitMode>): List<TransitMode> =
    perMode.keys.sortedBy { m ->
        val d = (perMode.getValue(m).first().effectiveM ?: 0).toDouble()
        val score = d / (modeRadiusM[m] ?: 1000)
        if (m in preferred) score * 0.75 else score
    }

/** Nearby is an overview: the next departure from each platform (each direction / stop position).
 *  The stop screen still lists everything. Without platform info, one per line and destination. */
fun nextPerPlatform(deps: List<Departure>, max: Int = 4): List<Departure> =
    deps.filter { !it.cancelled || it.platform == null }
        .distinctBy { it.platform ?: (it.line + "|" + it.destination) }
        .sortedBy { it.time }
        .take(max)

/** Closest stop for each mode within that mode's walking radius (guide §9.1a). */
fun closestPerMode(stops: List<Stop>): Map<TransitMode, List<Stop>> =
    TransitMode.selectable.associateWith { mode ->
        // Walking distance, not straight line: across water the "closest" stop can be a long walk.
        // No distance cut-off here: worthShowing() hides far modes when a close one exists, and in
        // the countryside the one bus stop 2 km away is exactly what you need to see.
        stops.filter { mode in it.modeSet }.sortedBy { it.effectiveM ?: 0 }
    }.filterValues { it.isNotEmpty() }

@OptIn(ExperimentalCoroutinesApi::class)
class NearbyViewModel(private val c: Container) : ViewModel() {
    val permission = MutableStateFlow(c.location.hasPermission())
    private val refresh = MutableStateFlow(0)
    private var last = NearbyState()

    private fun moved(a: Location, b: Location) = a.distanceTo(b) < 100f

    private val providerEpoch = MutableStateFlow(0)

    private val locations = combine(permission, providerEpoch) { ok, _ -> ok }.flatMapLatest { ok ->
        if (ok) c.location.updates(100f).distinctUntilChanged(::moved) else emptyFlow()
    }

    val state = combine(
        permission, locations.onStart<Location?> { emit(null) }, c.favorites.favorites, c.settings.settings, refresh,
    ) { perm, loc, favs, settings, _ -> Triple(perm, loc, favs) to settings }
        .flatMapLatest { (t, settings) ->
            val (perm, loc, favs) = t
            flow {
                if (loc != null) c.settings.saveLastLocation(loc.latitude, loc.longitude)
                while (true) {
                    emit(last.copy(loading = true, needsPermission = !perm, waitingForFix = perm && loc == null))
                    last = load(perm, loc, favs, settings.hiddenModes, settings.preferredModes)
                    emit(last)
                    WidgetRefreshWorker.kick(c)
                    delay(45_000)   // poll only while the screen is visible (WhileSubscribed)
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), NearbyState())

    private var providersSeen = c.location.networkLocationEnabled()
    fun onPermissionResult() {
        permission.value = c.location.hasPermission()
        // Location request was made with the providers enabled at the time; restart it if that changed
        val net = c.location.networkLocationEnabled()
        if (net != providersSeen) { providersSeen = net; providerEpoch.value++ }
    }
    fun reload() { refresh.value++ }
    fun toggleFavorite(s: Stop) = viewModelScope.launch { c.favorites.toggle(s) }
    fun setChip(m: TransitMode?) = viewModelScope.launch { c.settings.setLastChip(m) }

    private suspend fun load(
        perm: Boolean, loc: Location?, favs: List<Stop>, hidden: Set<TransitMode>, preferred: Set<TransitMode>,
    ): NearbyState = coroutineScope {
        var error: String? = null
        val favJob = async {
            favs.map { s ->
                // Favorites are saved without distance; add it from where you are now
                val withDistance = if (loc == null) s else {
                    val r = FloatArray(1)
                    Location.distanceBetween(loc.latitude, loc.longitude, s.lat, s.lon, r)
                    s.copy(distanceM = r[0].toInt())
                }
                async { FavoriteRow(withDistance, nextPerPlatform(runCatching { c.backend.departures(s) }.getOrElse { error = it.message; emptyList() })) }
            }.awaitAll()
        }
        val groups = if (loc == null) emptyList() else try {
            val stops = c.backend.nearbyStops(loc.latitude, loc.longitude, 3_000)
            val perMode = closestPerMode(stops).filterKeys { it !in hidden }
            // Fetch each chosen stop once, even if it is the closest for several modes. Bus and tram
            // also look at the next few stops, where the other direction of a line usually stops.
            val chosen = perMode.flatMap { (m, l) -> if (m in mergedModes) l.take(4) else l.take(1) }.distinctBy { it.key() }
            val deps = chosen.map { s -> async { s.key() to runCatching { c.backend.departures(s) }.getOrDefault(emptyList()) } }
                .awaitAll().toMap()
            val hour = java.time.Instant.now().plusSeconds(3600)
            worthShowing(orderModes(perMode, preferred).mapNotNull { mode ->
                val list = perMode[mode] ?: return@mapNotNull null
                val stop = list.first()
                if (mode in mergedModes) {
                    val (rows, from) = mergeDirections(mode, list.take(4), deps, java.time.Instant.now())
                    ModeGroup(mode, stop, rows, list.drop(1).filter { s -> from.values.none { it.key() == s.key() } }.take(3), from)
                } else ModeGroup(mode, stop, nextPerPlatform(deps[stop.key()].orEmpty().filter { it.transitMode == mode }), list.drop(1).take(3))
            }, { it.mode }, { it.stop }, { g -> g.departures.any { !it.cancelled && it.time.isBefore(hour) } },
                { g -> g.departures.any { !it.cancelled } })
        } catch (e: Exception) {
            error = e.message; last.groups
        }
        NearbyState(loading = false, needsPermission = !perm, waitingForFix = perm && loc == null,
            groups = groups, favorites = favJob.await(), error = error)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearbyScreen(onStop: (Stop) -> Unit, onSettings: () -> Unit, onDisruptions: () -> Unit) {
    val ctx = LocalContext.current
    val c = ctx.container
    val vm: NearbyViewModel = viewModel { NearbyViewModel(c) }
    val state by vm.state.collectAsStateWithLifecycle()
    val settings by c.settings.settings.collectAsStateWithLifecycle(null)
    val favKeys = state.favorites.map { it.stop.key() }.toSet()
    val now = rememberNow()
    val chip = settings?.lastChip
    val expanded = remember { mutableStateMapOf<TransitMode, Boolean>() }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.onPermissionResult() }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        vm.onPermissionResult()   // re-subscribe after returning from location settings
        onPauseOrDispose { }
    }
    LaunchedEffect(Unit) {
        if (!c.location.hasPermission()) launcher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(windowInsets = androidx.compose.foundation.layout.WindowInsets(0), title = { Text("Nearby", style = MaterialTheme.typography.displaySmall) }, actions = {
            IconButton(onClick = onDisruptions) { Icon(Icons.Default.Notifications, "Disruptions") }
            IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings") }
        })
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.height(4.dp))
        val modesPresent = state.groups.map { it.mode }
        LazyRow(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { FilterChip(selected = chip == null, onClick = { vm.setChip(null) }, label = { Text("All") }) }
            items(modesPresent) { m ->
                FilterChip(selected = chip == m, onClick = { vm.setChip(if (chip == m) null else m) }, label = { Text(m.label) })
            }
        }
        PullToRefreshBox(isRefreshing = false, onRefresh = vm::reload, modifier = Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                state.error?.let { item { ErrorBanner(it, Modifier.padding(vertical = 8.dp)) } }
                if (state.needsPermission) item {
                    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Location is off. Showing favorites only.")
                            TextButton(onClick = {
                                launcher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                            }) { Text("Allow location") }
                        }
                    }
                }
                if (state.waitingForFix && state.groups.isEmpty()) item {
                    if (!c.location.networkLocationEnabled()) Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Indoor location is off", fontWeight = FontWeight.Bold)
                            Text("Only GPS is available, which rarely works indoors. Turn on your phone's network " +
                                "location (GrapheneOS: Location services → Network location) to locate with Wi-Fi " +
                                "and cell towers, without Google.", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                            }) { Text("Open location settings") }
                        }
                    } else Text("Waiting for a location fix…", Modifier.padding(vertical = 12.dp), color = Color.Gray)
                }
                if (state.favorites.isNotEmpty() && chip == null) {
                    item { SectionTitle("Favorites") }
                    items(state.favorites, key = { "fav" + it.stop.key() }) { f ->
                        StopCard(f.stop, null, f.departures, now, true, onStop, vm::toggleFavorite)
                    }
                }
                // A favorite that is also the closest stop is shown once, under Favorites
                val groups = state.groups.filter { chip == null || it.mode == chip }
                    .filter { chip != null || it.stop.key() !in favKeys }

                groups.forEach { g ->
                    item(key = "g" + g.mode) {
                        StopCard(g.stop, g.mode, g.departures, now, g.stop.key() in favKeys, onStop, vm::toggleFavorite, g.from)
                    }
                    if (g.more.isNotEmpty()) item(key = "more" + g.mode) {
                        if (expanded[g.mode] == true) Column {
                            g.more.forEach { s ->
                                Row(Modifier.fillMaxWidth().clickable { onStop(s) }.padding(start = 18.dp, top = 8.dp, bottom = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(s.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                    WalkLine(s)
                                }
                            }
                        } else TextButton(onClick = { expanded[g.mode] = true }) { Text(if (g.more.size == 1) "1 more ${g.mode.label.lowercase()} stop nearby" else "${g.more.size} more ${g.mode.label.lowercase()} stops nearby") }
                    }
                }
                if (!state.loading && groups.isEmpty() && !state.needsPermission && !state.waitingForFix) item {
                    Text("No stops found nearby.", Modifier.padding(16.dp), color = Color.Gray)
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun SectionTitle(t: String) =
    Text(t, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))

@Composable
fun StopCard(
    stop: Stop, mode: TransitMode?, departures: List<Departure>, now: java.time.Instant, favorite: Boolean,
    onStop: (Stop) -> Unit, onStar: (Stop) -> Unit, from: Map<String, Stop> = emptyMap(),
) {
    val board = se.martin.hinna.ui.theme.HinnaTheme.board
    val edge = (mode ?: TransitMode.entries.firstOrNull { it in stop.modeSet })?.composeColor() ?: MaterialTheme.colorScheme.outline
    // A stop reads like a platform sign: a header band with the mode's colour on its edge,
    // then flat departure rows. No card shadows.
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(androidx.compose.foundation.layout.IntrinsicSize.Min)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                .background(board.sign)
                .clickable { onStop(stop) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(6.dp).fillMaxHeight().background(edge))
            Column(Modifier.weight(1f).padding(start = 12.dp, top = 10.dp, bottom = 10.dp)) {
                Text(stop.name, style = MaterialTheme.typography.titleMedium, color = board.onSign,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    mode?.let { Text(it.label, style = MaterialTheme.typography.labelMedium, color = edge) }
                    WalkLine(stop)
                }
            }
            IconButton(onClick = { onStar(stop) }) {
                Icon(Icons.Default.Star, if (favorite) "Remove favorite" else "Add favorite",
                    tint = if (favorite) board.minutesNow else board.quiet)
            }
        }
        Column(Modifier.padding(start = 6.dp, end = 2.dp, top = 2.dp)) {
            if (departures.isEmpty()) Text("No departures in the next hour", color = board.quiet,
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp, start = 12.dp))
            departures.forEach { d ->
                val other = from[d.id]
                DepartureRow(d, now, onClick = { onStop(other ?: stop) },
                    note = other?.let { o -> "from ${o.name}" + (o.walkMinutes?.let { m -> ", $m min walk" } ?: "") })
            }
        }
    }
}
