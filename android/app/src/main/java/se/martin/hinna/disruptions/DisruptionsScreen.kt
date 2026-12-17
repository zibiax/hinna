package se.martin.hinna.disruptions

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import se.martin.hinna.container
import se.martin.hinna.model.Disruption
import se.martin.hinna.model.LineRef
import se.martin.hinna.model.TransitMode
import se.martin.hinna.model.parseTime
import se.martin.hinna.ui.common.ErrorBanner
import se.martin.hinna.ui.common.LineChip
import se.martin.hinna.ui.theme.HinnaTheme
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val dayFmt = DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneId.systemDefault())

@Composable
fun severityColor(s: String): Color = when (s) {
    "severe" -> MaterialTheme.colorScheme.error
    "warning" -> HinnaTheme.board.late
    else -> HinnaTheme.board.quiet
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DisruptionsScreen(onBack: () -> Unit, onFindRoute: () -> Unit) {
    val ctx = LocalContext.current
    val c = ctx.container
    val scope = rememberCoroutineScope()
    var notifyOk by remember { mutableStateOf(canNotify(ctx)) }
    val notifLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { notifyOk = canNotify(ctx) }
    val follows by c.follows.lines.collectAsStateWithLifecycle(emptyList())
    var list by remember { mutableStateOf<List<Disruption>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val board = HinnaTheme.board

    LaunchedEffect(reload, follows) {
        error = null
        val here = c.location.lastKnown()?.let { it.latitude to it.longitude } ?: c.settings.lastLocation()
        runCatching { c.backend.disruptions(watchQuery(c, here)) }
            .onSuccess { list = it; c.follows.markNew(it.filter { d -> d.match != "nearby" }.map { d -> d.id }) }
            .onFailure { error = it.message }
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            windowInsets = WindowInsets(0),
            title = { Text("Disruptions") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        )
        if (list == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        PullToRefreshBox(isRefreshing = false, onRefresh = { reload++ }, modifier = Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                error?.let { item { ErrorBanner(it, Modifier.padding(vertical = 8.dp)) } }

                item {
                    Text("Lines you follow", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
                    if (follows.isEmpty()) Text(
                        "Follow a line from any departure (tap it on a stop) to get notified when it's disrupted. " +
                            "Your favorite stops are watched automatically.",
                        style = MaterialTheme.typography.bodySmall, color = board.quiet,
                    ) else Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        follows.take(6).forEach { f ->
                            InputChip(selected = false, onClick = { scope.launch { c.follows.toggle(f) } },
                                label = { Text("${f.line} ✕") },
                                leadingIcon = { Box(Modifier.width(10.dp).height(10.dp).background(Color(se.martin.hinna.model.lineColor(f.line, TransitMode.of(f.mode))))) })
                        }
                    }
                    if (!notifyOk) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                        Text("Notifications are off, so disruptions only show here.",
                            style = MaterialTheme.typography.bodySmall, color = board.late, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = {
                            if (android.os.Build.VERSION.SDK_INT >= 33) notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            else ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName))
                        }) { Text("Turn on") }
                    }
                }

                val l = list.orEmpty()
                val mine = l.filter { it.match == "line" || it.match == "stop" }
                val near = l.filter { it.match == "nearby" }
                item { Text("Affecting you", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 16.dp, bottom = 6.dp)) }
                if (list != null && mine.isEmpty()) item {
                    Text("Nothing on your lines or favorite stops right now.", style = MaterialTheme.typography.bodySmall, color = board.quiet)
                }
                items(mine, key = { "m" + it.id }) { d ->
                    DisruptionItem(d, onAvoid = { lines -> c.tripAvoid.value = lines; onFindRoute() })
                }
                if (near.isNotEmpty()) item { Text("Near you", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 16.dp, bottom = 6.dp)) }
                items(near, key = { "n" + it.id }) { d ->
                    DisruptionItem(d, onAvoid = { lines -> c.tripAvoid.value = lines; onFindRoute() })
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
fun DisruptionItem(d: Disruption, onAvoid: (List<LineRef>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val board = HinnaTheme.board
    val edge = severityColor(d.severity)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(4.dp))
            .background(board.sign)
            .clickable { open = !open }
            .animateContentSize(),
    ) {
        Box(Modifier.width(5.dp).fillMaxHeight().background(edge))
        Column(Modifier.padding(12.dp).weight(1f)) {
            if (d.lines.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                d.lines.take(6).forEach { LineChip(it.line, TransitMode.of(it.mode)) }
                if (d.lines.size > 6) Text("+${d.lines.size - 6}", color = board.quiet, modifier = Modifier.align(Alignment.CenterVertically))
            }
            Text(d.title, style = MaterialTheme.typography.titleSmall, color = board.onSign)
            val where = d.stops.mapNotNull { it.name.ifBlank { null } }.distinct().take(3).joinToString(", ")
            if (where.isNotEmpty()) Text(where, style = MaterialTheme.typography.bodySmall, color = board.quiet)
            // When the title was taken from the description, don't say it twice
            val body = d.description.trim().removePrefix(d.title.trim()).trim()
            if (body.isNotBlank()) Text(
                body, style = MaterialTheme.typography.bodyMedium, color = board.onSign,
                maxLines = if (open) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp),
            )
            if (open) {
                val period = listOfNotNull(
                    d.start?.let { "From " + dayFmt.format(parseTime(it)) },
                    d.end?.let { "until " + dayFmt.format(parseTime(it)) },
                ).joinToString(" ")
                if (period.isNotEmpty()) Text(period, style = MaterialTheme.typography.bodySmall, color = board.quiet, modifier = Modifier.padding(top = 6.dp))
                if (d.lines.isNotEmpty()) OutlinedButton(onClick = { onAvoid(d.lines) }, modifier = Modifier.padding(top = 8.dp)) {
                    Text(if (d.lines.size == 1) "Find a route without line ${d.lines[0].line}" else "Find a route avoiding these lines")
                }
            }
        }
    }
}
