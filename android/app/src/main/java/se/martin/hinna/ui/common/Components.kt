package se.martin.hinna.ui.common

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import se.martin.hinna.model.Boarding
import se.martin.hinna.model.Departure
import se.martin.hinna.model.TransitMode
import se.martin.hinna.model.lineColor
import se.martin.hinna.ui.theme.HinnaTheme
import se.martin.hinna.ui.theme.Overpass
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

val clockFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

fun TransitMode.composeColor() = Color(color)

/** Recomposes every 15 s so the countdown moves between fetches. */
@Composable
fun rememberNow(periodMs: Long = 15_000): Instant {
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(periodMs); now = Instant.now()
        }
    }
    return now
}

/** Square line badge, like the plates on SL and Ruter signs. */
@Composable
fun LineChip(line: String, mode: TransitMode, modifier: Modifier = Modifier, large: Boolean = false) {
    Box(
        modifier
            .clip(RoundedCornerShape(3.dp))
            .background(Color(lineColor(line, mode)))
            .widthIn(min = if (large) 48.dp else 40.dp)
            .heightIn(min = if (large) 34.dp else 28.dp)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            line.ifEmpty { mode.emoji }, color = Color.White, maxLines = 1,
            fontFamily = Overpass, fontWeight = FontWeight.ExtraBold, fontSize = if (large) 20.sp else 16.sp,
        )
    }
}

/**
 * One departure. The minutes are the hero: big, heavy, tabular, amber on dark.
 * The clock time sits small underneath so it's still right after the screen has been off.
 */
@Composable
fun DepartureRow(d: Departure, now: Instant, onClick: (() -> Unit)? = null, note: String? = null) {
    val board = HinnaTheme.board
    val mode = d.transitMode
    val m = d.minutesUntil(now)
    val desc = "${mode.label} ${d.line} to ${d.destination}, " +
        if (d.cancelled) "cancelled" else if (m <= 0) "leaving now" else "in $m minutes"
    Row(
        Modifier
            .fillMaxWidth()
            .let { if (onClick != null) it.clickable(onClick = onClick) else it }
            .padding(vertical = 8.dp)
            .semantics(mergeDescendants = true) { contentDescription = desc },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LineChip(d.line, mode)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                d.destination, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                textDecoration = if (d.cancelled) TextDecoration.LineThrough else null,
                color = if (d.cancelled) board.quiet else MaterialTheme.colorScheme.onSurface,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                // Big stations have many bus stop positions (Gullmarsplan A–Z): say which one
                platformLabel(mode, d.platform)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = board.quiet) }
                if (d.delayMinutes > 0) Text("${d.delayMinutes} min late", style = MaterialTheme.typography.bodySmall, color = board.late)
            }
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1,
                overflow = TextOverflow.Ellipsis) }
            d.alerts.firstOrNull()?.let {
                Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = board.late)
            }
        }
        Spacer(Modifier.width(8.dp))
        Countdown(d, m)
    }
}

@Composable
private fun Countdown(d: Departure, minutes: Long) {
    val board = HinnaTheme.board
    Column(horizontalAlignment = Alignment.End, modifier = Modifier.widthIn(min = 64.dp)) {
        when {
            d.cancelled -> Text("Cancelled", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
            minutes <= 0 -> Text("Now", fontFamily = Overpass, fontWeight = FontWeight.Black, fontSize = 28.sp,
                lineHeight = 28.sp, color = board.minutesNow)
            minutes < 60 -> Row(verticalAlignment = Alignment.Bottom) {
                Text(minutes.toString(), color = board.minutes, style = TextStyle(fontFamily = Overpass,
                    fontWeight = FontWeight.Black, fontSize = 32.sp, lineHeight = 30.sp, fontFeatureSettings = "tnum"))
                Text(" min", style = MaterialTheme.typography.labelMedium, color = board.minutes,
                    modifier = Modifier.padding(bottom = 3.dp))
            }
            else -> Text(clockFmt.format(d.time), color = board.minutes, style = TextStyle(fontFamily = Overpass,
                fontWeight = FontWeight.Black, fontSize = 24.sp, fontFeatureSettings = "tnum"))
        }
        if (!d.cancelled) Text(
            (if (d.realtime) "" else "approx. ") + clockFmt.format(d.time),
            style = MaterialTheme.typography.labelSmall, color = board.quiet,
        )
    }
}

/**
 * The train seen from the side, front to the left (direction of travel), with the car to
 * board in filled. A small mark under it shows where the stairs or lift meet the platform.
 */
@Composable
fun TrainBar(b: Boarding, modifier: Modifier = Modifier) {
    val cars = (b.cars ?: 3).coerceIn(1, 10)
    val hi: Set<Int> = when {
        b.part == "ANY" -> (0 until cars).toSet()
        b.car != null -> setOf((b.car - 1).coerceIn(0, cars - 1))
        else -> setOf(when (b.part) { "FRONT" -> 0; "MIDDLE" -> cars / 2; else -> cars - 1 })
    }
    val on = MaterialTheme.colorScheme.primary
    val off = MaterialTheme.colorScheme.outlineVariant
    val mark = HinnaTheme.board.onSign
    Canvas(modifier.fillMaxWidth().height(34.dp)) {
        val gap = 3.dp.toPx()
        val nose = 10.dp.toPx()
        val h = 18.dp.toPx()
        val carW = (size.width - nose - gap * (cars - 1)) / cars
        for (i in 0 until cars) {
            val x = nose + i * (carW + gap)
            val color = if (i in hi) on else off
            if (i == 0) {
                // Sloped cab on the front car
                val p = Path().apply {
                    moveTo(x + carW, 0f); lineTo(x, 0f); lineTo(x - nose, h); lineTo(x + carW, h); close()
                }
                drawPath(p, color)
            } else {
                drawRoundRect(color, Offset(x, 0f), Size(carW, h), CornerRadius(2.dp.toPx()))
            }
            if (i in hi && b.part != "ANY") {
                // Where you step off: a small tick under the car
                val cx = x + carW / 2
                drawLine(mark, Offset(cx, h + 4.dp.toPx()), Offset(cx, size.height), strokeWidth = 2.dp.toPx())
            }
        }
    }
}

@Composable
fun BoardingAdvice(b: Boarding, onVote: ((Int) -> Unit)? = null) {
    var voted by remember(b) { mutableIntStateOf(0) }
    val board = HinnaTheme.board
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(board.sign)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        val headline = when (b.part) {
            "ANY" -> "Board anywhere"
            else -> "Board at the ${b.part.lowercase()}" + (b.car?.let { c -> ", car $c of ${b.cars}" } ?: "")
        }
        Text(headline, style = MaterialTheme.typography.titleSmall, color = board.onSign)
        Spacer(Modifier.height(8.dp))
        TrainBar(b, Modifier.padding(end = 4.dp))
        Spacer(Modifier.height(6.dp))
        Text(b.reason, style = MaterialTheme.typography.bodySmall, color = board.quiet)
        if (onVote != null) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text(
                if (voted == 0) "Suggested from station maps. Was it right?" else "Thanks, that helps improve this station.",
                style = MaterialTheme.typography.labelSmall, color = board.quiet, modifier = Modifier.weight(1f),
            )
            if (voted == 0) {
                Text("👍", Modifier.clickable { voted = 1; onVote(1) }.padding(10.dp))
                Text("👎", Modifier.clickable { voted = -1; onVote(-1) }.padding(10.dp))
            }
        }
    }
}

@Composable
fun ErrorBanner(msg: String, modifier: Modifier = Modifier) {
    Text(
        msg, modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(12.dp),
        color = MaterialTheme.colorScheme.onErrorContainer,
        style = MaterialTheme.typography.bodySmall,
    )
}

/** Walking time first (what you decide on), straight-line distance second. */
fun walkMinutes(distanceM: Int?): String? = distanceM?.let { "${maxOf(1, it / 80)} min walk" }

fun distanceText(distanceM: Int?): String? = distanceM?.let { if (it >= 1000) "%.1f km".format(it / 1000.0) else "$it m" }

@Composable
fun WalkLine(stop: se.martin.hinna.model.Stop, modifier: Modifier = Modifier) {
    val board = HinnaTheme.board
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        stop.walkMinutes?.let { Text("$it min walk", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = board.onSign) }
        // Routed distance when we have it; "about" marks a straight-line estimate
        (stop.walkM ?: stop.distanceM)?.let {
            Text((if (stop.walkM == null) "about " else "") + distanceText(it), style = MaterialTheme.typography.bodySmall, color = board.quiet)
        }
    }
}

/** Where to board: a train or metro platform, a bus stop position (läge / holdeplass), or a ferry pier. */
fun platformLabel(mode: TransitMode, p: String?): String? {
    // Stop letters are capitals on the signs: "N", not "n"
    val v = p?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.length <= 2) it.uppercase() else it } ?: return null
    return when (mode) {
        TransitMode.BUS -> "Stop $v"
        TransitMode.FERRY -> "Pier $v"
        else -> "Platform $v"
    }
}
