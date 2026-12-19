package se.martin.hinna.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import se.martin.hinna.ui.theme.HinnaTheme
import se.martin.hinna.container
import se.martin.hinna.data.json
import se.martin.hinna.model.Stop
import se.martin.hinna.model.TripPlace

private fun Stop.toTripPlace() = TripPlace(id, name, lat, lon, country)

/** Base for widget configuration screens: resolves the widget id, saves config, finishes. */
abstract class WidgetConfigActivity : ComponentActivity() {
    protected var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    abstract val widget: GlanceAppWidget

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appWidgetId = intent?.extras?.getInt(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }
        setContent { HinnaTheme { Surface(Modifier.fillMaxSize()) { Content() } } }
    }

    @Composable
    abstract fun Content()

    protected suspend fun save(config: String) {
        val id = GlanceAppWidgetManager(this).getGlanceIdBy(appWidgetId)
        updateAppWidgetState(this, id) { it[CONFIG_KEY] = config; it.remove(BOARD_KEY) }
        widget.update(this, id)
        WidgetRefreshWorker.now(this)
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
        finish()
    }
}

@Composable
private fun FavoriteList(title: String, favs: List<Stop>, selected: (Stop) -> Boolean = { false },
                         onNearest: (() -> Unit)? = null, onPick: (Stop) -> Unit) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        if (onNearest != null) {
            Column(Modifier.fillMaxWidth().clickable { onNearest() }.padding(vertical = 12.dp)) {
                Text("📍 Closest stop")
                Text("Follows you: a starred stop when you're near one, else the closest station",
                    style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            }
            HorizontalDivider()
        } else if (favs.isEmpty()) Text("No favorites yet. Star a stop in Hinna first.", Modifier.padding(top = 12.dp), color = Color.Gray)
        LazyColumn {
            items(favs, key = { it.key() }) { s ->
                Row(Modifier.fillMaxWidth().clickable { onPick(s) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${s.flag} ${s.name}", Modifier.weight(1f))
                    if (selected(s)) Text("✓")
                }
                HorizontalDivider()
            }
        }
    }
}

class FavoriteStopConfigActivity : WidgetConfigActivity() {
    override val widget = FavoriteStopWidget()

    @Composable
    override fun Content() {
        val favs by container.favorites.favorites.collectAsStateWithLifecycle(emptyList())
        val scope = rememberCoroutineScope()
        FavoriteList("Show departures from", favs, onNearest = { scope.launch { save(NEAREST) } }) { s ->
            scope.launch { save(json.encodeToString(s.copy(distanceM = null))) }
        }
    }
}

class CommuteConfigActivity : WidgetConfigActivity() {
    override val widget = CommuteWidget()

    @Composable
    override fun Content() {
        val favs by container.favorites.favorites.collectAsStateWithLifecycle(emptyList())
        val scope = rememberCoroutineScope()
        var from by remember { mutableStateOf<Stop?>(null) }
        var swap by remember { mutableStateOf(true) }
        if (from == null) {
            FavoriteList("Commute from (e.g. home)", favs) { from = it }
        } else Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(swap, { swap = it })
                Text("Reverse direction after 12:00")
            }
            Button(onClick = { from = null }, Modifier.padding(horizontal = 16.dp)) { Text("← Change From") }
            FavoriteList("…to (e.g. work)", favs.filter { it.key() != from!!.key() }) { to ->
                scope.launch { save(json.encodeToString(CommuteConfig(from!!.toTripPlace(), to.toTripPlace(), swap))) }
            }
        }
    }
}
