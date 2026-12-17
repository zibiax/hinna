package se.martin.hinna.ui.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.maplibre.android.geometry.LatLng
import se.martin.hinna.Container
import se.martin.hinna.container
import se.martin.hinna.map.MapBounds
import se.martin.hinna.map.OsmMap
import se.martin.hinna.model.Departure
import se.martin.hinna.model.Stop
import se.martin.hinna.model.TransitMode
import se.martin.hinna.model.Vehicle
import se.martin.hinna.ui.common.DepartureRow
import se.martin.hinna.ui.common.ErrorBanner
import se.martin.hinna.ui.common.LineChip
import se.martin.hinna.ui.common.rememberNow
import kotlin.math.max

data class VehicleState(val vehicles: List<Vehicle> = emptyList(), val message: String? = null)

@OptIn(ExperimentalCoroutinesApi::class)
class MapViewModel(private val c: Container) : ViewModel() {
    val bounds = MutableStateFlow<MapBounds?>(null)
    val stops = MutableStateFlow<List<Stop>>(emptyList())
    val filter = MutableStateFlow<TransitMode?>(null)
    val selected = MutableStateFlow<Stop?>(null)
    val selectedDeps = MutableStateFlow<List<Departure>?>(null)
    val stopError = MutableStateFlow<String?>(null)

    /** Live vehicles in the viewport, every 10 s, only while the map is on screen. */
    val vehicles = combine(bounds, c.settings.settings) { b, s -> b to s.showVehicles }
        .flatMapLatest { (b, show) ->
            if (b == null || !show) flowOf(VehicleState())
            else if (b.zoom < 11.5) flowOf(VehicleState(message = "Zoom in to see live vehicles"))
            else flow {
                while (true) {
                    emit(runCatching { VehicleState(c.backend.vehicles(b.minLat, b.minLon, b.maxLat, b.maxLon)) }
                        .getOrElse { VehicleState(message = it.message) })
                    delay(10_000)
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3_000), VehicleState())

    fun onCameraIdle(b: MapBounds) {
        bounds.value = b
        if (b.zoom < 13) return
        viewModelScope.launch {
            val center = b.center
            val radius = max(300.0, minOf(3000.0, (b.maxLat - b.minLat) * 111_000 / 2)).toInt()
            runCatching { c.backend.nearbyStops(center.latitude, center.longitude, radius) }
                .onSuccess { new ->
                    // Keep stops already loaded nearby so panning doesn't make pins flicker
                    stops.value = (new + stops.value).distinctBy { it.key() }.take(600)
                    stopError.value = null
                }
                .onFailure { stopError.value = it.message }
        }
    }

    fun select(s: Stop?) {
        selected.value = s
        selectedDeps.value = null
        if (s != null) viewModelScope.launch {
            selectedDeps.value = runCatching { c.backend.departures(s) }.getOrDefault(emptyList())
        }
    }

    fun toggleVehicles(v: Boolean) = viewModelScope.launch { c.settings.setShowVehicles(v) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapScreen(onStop: (Stop) -> Unit) {
    val c = LocalContext.current.container
    val vm: MapViewModel = viewModel { MapViewModel(c) }
    val stops by vm.stops.collectAsStateWithLifecycle()
    val vstate by vm.vehicles.collectAsStateWithLifecycle()
    val filter by vm.filter.collectAsStateWithLifecycle()
    val selected by vm.selected.collectAsStateWithLifecycle()
    val deps by vm.selectedDeps.collectAsStateWithLifecycle()
    val stopError by vm.stopError.collectAsStateWithLifecycle()
    val settings by c.settings.settings.collectAsStateWithLifecycle(null)
    var tappedVehicle by remember { mutableStateOf<Vehicle?>(null) }
    var focus by remember { mutableStateOf<LatLng?>(null) }
    val start = remember { c.location.lastKnown()?.let { LatLng(it.latitude, it.longitude) } }
    LaunchedEffect(Unit) {
        if (start == null) c.settings.lastLocation()?.let { (la, lo) -> focus = LatLng(la, lo) }
    }

    val shownStops = stops.filter { filter == null || filter in it.modeSet }
    val shownVehicles = vstate.vehicles.filter { filter == null || TransitMode.of(it.mode) == filter }

    Box(Modifier.fillMaxSize()) {
        OsmMap(
            modifier = Modifier.fillMaxSize(),
            stops = shownStops,
            vehicles = shownVehicles,
            initialCenter = start ?: LatLng(59.3326, 18.0649),
            focus = focus,
            showMyLocation = true,
            onStopClick = { vm.select(it) },
            onVehicleClick = { tappedVehicle = it },
            onCameraIdle = vm::onCameraIdle,
        )
        Column(Modifier.fillMaxWidth().padding(8.dp)) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    FilterChip(selected = settings?.showVehicles == true,
                        onClick = { vm.toggleVehicles(settings?.showVehicles != true) },
                        label = { Text("Live vehicles") },
                        colors = FilterChipDefaults.filterChipColors(containerColor = MaterialTheme.colorScheme.surface))
                }
                items(TransitMode.selectable) { m ->
                    FilterChip(selected = filter == m, onClick = { vm.filter.value = if (filter == m) null else m },
                        label = { Text("${m.emoji} ${m.label}") },
                        colors = FilterChipDefaults.filterChipColors(containerColor = MaterialTheme.colorScheme.surface))
                }
            }
            vstate.message?.let { Surface(shape = MaterialTheme.shapes.small, tonalElevation = 3.dp) { Text(it, Modifier.padding(8.dp)) } }
            stopError?.let { ErrorBanner(it) }
            tappedVehicle?.let { v ->
                Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 4.dp, modifier = Modifier.padding(top = 6.dp)) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        LineChip(v.line, TransitMode.of(v.mode))
                        Column(Modifier.padding(horizontal = 10.dp).weight(1f)) {
                            Text(v.destination.ifEmpty { TransitMode.of(v.mode).label }, fontWeight = FontWeight.Bold)
                            val delay = v.delayS?.let { d -> val m = (d / 60).toInt(); if (m > 0) "$m min late" else if (m < 0) "${-m} min early" else "on time" }
                            Text(listOfNotNull(delay, if (v.country == "NO") "Entur" else "Trafiklab").joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall, color = Color.Gray)
                        }
                        TextButton(onClick = { tappedVehicle = null }) { Text("Close") }
                    }
                }
            }
        }
        SmallFloatingActionButton(
            onClick = { c.location.lastKnown()?.let { focus = LatLng(it.latitude, it.longitude) } },
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
        ) { Icon(Icons.Default.MyLocation, "My location") }
    }

    selected?.let { s ->
        val now = rememberNow()
        ModalBottomSheet(onDismissRequest = { vm.select(null) }) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text("${s.flag} ${s.name}", style = MaterialTheme.typography.titleLarge)
                Row { AssistChip(onClick = { vm.select(null); onStop(s) }, label = { Text("Open stop") }) }
                when (val d = deps) {
                    null -> Text("Loading…", Modifier.padding(16.dp))
                    else -> LazyColumn(Modifier.fillMaxWidth()) {
                        if (d.isEmpty()) item { Text("No departures in the next hour", color = Color.Gray) }
                        items(d.take(15), key = { it.id }) { DepartureRow(it, now) }
                        item { Spacer(Modifier.height(32.dp)) }
                    }
                }
            }
        }
    }
}
