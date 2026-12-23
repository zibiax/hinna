package se.martin.hinna.ui.trip

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.material.icons.filled.MyLocation
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.maplibre.android.geometry.LatLng
import se.martin.hinna.Container
import se.martin.hinna.container
import se.martin.hinna.map.OsmMap
import se.martin.hinna.map.RouteSegment
import se.martin.hinna.model.Feedback
import se.martin.hinna.model.Leg
import se.martin.hinna.model.Place
import se.martin.hinna.model.TransitMode
import se.martin.hinna.model.Trip
import se.martin.hinna.model.TripPlace
import se.martin.hinna.model.TripRequest
import se.martin.hinna.model.parseTime
import se.martin.hinna.ui.common.BoardingAdvice
import se.martin.hinna.ui.common.ErrorBanner
import se.martin.hinna.ui.common.LineChip
import se.martin.hinna.ui.common.clockFmt
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

data class TripUi(
    val from: TripPlace? = null,           // null = my location
    val to: TripPlace? = null,
    val time: ZonedDateTime? = null,       // null = now
    val arriveBy: Boolean = false,
    val loading: Boolean = false,
    val trips: List<Trip> = emptyList(),
    val selected: Int? = null,
    val error: String? = null,
    val avoid: List<se.martin.hinna.model.LineRef> = emptyList(),
    val loadingEarlier: Boolean = false,
    val loadingLater: Boolean = false,
    val fewestTransfers: Boolean = false,  // loaded from settings
)

class TripViewModel(private val c: Container) : ViewModel() {
    val ui = MutableStateFlow(TripUi())
    val suggestions = MutableStateFlow<List<Place>>(emptyList())
    private var searchJob: Job? = null

    fun consumePrefill() {
        c.tripAvoid.value?.let { av ->
            c.tripAvoid.value = null
            ui.value = ui.value.copy(avoid = (ui.value.avoid + av).distinct(), selected = null)
            if (ui.value.to != null) search()
        }
        val p = c.tripPrefill.value ?: return
        c.tripPrefill.value = null
        ui.value = ui.value.copy(from = p.first, to = p.second ?: ui.value.to, trips = emptyList(), selected = null)
    }

    fun avoid(lines: List<se.martin.hinna.model.LineRef>) {
        ui.value = ui.value.copy(avoid = (ui.value.avoid + lines).distinct(), selected = null); search()
    }

    fun allow(line: se.martin.hinna.model.LineRef) {
        ui.value = ui.value.copy(avoid = ui.value.avoid - line); search()
    }

    fun searchPlaces(q: String) {
        searchJob?.cancel()
        if (q.trim().length < 2) { suggestions.value = emptyList(); return }
        searchJob = viewModelScope.launch {
            delay(250)
            val here = c.location.lastKnown()
            suggestions.value = runCatching { c.backend.places(q.trim(), here?.latitude, here?.longitude) }.getOrDefault(emptyList())
        }
    }

    fun setFrom(p: TripPlace?) { ui.value = ui.value.copy(from = p); suggestions.value = emptyList(); search() }
    fun setTo(p: TripPlace?) { ui.value = ui.value.copy(to = p); suggestions.value = emptyList(); search() }
    fun swap() { ui.value = ui.value.copy(from = ui.value.to, to = ui.value.from); search() }
    fun setTime(t: ZonedDateTime?, arriveBy: Boolean) { ui.value = ui.value.copy(time = t, arriveBy = arriveBy); search() }
    fun select(i: Int?) { ui.value = ui.value.copy(selected = i) }

    init {
        viewModelScope.launch { ui.value = ui.value.copy(fewestTransfers = c.settings.current().fewestTransfers) }
    }

    fun setFewestTransfers(v: Boolean) {
        if (v == ui.value.fewestTransfers) return
        ui.value = ui.value.copy(fewestTransfers = v)
        viewModelScope.launch { c.settings.setFewestTransfers(v) }
        search()
    }

    private suspend fun fromPlace(u: TripUi): TripPlace? =
        u.from ?: c.location.lastKnown()?.let { TripPlace(name = "My location", lat = it.latitude, lon = it.longitude) }
            ?: c.settings.lastLocation()?.let { (la, lo) -> TripPlace(name = "My location", lat = la, lon = lo) }

    private suspend fun request(u: TripUi, from: TripPlace, to: TripPlace, time: ZonedDateTime?, arriveBy: Boolean): TripRequest {
        val st = c.settings.current()
        // Always with seconds: OffsetDateTime.toString() drops ":00" seconds
        val iso = time?.toOffsetDateTime()?.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        return TripRequest(from, to, iso, arriveBy, st.stepFree, u.avoid, st.allowSeparateTickets,
            prefer = if (u.fewestTransfers) "fewest_transfers" else "fastest")
    }

    private fun tripKey(t: Trip) = t.start + "|" + t.end + "|" + t.legs.joinToString(",") { (it.line ?: it.mode) }

    /** Merge new trips into the list: no duplicates, sorted by arrival (fewest changes first if
     *  that's the preference), "Fastest" recomputed. */
    private fun merge(old: List<Trip>, new: List<Trip>): List<Trip> {
        val byArrival = compareBy<Trip>({ it.endTime }, { it.startTime })
        val order = if (ui.value.fewestTransfers) compareBy<Trip> { it.changes }.then(byArrival) else byArrival
        val all = (old + new).distinctBy(::tripKey).sortedWith(order)
        val fastest = all.minByOrNull { t -> java.time.Duration.between(t.startTime ?: return@minByOrNull Long.MAX_VALUE, t.endTime ?: return@minByOrNull Long.MAX_VALUE).toMinutes() }
        return all.map { it.copy(fastest = all.size > 1 && it === fastest) }
    }

    /** Pull down: departures before the first one shown. Steps back further until something new turns up. */
    fun loadEarlier() = viewModelScope.launch {
        val u = ui.value
        val to = u.to ?: return@launch
        val from = fromPlace(u) ?: return@launch
        val first = u.trips.mapNotNull { it.startTime }.minOrNull() ?: run { search(); return@launch }
        ui.value = u.copy(loadingEarlier = true, error = null)
        var added = emptyList<Trip>()
        for (back in listOf(30L, 60L, 120L, 240L)) {
            val at = first.minusSeconds(back * 60).atZone(ZoneId.systemDefault())
            val got = runCatching { c.backend.trips(request(u, from, to, at, false)) }.getOrElse { ui.value = ui.value.copy(error = it.message); break }
            added = got.filter { t -> t.startTime?.isBefore(first) == true }
            if (added.isNotEmpty()) break
        }
        ui.value = ui.value.copy(loadingEarlier = false, trips = merge(ui.value.trips, added),
            error = if (added.isEmpty() && ui.value.error == null) "No earlier connections" else ui.value.error)
    }

    /** "Later trips": departures after the last one shown. */
    fun loadLater() = viewModelScope.launch {
        val u = ui.value
        val to = u.to ?: return@launch
        val from = fromPlace(u) ?: return@launch
        val last = u.trips.mapNotNull { it.startTime }.maxOrNull() ?: return@launch
        ui.value = u.copy(loadingLater = true, error = null)
        val got = runCatching { c.backend.trips(request(u, from, to, last.plusSeconds(60).atZone(ZoneId.systemDefault()), false)) }
            .getOrElse { ui.value = ui.value.copy(loadingLater = false, error = it.message); return@launch }
        ui.value = ui.value.copy(loadingLater = false, trips = merge(ui.value.trips, got.filter { t -> t.startTime?.isAfter(last) == true }))
    }

    fun search() = viewModelScope.launch {
        val u = ui.value
        val to = u.to ?: return@launch
        val from = fromPlace(u)
        if (from == null) { ui.value = u.copy(error = "No location yet: choose a From stop"); return@launch }
        ui.value = u.copy(loading = true, error = null, selected = null)
        val req = request(u, from, to, u.time, u.arriveBy)
        ui.value = runCatching { c.backend.trips(req) }
            .fold({ ui.value.copy(loading = false, trips = merge(emptyList(), it), error = if (it.isEmpty())
                (if (u.avoid.isNotEmpty()) "No connections without line ${u.avoid.joinToString(", ") { a -> a.line }}. Remove a line below to allow it." else "No connections found")
                else null) },
                { ui.value.copy(loading = false, error = it.message) })
    }

    fun toggleSaved() = viewModelScope.launch {
        val u = ui.value
        val to = u.to ?: return@launch
        c.savedTrips.toggle(se.martin.hinna.model.SavedTrip(u.from, to))
    }

    fun toggleFavorite(s: se.martin.hinna.model.Stop) = viewModelScope.launch { c.favorites.toggle(s) }

    fun openSaved(t: se.martin.hinna.model.SavedTrip) {
        ui.value = ui.value.copy(from = t.from, to = t.to, trips = emptyList(), selected = null)
        search()
    }

    fun vote(leg: Leg, v: Int) = viewModelScope.launch {
        val b = leg.boarding ?: return@launch
        runCatching { c.backend.feedback(Feedback(b.stopKey, b.platform, b.line, b.headingDeg, b.target, b.part, b.car, b.source, v)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripScreen() {
    val c = LocalContext.current.container
    val vm: TripViewModel = viewModel { TripViewModel(c) }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val sugg by vm.suggestions.collectAsStateWithLifecycle()
    val saved by c.savedTrips.trips.collectAsStateWithLifecycle(emptyList())
    val favs by c.favorites.favorites.collectAsStateWithLifecycle(emptyList())
    val favKeys = favs.map { it.key() }.toSet()
    val star = se.martin.hinna.ui.theme.HinnaTheme.board.minutesNow
    val quiet = se.martin.hinna.ui.theme.HinnaTheme.board.quiet
    val prefill by c.tripPrefill.collectAsStateWithLifecycle()
    val avoidHandoff by c.tripAvoid.collectAsStateWithLifecycle()
    LaunchedEffect(prefill, avoidHandoff) { vm.consumePrefill() }

    val sel = ui.selected
    // System back (edge swipe) closes the opened trip instead of leaving the tab
    androidx.activity.compose.BackHandler(enabled = sel != null) { vm.select(null) }
    if (sel != null && sel < ui.trips.size) {
        TripDetail(ui.trips[sel], onBack = { vm.select(null) }, onVote = vm::vote,
            onAvoid = { l -> vm.avoid(listOf(se.martin.hinna.model.LineRef(l.line ?: "", l.mode))) })
        return
    }

    var editing by remember { mutableStateOf<String?>(null) }   // "from" | "to"
    // …and cancels a From/To search that's open
    androidx.activity.compose.BackHandler(enabled = editing != null) { editing = null }
    var text by remember { mutableStateOf("") }
    var timeDialog by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                PlaceField("From", if (editing == "from") text else ui.from?.name ?: "My location", editing == "from",
                    onFocus = { editing = "from"; text = "" }, onText = { text = it; vm.searchPlaces(it) })
                Spacer(Modifier.height(6.dp))
                PlaceField("To", if (editing == "to") text else ui.to?.name ?: "", editing == "to",
                    onFocus = { editing = "to"; text = "" }, onText = { text = it; vm.searchPlaces(it) })
            }
            Column {
                IconButton(onClick = vm::swap) { Icon(Icons.Default.SwapVert, "Swap") }
                val current = ui.to?.let { se.martin.hinna.model.SavedTrip(ui.from, it) }
                val isSaved = current != null && saved.any { it.key() == current.key() }
                IconButton(onClick = vm::toggleSaved, enabled = current != null) {
                    Icon(androidx.compose.material.icons.Icons.Default.Star, if (isSaved) "Remove saved trip" else "Save this trip",
                        tint = if (isSaved) se.martin.hinna.ui.theme.HinnaTheme.board.minutesNow else se.martin.hinna.ui.theme.HinnaTheme.board.quiet)
                }
            }
        }
        if (ui.avoid.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Avoiding", style = MaterialTheme.typography.bodySmall)
            ui.avoid.forEach { a ->
                androidx.compose.material3.InputChip(selected = true, onClick = { vm.allow(a) },
                    label = { Text("${a.line} ✕") }, leadingIcon = { LineChip(a.line, TransitMode.of(a.mode)) })
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(ui.time == null, { vm.setTime(null, false) }, label = { Text("Now") })
            FilterChip(ui.time != null, { timeDialog = true }, label = {
                Text(ui.time?.let { t ->
                    val day = if (t.toLocalDate() == LocalDate.now()) "" else dayLabel.format(t) + " "
                    (if (ui.arriveBy) "Arrive " else "Depart ") + day + clockFmt.format(t)
                } ?: "Later…")
            })
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!ui.fewestTransfers, { vm.setFewestTransfers(false) }, label = { Text("Quickest") })
            FilterChip(ui.fewestTransfers, { vm.setFewestTransfers(true) }, label = { Text("Fewest changes") })
        }
        if (editing != null) {
            if (editing == "from") DropdownMenuItem(
                text = { Text("My location") }, leadingIcon = { Icon(Icons.Default.MyLocation, null) },
                onClick = { vm.setFrom(null); editing = null })
            val q = text.trim()
            // Starred stops first: all of them before you type, then the ones whose name matches
            val favPicks = favs.filter { q.isEmpty() || it.name.contains(q, ignoreCase = true) }
            val favPickKeys = favPicks.map { it.key() }.toSet()
            LazyColumn(Modifier.fillMaxWidth()) {
                items(favPicks, key = { "fav" + it.key() }) { s ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(s.name)
                                if (s.modes.isNotEmpty()) Text(s.modes.joinToString(" ") { TransitMode.of(it).emoji }, style = MaterialTheme.typography.bodySmall)
                            }
                        },
                        leadingIcon = { Icon(Icons.Default.Star, null, tint = star) },
                        onClick = {
                            if (editing == "from") vm.setFrom(s.toTripPlace()) else vm.setTo(s.toTripPlace())
                            editing = null
                        },
                    )
                }
                // A starred stop is already listed above
                itemsIndexed(sugg.filter { p -> p.toStop()?.key() !in favPickKeys }) { _, p ->
                    val asStop = p.toStop()
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text((if (p.kind == "stop") "🚏 " else "📍 ") + p.name)
                                if (p.modes.isNotEmpty()) Text(p.modes.joinToString(" ") { TransitMode.of(it).emoji }, style = MaterialTheme.typography.bodySmall)
                            }
                        },
                        trailingIcon = if (asStop == null) null else { {
                            val fav = asStop.key() in favKeys
                            IconButton(onClick = { vm.toggleFavorite(asStop) }) {
                                Icon(Icons.Default.Star, if (fav) "Remove favorite" else "Add favorite", tint = if (fav) star else quiet)
                            }
                        } },
                        onClick = {
                            if (editing == "from") vm.setFrom(p.toTripPlace()) else vm.setTo(p.toTripPlace())
                            editing = null
                        },
                    )
                }
            }
            return@Column
        }
        if (ui.loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
        ui.error?.let { ErrorBanner(it, Modifier.padding(vertical = 8.dp)) }
        if (ui.to == null && !ui.loading && saved.isEmpty() && favs.isEmpty()) Text(
            "Where to? Search for a stop or an address. Tap the star to save a trip you make often, " +
                "or star a stop to have it here.",
            Modifier.padding(16.dp), color = Color.Gray)
        androidx.compose.material3.pulltorefresh.PullToRefreshBox(
            isRefreshing = ui.loadingEarlier, onRefresh = { vm.loadEarlier() }, modifier = Modifier.fillMaxSize(),
        ) { LazyColumn(Modifier.fillMaxSize()) {
            if (ui.trips.isEmpty() && !ui.loading) {
                if (saved.isNotEmpty()) item {
                    Text("Saved trips", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                }
                items(saved, key = { "trip" + it.key() }) { t ->
                    Row(Modifier.fillMaxWidth().clickable { vm.openSaved(t) }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Star, null, tint = star, modifier = Modifier.padding(end = 10.dp))
                        Text(t.title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    }
                    HorizontalDivider()
                }
                if (favs.isNotEmpty()) item {
                    Text("Favorite stops", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                }
                // Tap to travel there from your From (your location unless you picked one)
                items(favs, key = { "stop" + it.key() }) { s ->
                    Row(Modifier.fillMaxWidth().clickable { vm.setTo(s.toTripPlace()) }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("🚏", modifier = Modifier.padding(end = 10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(s.name, style = MaterialTheme.typography.bodyLarge)
                            if (s.modes.isNotEmpty()) Text(s.modes.joinToString(" ") { TransitMode.of(it).emoji }, style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton(onClick = { vm.toggleFavorite(s) }) { Icon(Icons.Default.Star, "Remove favorite", tint = star) }
                    }
                    HorizontalDivider()
                }
            }
            if (ui.trips.isNotEmpty()) item {
                Text("Pull down for earlier trips", style = MaterialTheme.typography.labelSmall, color = Color.Gray,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
            itemsIndexed(ui.trips) { i, t ->
                TripCard(t, onAvoid = { l -> vm.avoid(listOf(se.martin.hinna.model.LineRef(l.line ?: "", l.mode))) }) { vm.select(i) }
            }
            if (ui.trips.isNotEmpty()) item {
                Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    if (ui.loadingLater) androidx.compose.material3.CircularProgressIndicator(Modifier.size(28.dp))
                    else androidx.compose.material3.OutlinedButton(onClick = vm::loadLater) { Text("Later trips") }
                }
            }
        } }
    }

    if (timeDialog) {
        // Step 1: the date (today onwards, any distance ahead). Step 2: the time.
        var date by remember { mutableStateOf<LocalDate?>(null) }
        val todayUtcMillis = LocalDate.now().atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()
        val dateState = androidx.compose.material3.rememberDatePickerState(
            initialSelectedDateMillis = (ui.time?.toLocalDate() ?: LocalDate.now()).atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli(),
            selectableDates = object : androidx.compose.material3.SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis >= todayUtcMillis
            },
        )
        if (date == null) {
            androidx.compose.material3.DatePickerDialog(
                onDismissRequest = { timeDialog = false },
                confirmButton = {
                    TextButton(onClick = {
                        date = dateState.selectedDateMillis?.let { java.time.Instant.ofEpochMilli(it).atZone(ZoneId.of("UTC")).toLocalDate() }
                            ?: LocalDate.now()
                    }) { Text("Next") }
                },
                dismissButton = { TextButton(onClick = { timeDialog = false }) { Text("Cancel") } },
            ) { androidx.compose.material3.DatePicker(dateState) }
        } else {
            val init = ui.time?.toLocalTime() ?: LocalTime.now()
            val st = rememberTimePickerState(init.hour, init.minute, is24Hour = true)
            var arrive by remember { mutableStateOf(ui.arriveBy) }
            AlertDialog(
                onDismissRequest = { timeDialog = false },
                confirmButton = {
                    TextButton(onClick = {
                        vm.setTime(ZonedDateTime.of(date, LocalTime.of(st.hour, st.minute), ZoneId.systemDefault()), arrive)
                        timeDialog = false
                    }) { Text("Search") }
                },
                dismissButton = { TextButton(onClick = { date = null }) { Text("Back") } },
                title = { Text(dayLabel.format(date)) },
                text = {
                    Column {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!arrive, { arrive = false }, label = { Text("Depart at") })
                            FilterChip(arrive, { arrive = true }, label = { Text("Arrive by") })
                        }
                        TimePicker(st)
                    }
                },
            )
        }
    }
}

private val dayLabel: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("EEE d MMM")

@Composable
private fun PlaceField(label: String, value: String, editing: Boolean, onFocus: () -> Unit, onText: (String) -> Unit) {
    if (editing) {
        val focus = remember { androidx.compose.ui.focus.FocusRequester() }
        OutlinedTextField(value, onText, label = { Text(label) }, singleLine = true,
            modifier = Modifier.fillMaxWidth().focusRequester(focus))
        LaunchedEffect(Unit) { focus.requestFocus() }   // keyboard opens as soon as the field is tapped
    } else {
        OutlinedTextField(value, {}, label = { Text(label) }, singleLine = true, readOnly = true, enabled = false,
            modifier = Modifier.fillMaxWidth().clickable(onClick = onFocus))
    }
}

private fun dur(t: Trip): String {
    val s = t.startTime ?: return ""
    val e = t.endTime ?: return ""
    val m = Duration.between(s, e).toMinutes()
    return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
}

@Composable
private fun TripCard(t: Trip, onAvoid: (Leg) -> Unit, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable(onClick = onClick)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${t.startTime?.let(clockFmt::format) ?: "?"} → ${t.endTime?.let(clockFmt::format) ?: "?"}",
                    fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (t.fastest) Text("Fastest", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 10.dp))
                Text(dur(t))
            }
            Text(when (t.changes) { 0 -> "Direct"; 1 -> "1 change"; else -> "${t.changes} changes" },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                t.legs.forEach { l ->
                    if (l.mode == "WALK") Text("🚶", style = MaterialTheme.typography.bodySmall)
                    else LineChip(l.line ?: "", l.transitMode)
                }
            }
            t.legs.filter { it.ownTicket }.map { it.operator ?: it.line ?: "" }.distinct().takeIf { it.isNotEmpty() }?.let { ops ->
                Text("Needs its own ticket: ${ops.joinToString(", ")}", style = MaterialTheme.typography.bodySmall,
                    color = se.martin.hinna.ui.theme.HinnaTheme.board.late, modifier = Modifier.padding(top = 4.dp))
            }
            // Disrupted or cancelled legs: say what and offer the way around it
            t.legs.filter { it.mode != "WALK" && (it.cancelled || it.disruptions.isNotEmpty()) }.forEach { l ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                    Text(
                        if (l.cancelled) "Line ${l.line} is cancelled" else "Line ${l.line}: ${l.disruptions.first().title}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (l.cancelled || l.disruptions.any { it.severity == "severe" }) MaterialTheme.colorScheme.error
                            else se.martin.hinna.ui.theme.HinnaTheme.board.late,
                        maxLines = 2, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onAvoid(l) }) { Text("Avoid ${l.line}") }
                }
            }
            t.legs.firstOrNull { it.boarding != null }?.boarding?.let {
                Text("Board: ${it.part.lowercase()}${it.car?.let { c -> " (car $c)" } ?: ""}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TripDetail(t: Trip, onBack: () -> Unit, onVote: (Leg, Int) -> Unit, onAvoid: (Leg) -> Unit) {
    val route = t.legs.map { l -> RouteSegment(l.transitMode, l.path.map { LatLng(it[0], it[1]) }) }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("${t.startTime?.let(clockFmt::format)} → ${t.endTime?.let(clockFmt::format)} · ${dur(t)}",
                style = MaterialTheme.typography.titleMedium)
        }
        val ctx = LocalContext.current
        val sellers = remember(t) { se.martin.hinna.tickets.ticketSellersFor(t) }
        if (sellers.isNotEmpty()) Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            sellers.forEach { s ->
                androidx.compose.material3.OutlinedButton(onClick = { s.open(ctx) }) {
                    Icon(androidx.compose.material.icons.Icons.Default.ConfirmationNumber, null, Modifier.padding(end = 6.dp))
                    Text(if (s.isInstalled(ctx)) "${s.name} ticket" else "${s.name} ticket (web)", maxLines = 1)
                }
            }
        }
        val tracking = rememberTracking(t)
        val live = listOfNotNull(tracking.vehicle)
        var follow by remember(t) { mutableStateOf(false) }
        androidx.compose.foundation.layout.Box {
            OsmMap(Modifier.fillMaxWidth().height(260.dp), route = route, tracked = tracking.vehicle, follow = follow,
                frameAlso = live.map { LatLng(it.lat, it.lon) },
            initialCenter = route.firstOrNull()?.points?.firstOrNull() ?: LatLng(59.33, 18.06))
            val current = t.legs.firstOrNull { it.mode != "WALK" && (it.end?.let { e -> parseTime(e).isAfter(java.time.Instant.now()) } ?: true) }
            if (tracking.vehicle != null) androidx.compose.material3.SmallFloatingActionButton(
                onClick = { follow = !follow },
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                containerColor = if (follow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
            ) { Icon(androidx.compose.material.icons.Icons.Default.MyLocation, if (follow) "Stop following" else "Follow vehicle") }
            if (live.isEmpty() && current != null) Text(
                "Your ${current.transitMode.label.lowercase()} ${current.line ?: ""} shows here once it's on its way",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        tracking.leg?.let { leg -> TrackingStatus(tracking, leg) }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            itemsIndexed(t.legs) { _, l ->
                Column(Modifier.padding(vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (l.mode == "WALK") Text("🚶") else LineChip(l.line ?: "", l.transitMode)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(if (l.mode == "WALK") "Walk to ${l.to.name}" else "${l.transitMode.label} towards ${l.direction ?: l.to.name}",
                                fontWeight = FontWeight.Bold)
                            // Buses use stop positions, not platforms
                            val showPlatform = l.transitMode != TransitMode.BUS && l.transitMode != TransitMode.FERRY && l.mode != "WALK"
                            Text("${l.start?.let { clockFmt.format(parseTime(it)) } ?: ""} ${l.from.name}" +
                                (l.from.platform?.takeIf { showPlatform }?.let { ", platform $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
                            if (l.mode != "WALK" && l.stops.isNotEmpty()) {
                                var open by remember(l) { mutableStateOf(false) }
                                Text(
                                    if (open) "Hide stops" else if (l.stops.size == 1) "1 stop on the way" else "${l.stops.size} stops on the way",
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.clickable { open = !open }.padding(vertical = 6.dp),
                                )
                                if (open) Column(Modifier.padding(start = 6.dp, bottom = 4.dp)) {
                                    l.stops.forEach { s ->
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(s.time?.let { clockFmt.format(parseTime(it)) } ?: "", style = MaterialTheme.typography.bodySmall,
                                                color = se.martin.hinna.ui.theme.HinnaTheme.board.quiet, modifier = Modifier.width(52.dp))
                                            Text("•  " + s.name, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                            Text("${l.end?.let { clockFmt.format(parseTime(it)) } ?: ""} ${l.to.name}" +
                                (l.to.platform?.takeIf { showPlatform }?.let { ", platform $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
                            if (l.ownTicket) Text("${l.operator ?: "This service"} needs its own ticket",
                                style = MaterialTheme.typography.bodySmall, color = se.martin.hinna.ui.theme.HinnaTheme.board.late)
                        }
                    }
                    if (l.cancelled || l.disruptions.isNotEmpty()) Column(Modifier.padding(top = 6.dp)) {
                        if (l.cancelled) Text("This departure is cancelled", color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium)
                        l.disruptions.forEach { d ->
                            Text(d.title, style = MaterialTheme.typography.bodyMedium,
                                color = if (d.severity == "severe") MaterialTheme.colorScheme.error else se.martin.hinna.ui.theme.HinnaTheme.board.late)
                        }
                        TextButton(onClick = { onAvoid(l) }) { Text("Find a route without line ${l.line}") }
                    }
                    l.boarding?.let { b ->
                        Spacer(Modifier.height(6.dp))
                        BoardingAdvice(b) { v -> onVote(l, v) }
                    }
                }
                HorizontalDivider()
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** The vehicle being tracked for a trip, with the leg it serves and when we last heard from it. */
data class Tracking(
    val vehicle: se.martin.hinna.model.Vehicle?, val leg: Leg?, val checkedAt: java.time.Instant?,
    val atStop: java.time.Instant? = null, val atStopRealtime: Boolean = false,
)

/**
 * Real-time tracking of the vehicle you're on or about to board: the first ride leg that hasn't
 * ended, followed by its journey id (resolved once), refreshed every 3 s while visible.
 */
@Composable
private fun rememberTracking(t: Trip): Tracking {
    val c = LocalContext.current.container
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var state by remember(t) { mutableStateOf(Tracking(null, null, null)) }
    LaunchedEffect(t) {
        val legs = t.legs.filter { it.mode != "WALK" && it.line != null }
        val journeys = mutableMapOf<Int, String?>()
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                val now = java.time.Instant.now()
                val i = legs.indexOfFirst { leg -> leg.end?.let { parseTime(it).isAfter(now) } ?: true }
                state = if (i < 0) Tracking(null, null, now) else {
                    val r = runCatching { c.backend.journeyVehicle(legs[i], journeys[i]) }.getOrNull()
                    if (r?.journeyId != null) journeys[i] = r.journeyId
                    // Keep the last known position through a failed poll instead of blinking out
                    Tracking(
                        r?.vehicle ?: state.vehicle.takeIf { r == null }, legs[i], if (r != null) now else state.checkedAt,
                        r?.atStop?.let { runCatching { parseTime(it) }.getOrNull() } ?: state.atStop.takeIf { r == null },
                        r?.atStopRealtime ?: state.atStopRealtime,
                    )
                }
                kotlinx.coroutines.delay(3_000)
            }
        }
    }
    return state
}

/** One line under the map: which vehicle, how fresh, how far from where you board, delay. */
@Composable
private fun TrackingStatus(tr: Tracking, leg: Leg) {
    val board = se.martin.hinna.ui.theme.HinnaTheme.board
    val now = se.martin.hinna.ui.common.rememberNow(1_000)
    val v = tr.vehicle
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        LineChip(leg.line ?: "", leg.transitMode)
        Column(Modifier.padding(start = 10.dp).weight(1f)) {
            Text("${leg.transitMode.label} ${leg.line ?: ""} towards ${leg.direction ?: leg.to.name}",
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
            // When it reaches your stop: boarding stop until it has left, then the stop you get off at
            val boardAt = tr.atStop ?: leg.start?.let { runCatching { parseTime(it) }.getOrNull() }
            val (stopName, at) = if (boardAt != null && boardAt.isAfter(now.minusSeconds(30))) leg.from.name to boardAt
                else leg.to.name to leg.end?.let { runCatching { parseTime(it) }.getOrNull() }
            at?.let {
                val mins = java.time.Duration.between(now, it).toMinutes()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                    Text("At $stopName ${clockFmt.format(it)}", style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false))
                    Text(if (mins <= 0) "now" else "in $mins min", style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold, color = board.minutes)
                    if (stopName == leg.from.name && !tr.atStopRealtime && tr.atStop != null)
                        Text("timetable", style = MaterialTheme.typography.labelSmall, color = board.quiet)
                }
            }
            if (v == null) {
                Text("Not on its way yet. It appears here as soon as it starts its run.",
                    style = MaterialTheme.typography.bodySmall, color = board.quiet)
            } else {
                val updated = v.updated?.let { runCatching { parseTime(it) }.getOrNull() } ?: tr.checkedAt
                val age = updated?.let { java.time.Duration.between(it, now).seconds.coerceAtLeast(0) }
                val dist = leg.from.lat?.let { la -> leg.from.lon?.let { lo ->
                    val r = FloatArray(1); android.location.Location.distanceBetween(v.lat, v.lon, la, lo, r); r[0].toInt() } }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (age != null && age < 90) "Live, ${age}s ago" else "Last seen ${updated?.let(clockFmt::format) ?: ""}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (age != null && age < 90) MaterialTheme.colorScheme.primary else board.quiet)
                    dist?.let {
                        Text(if (it < 150) "at ${leg.from.name}" else "${se.martin.hinna.ui.common.distanceText(it)} from ${leg.from.name}",
                            style = MaterialTheme.typography.bodySmall, color = board.quiet, maxLines = 1)
                    }
                    v.delayS?.let { d -> val m = (d / 60).toInt(); if (m != 0) Text(if (m > 0) "$m min late" else "${-m} min early",
                        style = MaterialTheme.typography.bodySmall, color = board.late) }
                }
            }
        }
    }
}
