package se.martin.hinna

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.NearMe
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import se.martin.hinna.ui.map.MapScreen
import se.martin.hinna.ui.nearby.NearbyScreen
import se.martin.hinna.ui.search.SearchScreen
import se.martin.hinna.ui.settings.SettingsScreen
import se.martin.hinna.ui.stop.StopDetailScreen
import se.martin.hinna.ui.trip.TripScreen
import se.martin.hinna.ui.theme.HinnaTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handle(intent)
        setContent { HinnaTheme { HinnaApp() } }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: android.content.Intent?) {
        // Debug builds: adb shell am start -n se.martin.hinna/.MainActivity --ef mock_lat 57.7 --ef mock_lon 11.97
        if (BuildConfig.DEBUG && intent != null) {
            val clear = intent.getBooleanExtra("mock_clear", false)
            val lat = intent.getFloatExtra("mock_lat", Float.NaN).toDouble()
            val lon = intent.getFloatExtra("mock_lon", Float.NaN).toDouble()
            val p = if (clear) null else if (!lat.isNaN() && !lon.isNaN()) lat to lon else Unit
            if (p != Unit) {
                @Suppress("UNCHECKED_CAST") val pos = p as Pair<Double, Double>?
                se.martin.hinna.data.TestLocation.position.value = pos
                kotlinx.coroutines.runBlocking { container.settings.setTestLocation(pos) }
            }
        }
        if (intent?.getBooleanExtra(se.martin.hinna.disruptions.EXTRA_OPEN_DISRUPTIONS, false) == true) {
            container.openDisruptions.value = true
        }
    }
}

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("nearby", "Nearby", Icons.Default.NearMe),
    Tab("map", "Map", Icons.Default.Map),
    Tab("search", "Search", Icons.Default.Search),
    Tab("trip", "Trip", Icons.Default.Directions),
)

@Composable
fun HinnaApp() {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val current = entry?.destination?.route
    val c = LocalContext.current.container

    fun go(route: String) = nav.navigate(route) {
        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
    val openStop = { s: se.martin.hinna.model.Stop -> c.selectedStop.value = s; nav.navigate("stop") }
    val openSettings = { nav.navigate("settings") }
    val openDisruptions by c.openDisruptions.collectAsState()
    androidx.compose.runtime.LaunchedEffect(openDisruptions) {
        if (openDisruptions) { c.openDisruptions.value = false; nav.navigate("disruptions") { launchSingleTop = true } }
    }

    Scaffold(
        bottomBar = {
            if (current in tabs.map { it.route }) NavigationBar {
                tabs.forEach { t ->
                    NavigationBarItem(
                        selected = current == t.route, onClick = { go(t.route) },
                        icon = { Icon(t.icon, contentDescription = t.label) }, label = { Text(t.label) },
                    )
                }
            }
        },
    ) { pad ->
        NavHost(nav, startDestination = "nearby", modifier = Modifier.padding(pad)) {
            composable("nearby") { NearbyScreen(onStop = openStop, onSettings = openSettings, onDisruptions = { nav.navigate("disruptions") }) }
            composable("disruptions") { se.martin.hinna.disruptions.DisruptionsScreen(onBack = { nav.popBackStack() }, onFindRoute = { go("trip") }) }
            composable("map") { MapScreen(onStop = openStop) }
            composable("search") { SearchScreen(onStop = openStop) }
            composable("trip") { TripScreen() }
            composable("stop") { StopDetailScreen(onBack = { nav.popBackStack() }, onPlanFrom = { go("trip") }) }
            composable("settings") { SettingsScreen(onBack = { nav.popBackStack() }, onFeedback = { nav.navigate("feedback") }) }
            composable("feedback") { se.martin.hinna.ui.settings.FeedbackScreen(onBack = { nav.popBackStack() }) }
        }
    }
}
