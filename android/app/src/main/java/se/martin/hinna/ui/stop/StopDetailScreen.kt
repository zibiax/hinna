package se.martin.hinna.ui.stop

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import se.martin.hinna.Container
import se.martin.hinna.container
import se.martin.hinna.model.Departure
import se.martin.hinna.model.Stop
import se.martin.hinna.model.TripPlace
import se.martin.hinna.ui.common.DepartureRow
import se.martin.hinna.ui.common.ErrorBanner
import se.martin.hinna.ui.common.rememberNow

data class DepState(val deps: List<Departure> = emptyList(), val loading: Boolean = true, val error: String? = null)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StopViewModel(private val c: Container, val stop: Stop) : ViewModel() {
    private val refresh = MutableStateFlow(0)
    private var last = DepState()
    val state = refresh.flatMapLatest {
        flow {
            while (true) {
                emit(last.copy(loading = true))
                last = runCatching { DepState(c.backend.departures(stop), false) }
                    .getOrElse { DepState(last.deps, false, it.message) }
                emit(last)
                delay(30_000)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DepState())

    fun reload() { refresh.value++ }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StopDetailScreen(onBack: () -> Unit, onPlanFrom: () -> Unit) {
    val ctx = LocalContext.current
    val c = ctx.container
    val stop = c.selectedStop.collectAsStateWithLifecycle().value ?: run {
        androidx.compose.runtime.LaunchedEffect(Unit) { onBack() }
        return
    }
    val vm: StopViewModel = viewModel(key = stop.key()) { StopViewModel(c, stop) }
    val state by vm.state.collectAsStateWithLifecycle()
    val favs by c.favorites.favorites.collectAsStateWithLifecycle(emptyList())
    val fav = favs.any { it.key() == stop.key() }
    val scope = rememberCoroutineScope()
    val now = rememberNow()
    var askDestination by remember { mutableStateOf<Departure?>(null) }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            windowInsets = androidx.compose.foundation.layout.WindowInsets(0),
            title = { Text(stop.name, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = {
                IconButton(onClick = {
                    // geo: opens whatever map app is installed (Organic Maps, OsmAnd…), never assumes Google Maps
                    val uri = Uri.parse("geo:${stop.lat},${stop.lon}?q=${stop.lat},${stop.lon}(${Uri.encode(stop.name)})")
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }) { Icon(Icons.Default.Map, "Open in map app") }
                se.martin.hinna.tickets.ticketSellerAt(stop.lat, stop.lon, stop.country)?.let { seller ->
                    IconButton(onClick = { seller.open(ctx) }) {
                        Icon(androidx.compose.material.icons.Icons.Default.ConfirmationNumber, "Buy ticket (${seller.name})")
                    }
                }
                IconButton(onClick = {
                    c.tripPrefill.value = TripPlace(stop.id, stop.name, stop.lat, stop.lon, stop.country) to null
                    onPlanFrom()
                }) { Icon(Icons.Default.Directions, "Plan trip from here") }
                IconButton(onClick = { scope.launch { c.favorites.toggle(stop) } }) {
                    Icon(Icons.Default.Star, if (fav) "Remove favorite" else "Add favorite", tint = if (fav) Color(0xFFFFB300) else Color.Gray)
                }
            },
        )
        val stopLines = remember(state.deps) { state.deps.map { it.line }.toSet() }
        val area = remember(stop) {
            se.martin.hinna.map.boundsAround(listOf(org.maplibre.android.geometry.LatLng(stop.lat, stop.lon)), 0.025)
        }
        val live = se.martin.hinna.map.rememberLiveVehicles(area, stopLines.ifEmpty { null })
        se.martin.hinna.map.OsmMap(
            Modifier.fillMaxWidth().height(220.dp),
            stops = listOf(stop), vehicles = live,
            initialCenter = org.maplibre.android.geometry.LatLng(stop.lat, stop.lon), initialZoom = 13.5,
        )
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        PullToRefreshBox(isRefreshing = false, onRefresh = vm::reload, modifier = Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                state.error?.let { item { ErrorBanner(it, Modifier.padding(vertical = 8.dp)) } }
                if (!state.loading && state.deps.isEmpty() && state.error == null) item {
                    Text("No departures in the next hour", Modifier.padding(16.dp), color = Color.Gray)
                }
                items(state.deps.filter { it.time.isAfter(now.minusSeconds(60)) }, key = { it.id }) { d ->
                    DepartureRow(d, now, onClick = { askDestination = d })
                }
                item {
                    Text("Tap a departure to plan a trip with it, or to get notified when its line is disrupted.",
                        Modifier.padding(vertical = 16.dp), color = Color.Gray)
                }
            }
        }
    }

    val follows by c.follows.lines.collectAsStateWithLifecycle(emptyList())
    val notifPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }
    askDestination?.let { d ->
        val follow = se.martin.hinna.model.FollowedLine(stop.country, d.line, d.mode, stop.lat, stop.lon, stop.name)
        val following = follows.any { it.key() == follow.key() }
        AlertDialog(
            onDismissRequest = { askDestination = null },
            title = { Text("${d.transitMode.label} ${d.line} towards ${d.destination}") },
            text = {
                Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                    Text("Plan a trip from ${stop.name} and Hinna will suggest where to board.")
                    TextButton(onClick = {
                        scope.launch { c.follows.toggle(follow) }
                        if (!following && android.os.Build.VERSION.SDK_INT >= 33 && !se.martin.hinna.disruptions.canNotify(ctx)) {
                            notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }) {
                        Text(if (following) "Stop notifications for line ${d.line}" else "Notify me about disruptions on line ${d.line}")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    c.tripPrefill.value = TripPlace(stop.id, stop.name, stop.lat, stop.lon, stop.country) to null
                    askDestination = null
                    onPlanFrom()
                }) { Text("Choose destination") }
            },
            dismissButton = { TextButton(onClick = { askDestination = null }) { Text("Close") } },
        )
    }
}
