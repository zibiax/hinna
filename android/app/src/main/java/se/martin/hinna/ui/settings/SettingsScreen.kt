package se.martin.hinna.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import se.martin.hinna.container
import se.martin.hinna.model.TransitMode

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onFeedback: () -> Unit) {
    val c = LocalContext.current.container
    val s = c.settings.settings.collectAsStateWithLifecycle(null).value ?: return
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(s.backendUrl) }
    var token by remember { mutableStateOf(s.appToken) }
    var test by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(s.backendUrl, s.appToken) { url = s.backendUrl; token = s.appToken }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(windowInsets = androidx.compose.foundation.layout.WindowInsets(0), title = { Text("Settings") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Backend", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(url, { url = it }, label = { Text("Backend URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(token, { token = it }, label = { Text("App token") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { scope.launch { c.settings.setBackend(url, token); test = "Saved" } }) { Text("Save") }
                OutlinedButton(onClick = {
                    scope.launch {
                        c.settings.setBackend(url, token)
                        test = runCatching { c.backend.health() }.getOrElse { it.message }
                    }
                }) { Text("Test connection") }
            }
            test?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            HorizontalDivider()

            Text("Boarding position", style = MaterialTheme.typography.titleMedium)
            Text("Getting off the platform", style = MaterialTheme.typography.bodyLarge)
            Text("Where to stand is worked out from the escalators or lifts you'll use at your stop.",
                style = MaterialTheme.typography.bodySmall)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = !s.stepFree, onClick = { scope.launch { c.settings.setStepFree(false) } },
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                ) { Text("Escalators") }
                SegmentedButton(
                    selected = s.stepFree, onClick = { scope.launch { c.settings.setStepFree(true) } },
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                ) { Text("Lifts (step-free)") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Include trips that need another ticket")
                    Text("SJ, Mälartåg, Arlanda Express, airport and express buses. Off: only trips valid with your local ticket.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(s.allowSeparateTickets, { v -> scope.launch { c.settings.setAllowSeparateTickets(v) } })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Show live vehicles on the map", Modifier.weight(1f))
                Switch(s.showVehicles, { v -> scope.launch { c.settings.setShowVehicles(v) } })
            }
            HorizontalDivider()

            Text("Nearby", style = MaterialTheme.typography.titleMedium)
            Text("Nearby lists the closest stop of each mode, nearest first, counting walks to rail as shorter than walks to a bus. Preferred modes move up a little.",
                style = MaterialTheme.typography.bodySmall)
            Text("Preferred modes", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TransitMode.selectable.forEach { m ->
                    FilterChip(m in s.preferredModes, {
                        scope.launch { c.settings.setPreferred(if (m in s.preferredModes) s.preferredModes - m else s.preferredModes + m) }
                    }, label = { Text("${m.emoji} ${m.label}") })
                }
            }
            Text("Hidden modes", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TransitMode.selectable.forEach { m ->
                    FilterChip(m in s.hiddenModes, {
                        scope.launch { c.settings.setHidden(if (m in s.hiddenModes) s.hiddenModes - m else s.hiddenModes + m) }
                    }, label = { Text("${m.emoji} ${m.label}") })
                }
            }
            HorizontalDivider()

            WidgetLocationSection()
            HorizontalDivider()

            if (se.martin.hinna.BuildConfig.DEBUG) {
                TestLocationSection()
                HorizontalDivider()
            }

            Text("Feedback", style = MaterialTheme.typography.titleMedium)
            Text("Found a bug, a wrong boarding position, or have an idea?", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onFeedback) { Text("Send feedback") }
            HorizontalDivider()

            Text("About & data sources", style = MaterialTheme.typography.titleMedium)
            Text(
                "Map data © OpenStreetMap contributors (ODbL). Map tiles: OpenFreeMap.\n" +
                    "Swedish transit data from Trafiklab.se (CC-BY 4.0), incl. ResRobot and GTFS Regional.\n" +
                    "Norwegian transit data from Entur (NLOD).\n" +
                    "Address search: Photon by komoot (OSM data).\n" +
                    "Boarding positions are derived from OpenStreetMap station data (ODbL) and are suggestions only.\n\n" +
                    "Hinna uses no Google services: no Play Services, no Firebase, no analytics.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private val testPlaces = listOf(
    "Göteborg Brunnsparken" to (57.7069 to 11.9679),
    "Oslo Jernbanetorget" to (59.9118 to 10.7502),
    "Uppsala C" to (59.8580 to 17.6460),
    "Rural: Ljusnedal, Jämtland" to (62.5530 to 12.6170),
)

/** Debug builds only: pretend to be somewhere else, to test Nearby, the map and widgets. */
@OptIn(ExperimentalLayoutApi::class)
/** "Allow all the time": the widgets can only follow you while Hinna is closed with it. */
@Composable
private fun WidgetLocationSection() {
    val ctx = LocalContext.current
    val loc = ctx.container.location
    var allowed by remember { mutableStateOf(loc.hasBackgroundPermission()) }
    // Back from the system screen: read the answer again
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                allowed = loc.hasBackgroundPermission()
                se.martin.hinna.widget.WidgetLocation.sync(ctx)
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    val ask = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        allowed = ok || loc.hasBackgroundPermission()
        se.martin.hinna.widget.WidgetLocation.sync(ctx)
        se.martin.hinna.widget.WidgetRefreshWorker.now(ctx)
    }
    Text("Widgets", style = MaterialTheme.typography.titleMedium)
    Text(if (allowed) "The Closest stop and Nearby widgets follow you, also while Hinna is closed."
        else "To show the stops where you are while Hinna is closed, the widgets need location set to \"Allow all the time\". Otherwise they use where you last opened Hinna.",
        style = MaterialTheme.typography.bodySmall)
    if (!allowed) OutlinedButton(onClick = {
        if (!loc.hasPermission()) return@OutlinedButton   // foreground location first (asked on Nearby)
        if (android.os.Build.VERSION.SDK_INT >= 29) ask.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }, enabled = loc.hasPermission()) { Text("Allow location all the time") }
    if (!loc.hasPermission()) Text("Allow location on the Nearby screen first.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun TestLocationSection() {
    val c = LocalContext.current.container
    val scope = rememberCoroutineScope()
    val current by se.martin.hinna.data.TestLocation.position.collectAsStateWithLifecycle()
    var text by remember { mutableStateOf(current?.let { "%.5f, %.5f".format(it.first, it.second) } ?: "") }
    fun use(p: Pair<Double, Double>?) {
        se.martin.hinna.data.TestLocation.position.value = p
        scope.launch { c.settings.setTestLocation(p) }
        text = p?.let { "%.5f, %.5f".format(it.first, it.second) } ?: ""
    }
    Text("Test location (debug build)", style = MaterialTheme.typography.titleMedium)
    Text(if (current == null) "Using your real location." else "Pretending to be at %.5f, %.5f.".format(current!!.first, current!!.second),
        style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        testPlaces.forEach { (name, p) -> FilterChip(current == p, { use(p) }, label = { Text(name) }) }
    }
    OutlinedTextField(text, { text = it }, label = { Text("Latitude, longitude") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            val parts = text.split(",").mapNotNull { it.trim().toDoubleOrNull() }
            if (parts.size == 2) use(parts[0] to parts[1])
        }) { Text("Use these coordinates") }
        if (current != null) OutlinedButton(onClick = { use(null) }) { Text("Use real location") }
    }
}
