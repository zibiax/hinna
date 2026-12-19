package se.martin.hinna.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.state.GlanceStateDefinition
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextDecoration
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import se.martin.hinna.MainActivity
import se.martin.hinna.R
import se.martin.hinna.data.json
import se.martin.hinna.model.TransitMode
import se.martin.hinna.model.lineColor
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val clock = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

abstract class BoardWidget(private val emptyText: String) : GlanceAppWidget() {
    override val stateDefinition: GlanceStateDefinition<*> = PreferencesGlanceStateDefinition
    override val sizeMode = SizeMode.Responsive(setOf(DpSize(180.dp, 60.dp), DpSize(180.dp, 110.dp), DpSize(250.dp, 180.dp)))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            val prefs = currentState<Preferences>()
            val board = prefs[BOARD_KEY]?.let { runCatching { json.decodeFromString<Board>(it) }.getOrNull() }
            GlanceTheme { BoardContent(board, emptyText) }
        }
    }
}

@Composable
private fun BoardContent(board: Board?, emptyText: String) {
    val size = LocalSize.current
    val maxRows = when {
        size.height < 100.dp -> 1
        size.height > 150.dp -> 6
        else -> 3
    }
    val nowS = Instant.now().epochSecond
    val stale = board != null && System.currentTimeMillis() - board.updatedAt > 20 * 60_000
    Column(
        GlanceModifier.fillMaxSize().background(GlanceTheme.colors.widgetBackground).cornerRadius(16.dp)
            .padding(12.dp).clickable(actionStartActivity<MainActivity>())
    ) {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(board?.title ?: emptyText, maxLines = 1,
                style = TextStyle(fontWeight = FontWeight.Bold, color = GlanceTheme.colors.onSurface),
                modifier = GlanceModifier.defaultWeight())
            Image(ImageProvider(R.drawable.ic_refresh), "Refresh",
                GlanceModifier.size(20.dp).clickable(actionRunCallback<RefreshAction>()))
        }
        board?.error?.let { Text(it, maxLines = 2, style = TextStyle(fontSize = 11.sp, color = GlanceTheme.colors.error)) }
        board?.note?.let { Text(it, style = TextStyle(fontWeight = FontWeight.Bold, color = GlanceTheme.colors.primary)) }
        var budget = maxRows
        board?.sections?.forEach { sec ->
            if (budget <= 0) return@forEach
            sec.title?.let { Text(it, maxLines = 1, style = TextStyle(fontSize = 11.sp, color = GlanceTheme.colors.onSurfaceVariant),
                modifier = GlanceModifier.padding(top = 4.dp)) }
            // Clock times stay correct between refreshes; past departures are hidden on each render
            // Next departure per platform / direction that hasn't left yet
            val rows = sec.rows.filter { it.epoch >= nowS - 30 }.distinctBy { it.key ?: (it.line + it.dest + it.epoch) }
                .take(if (sec.title != null) minOf(budget, 3) else budget)
            if (rows.isEmpty()) Text("No departures in the next hour", style = TextStyle(fontSize = 11.sp, color = GlanceTheme.colors.onSurfaceVariant))
            rows.forEach { r ->
                Row(GlanceModifier.fillMaxWidth().padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(GlanceModifier.background(ColorProvider(Color(lineColor(r.line, TransitMode.of(r.mode))))).cornerRadius(3.dp)
                        .padding(horizontal = 4.dp).width(40.dp), contentAlignment = Alignment.Center) {
                        Text(r.line.take(5), maxLines = 1, style = TextStyle(color = ColorProvider(Color.White), fontWeight = FontWeight.Bold, fontSize = 12.sp))
                    }
                    Text(r.dest + (r.note?.let { ", from $it" } ?: ""), maxLines = 1, modifier = GlanceModifier.defaultWeight().padding(start = 6.dp),
                        style = TextStyle(color = GlanceTheme.colors.onSurface,
                            textDecoration = if (r.cancelled) TextDecoration.LineThrough else TextDecoration.None))
                    val mins = (r.epoch - nowS) / 60
                    Text((if (!r.realtime) "ca " else "") + clock.format(Instant.ofEpochSecond(r.epoch)) +
                        if (size.width <= 200.dp) "" else if (mins <= 0) " (now)" else if (mins < 60) " ($mins′)" else "",
                        style = TextStyle(fontWeight = FontWeight.Bold, color = GlanceTheme.colors.onSurface))
                }
            }
            budget -= rows.size.coerceAtLeast(1)
        }
        if (board != null) Text(
            if (stale) "Tap ↻ to refresh · ${clock.format(Instant.ofEpochMilli(board.updatedAt))}"
            else "Updated ${clock.format(Instant.ofEpochMilli(board.updatedAt))} · Trafiklab/Entur",
            style = TextStyle(fontSize = 9.sp, color = GlanceTheme.colors.onSurfaceVariant),
            modifier = GlanceModifier.padding(top = 4.dp),
        )
    }
}

class FavoriteStopWidget : BoardWidget("Closest stop")
class NearbyWidget : BoardWidget("Nearby")
class CommuteWidget : BoardWidget("Set up commute")

class FavoriteStopWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = FavoriteStopWidget()
    override fun onEnabled(context: Context) { super.onEnabled(context); WidgetRefreshWorker.now(context) }
    override fun onDisabled(context: Context) { super.onDisabled(context); WidgetLocation.sync(context) }
}

class NearbyWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = NearbyWidget()
    override fun onEnabled(context: Context) { super.onEnabled(context); WidgetRefreshWorker.now(context) }
    override fun onDisabled(context: Context) { super.onDisabled(context); WidgetLocation.sync(context) }
}

class CommuteWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = CommuteWidget()
}
