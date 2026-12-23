package se.martin.hinna.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/** Order here = default Nearby order: rail first so the big station isn't buried under a bus stop. */
enum class TransitMode(val label: String, val emoji: String, val color: Long) {
    // Badge colours: saturated enough for white text, and none of them amber (amber means time)
    METRO("Metro", "🚇", 0xFF2F6FDB),
    COMMUTER_RAIL("Pendeltåg", "🚆", 0xFFC93C72),
    TRAM("Tram", "🚊", 0xFF7B5CD6),
    TRAIN("Train", "🚄", 0xFF3E8E5A),
    BUS("Bus", "🚌", 0xFFD2443A),
    FERRY("Ferry", "⛴️", 0xFF168CA0),
    OTHER("Other", "🚐", 0xFF6B7A89),
    WALK("Walk", "🚶", 0xFF8DA2B5);

    companion object {
        fun of(s: String?): TransitMode = entries.firstOrNull { it.name == s } ?: OTHER
        val selectable = listOf(METRO, COMMUTER_RAIL, TRAM, TRAIN, BUS, FERRY)
    }
}

/** Stockholm metro (tunnelbana) line colours. Lines 10–19 only exist in Stockholm,
 *  Oslo's T-bane lines are 1–5, so this never recolours Norwegian metro. */
private val stockholmMetro = mapOf(
    "10" to 0xFF0079C2, "11" to 0xFF0079C2,                       // Blå linjen
    "13" to 0xFFE1251B, "14" to 0xFFE1251B,                       // Röda linjen
    "17" to 0xFF179A47, "18" to 0xFF179A47, "19" to 0xFF179A47,   // Gröna linjen
)

/** Badge colour for a line: the line's own colour where it has a well-known one, else its mode's. */
fun lineColor(line: String?, mode: TransitMode): Long =
    (if (mode == TransitMode.METRO) stockholmMetro[line?.trim()] else null) ?: mode.color

/** Walking radius per mode: people walk further for rail than for a bus. */
val modeRadiusM = mapOf(
    TransitMode.BUS to 500, TransitMode.TRAM to 800, TransitMode.METRO to 1_200,
    TransitMode.COMMUTER_RAIL to 2_000, TransitMode.TRAIN to 3_000, TransitMode.FERRY to 1_500,
)

@Serializable
data class Stop(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val country: String,               // SE | NO
    val modes: List<String> = emptyList(),
    @SerialName("distance_m") val distanceM: Int? = null,   // straight line
    @SerialName("walk_m") val walkM: Int? = null,           // on foot, from the pedestrian router
    @SerialName("walk_s") val walkS: Int? = null,
) {
    /** Walking distance when routed, else straight line plus a typical detour. */
    val effectiveM: Int? get() = walkM ?: distanceM?.let { (it * 1.3).toInt() }
    val walkMinutes: Int? get() = walkS?.let { maxOf(1, (it + 30) / 60) } ?: effectiveM?.let { maxOf(1, it / 80) }
    val modeSet: Set<TransitMode> get() = modes.map(TransitMode::of).toSet()
    val flag: String get() = if (country == "NO") "🇳🇴" else "🇸🇪"
    /** Favorites compare by id, not by distance from wherever they were saved. */
    fun key() = "$country:$id"
    fun toTripPlace() = TripPlace(id = id, name = name, lat = lat, lon = lon, country = country)
}

@Serializable
data class Departure(
    val id: String,
    val line: String,
    val destination: String,
    val mode: String,
    val scheduled: String,
    val expected: String? = null,
    val platform: String? = null,
    val cancelled: Boolean = false,
    val realtime: Boolean = false,
    val alerts: List<String> = emptyList(),
) {
    val transitMode get() = TransitMode.of(mode)
    val time: Instant get() = parseTime(expected ?: scheduled)
    val scheduledTime: Instant get() = parseTime(scheduled)
    fun minutesUntil(now: Instant = Instant.now()): Long = Duration.between(now, time).toMinutes()
    val delayMinutes: Long get() = if (expected == null) 0 else Duration.between(scheduledTime, time).toMinutes()
}

fun parseTime(s: String): Instant = OffsetDateTime.parse(s).toInstant()

@Serializable
data class DeparturesResponse(val departures: List<Departure>, @SerialName("fetched_at") val fetchedAt: String? = null)

@Serializable
data class StopsResponse(val stops: List<Stop>)

@Serializable
data class Place(
    val kind: String,                  // stop | address
    val id: String? = null,
    val name: String,
    val lat: Double,
    val lon: Double,
    val country: String,
    val modes: List<String> = emptyList(),
) {
    fun toTripPlace() = TripPlace(id = id, name = name, lat = lat, lon = lon, country = country)
    /** A stop result as a Stop, for starring it; null for addresses. */
    fun toStop(): Stop? = if (kind == "stop" && id != null) Stop(id, name, lat, lon, country, modes) else null
}

@Serializable
data class PlacesResponse(val places: List<Place>)

@Serializable
data class TripPlace(val id: String? = null, val name: String? = null, val lat: Double, val lon: Double, val country: String? = null)

/** A saved From → To. from == null means "my location". */
@Serializable
data class SavedTrip(val from: TripPlace? = null, val to: TripPlace) {   // default: nulls are omitted when stored
    fun key() = "${from?.id ?: from?.let { "%.4f,%.4f".format(it.lat, it.lon) } ?: "here"}>${to.id ?: "%.4f,%.4f".format(to.lat, to.lon)}"
    val title get() = "${from?.name ?: "My location"} → ${to.name ?: "Destination"}"
}

@Serializable
data class TripRequest(
    val from: TripPlace,
    val to: TripPlace,
    val time: String? = null,
    @SerialName("arrive_by") val arriveBy: Boolean = false,
    @SerialName("step_free") val stepFree: Boolean = false,
    @SerialName("avoid_lines") val avoidLines: List<LineRef> = emptyList(),
    @SerialName("allow_separate_tickets") val allowSeparateTickets: Boolean = false,
    /** "fastest" or "fewest_transfers" */
    val prefer: String = "fastest",
)

/** A line as people know it: number + mode (+ where, since numbers repeat between regions). */
@Serializable
data class LineRef(val line: String, val mode: String)

@Serializable
data class FollowedLine(val country: String, val line: String, val mode: String, val lat: Double, val lon: Double, val stopName: String) {
    fun key() = "$country|$mode|$line"
}

@Serializable
data class DisruptionStop(val id: String, val name: String = "", val lat: Double? = null, val lon: Double? = null)

@Serializable
data class Disruption(
    val id: String,
    val country: String,
    val region: String = "",
    val title: String,
    val description: String = "",
    val severity: String = "info",       // info | warning | severe
    val start: String? = null,
    val end: String? = null,
    val lines: List<LineRef> = emptyList(),
    val stops: List<DisruptionStop> = emptyList(),
    val match: String? = null,           // line | stop | nearby
)

@Serializable
data class WatchStop(val country: String, val id: String, val name: String, val lat: Double, val lon: Double)

@Serializable
data class DisruptionQuery(
    val lat: Double? = null,
    val lon: Double? = null,
    @SerialName("radius_m") val radiusM: Double = 1500.0,
    val lines: List<FollowedLine> = emptyList(),
    val stops: List<WatchStop> = emptyList(),
)

@Serializable
data class DisruptionsResponse(val disruptions: List<Disruption>)

@Serializable
data class LegPlace(
    val name: String,
    val lat: Double? = null,
    val lon: Double? = null,
    @SerialName("stop_id") val stopId: String? = null,
    val platform: String? = null,
)

@Serializable
data class Boarding(
    @SerialName("stop_key") val stopKey: String,
    val platform: String? = null,
    val line: String? = null,
    @SerialName("heading_deg") val headingDeg: Double? = null,
    val target: List<Double>? = null,
    val part: String,                  // FRONT | MIDDLE | BACK | ANY
    val car: Int? = null,
    val cars: Int? = null,
    val reason: String,
    val source: String,
)

@Serializable
data class Leg(
    val mode: String,
    val line: String? = null,
    val direction: String? = null,
    val from: LegPlace,
    val to: LegPlace,
    val start: String? = null,
    val end: String? = null,
    val path: List<List<Double>> = emptyList(),
    val country: String? = null,
    val boarding: Boarding? = null,
    val cancelled: Boolean = false,
    val disruptions: List<LegDisruption> = emptyList(),
    val operator: String? = null,
    @SerialName("own_ticket") val ownTicket: Boolean = false,
    val stops: List<LegStop> = emptyList(),
    @SerialName("journey_id") val journeyId: String? = null,
) {
    val transitMode get() = TransitMode.of(mode)
}

@Serializable
data class LegStop(val name: String, val time: String? = null)

@Serializable
data class LegDisruption(val id: String, val title: String, val severity: String)

@Serializable
data class Trip(val legs: List<Leg>, val start: String? = null, val end: String? = null, val fastest: Boolean = false) {
    val startTime: Instant? get() = start?.let(::parseTime)
    val endTime: Instant? get() = end?.let(::parseTime)
    val firstRide: Leg? get() = legs.firstOrNull { it.mode != "WALK" }
    /** Number of times you change vehicle */
    val changes: Int get() = (legs.count { it.mode != "WALK" } - 1).coerceAtLeast(0)
}

@Serializable
data class TripsResponse(val trips: List<Trip>, val provider: String? = null)

@Serializable
data class Vehicle(
    val id: String,
    val lat: Double,
    val lon: Double,
    val bearing: Double? = null,
    val mode: String,
    val line: String = "",
    val destination: String = "",
    @SerialName("delay_s") val delayS: Double? = null,
    val updated: String? = null,
    val country: String,
)

@Serializable
data class VehiclesResponse(val vehicles: List<Vehicle>, val sources: List<String>? = null)

@Serializable
data class Feedback(
    @SerialName("stop_key") val stopKey: String,
    val platform: String?,
    val line: String?,
    @SerialName("heading_deg") val headingDeg: Double?,
    val target: List<Double>?,
    val part: String,
    val car: Int?,
    val source: String,
    val vote: Int,
)
