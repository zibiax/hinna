package se.martin.hinna.data

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import se.martin.hinna.model.DeparturesResponse
import se.martin.hinna.model.Departure
import se.martin.hinna.model.Feedback
import se.martin.hinna.model.Place
import se.martin.hinna.model.PlacesResponse
import se.martin.hinna.model.Stop
import se.martin.hinna.model.StopsResponse
import se.martin.hinna.model.Trip
import se.martin.hinna.model.TripRequest
import se.martin.hinna.model.TripsResponse
import se.martin.hinna.model.Vehicle
import se.martin.hinna.model.VehiclesResponse

/** Provider-agnostic interface (guide §6). The app has one implementation: the Hinna backend,
 *  which talks to Trafiklab/ResRobot (Sweden) and Entur (Norway) and keeps the API keys. */
interface TransitProvider {
    suspend fun nearbyStops(lat: Double, lon: Double, radiusM: Int): List<Stop>
    suspend fun searchStops(query: String): List<Stop>
    suspend fun departures(stop: Stop): List<Departure>
    suspend fun trips(request: TripRequest): List<Trip>
}

class BackendException(message: String) : Exception(message)

@kotlinx.serialization.Serializable
data class AppFeedback(
    val message: String,
    @kotlinx.serialization.SerialName("reply_to") val replyTo: String,
    val category: String?,
    val diagnostics: Map<String, String>,
)

val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

class Backend(private val settings: SettingsRepository) : TransitProvider {
    private val http = HttpClient(OkHttp) {
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 8_000
        }
        expectSuccess = false
    }

    private suspend fun base(): Pair<String, String> {
        val s = settings.current()
        return s.backendUrl.trimEnd('/') to s.appToken
    }

    private suspend fun check(r: HttpResponse): HttpResponse {
        if (!r.status.isSuccess()) {
            val text = r.bodyAsText()
            val msg = runCatching { json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content }
                .getOrNull() ?: "HTTP ${r.status.value}"
            throw BackendException(if (r.status.value == 401) "Backend rejected the app token (check Settings)" else msg)
        }
        return r
    }

    private suspend inline fun <reified T> get(path: String, vararg params: Pair<String, Any?>): T {
        val (url, token) = base()
        val r = try {
            http.get("$url$path") {
                if (token.isNotEmpty()) header("X-App-Token", token)
                params.forEach { (k, v) -> if (v != null) parameter(k, v) }
            }
        } catch (e: Exception) {
            throw BackendException("Can't reach the backend at $url (${e.javaClass.simpleName})")
        }
        return check(r).body()
    }

    private suspend inline fun <reified B, reified T> post(path: String, body: B): T {
        val (url, token) = base()
        val r = try {
            http.post("$url$path") {
                if (token.isNotEmpty()) header("X-App-Token", token)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        } catch (e: Exception) {
            throw BackendException("Can't reach the backend at $url (${e.javaClass.simpleName})")
        }
        return check(r).body()
    }

    override suspend fun nearbyStops(lat: Double, lon: Double, radiusM: Int): List<Stop> =
        get<StopsResponse>("/api/stops/nearby", "lat" to lat, "lon" to lon, "radius" to radiusM, "limit" to 120, "walk" to 1).stops

    override suspend fun searchStops(query: String): List<Stop> =
        get<StopsResponse>("/api/stops/search", "q" to query).stops

    override suspend fun departures(stop: Stop): List<Departure> = departures(stop.id, stop.country)

    suspend fun departures(stopId: String, country: String): List<Departure> =
        get<DeparturesResponse>("/api/departures", "stop_id" to stopId, "country" to country).departures

    suspend fun places(query: String, lat: Double?, lon: Double?): List<Place> =
        get<PlacesResponse>("/api/places/search", "q" to query, "lat" to lat, "lon" to lon).places

    override suspend fun trips(request: TripRequest): List<Trip> =
        post<TripRequest, TripsResponse>("/api/trips", request).trips

    suspend fun vehicles(minLat: Double, minLon: Double, maxLat: Double, maxLon: Double): List<Vehicle> =
        get<VehiclesResponse>("/api/vehicles", "min_lat" to minLat, "min_lon" to minLon,
            "max_lat" to maxLat, "max_lon" to maxLon).vehicles

    suspend fun feedback(f: Feedback) {
        post<Feedback, Map<String, Boolean>>("/api/feedback", f)
    }

    suspend fun disruptions(q: se.martin.hinna.model.DisruptionQuery): List<se.martin.hinna.model.Disruption> =
        post<se.martin.hinna.model.DisruptionQuery, se.martin.hinna.model.DisruptionsResponse>("/api/disruptions", q).disruptions

    @kotlinx.serialization.Serializable
    data class JourneyVehicle(
        val vehicle: Vehicle? = null,
        @kotlinx.serialization.SerialName("journey_id") val journeyId: String? = null,
        /** When this journey is expected at the boarding stop (real time when [atStopRealtime]). */
        @kotlinx.serialization.SerialName("at_stop") val atStop: String? = null,
        @kotlinx.serialization.SerialName("at_stop_realtime") val atStopRealtime: Boolean = false,
    )

    /** The vehicle running one leg ("your train"), or null if it isn't out yet. */
    suspend fun journeyVehicle(leg: se.martin.hinna.model.Leg, knownJourney: String?): JourneyVehicle =
        get("/api/journey-vehicle", "country" to (leg.country ?: "SE"), "journey_id" to (knownJourney ?: leg.journeyId),
            "stop_id" to leg.from.stopId, "line" to leg.line, "mode" to leg.mode, "time" to leg.start,
            "dest" to leg.direction, "platform" to leg.from.platform,
            "lat" to leg.from.lat, "lon" to leg.from.lon)

    suspend fun sendAppFeedback(message: String, replyTo: String, category: String?, diagnostics: Map<String, String>) {
        post<AppFeedback, Map<String, Boolean>>("/api/app-feedback", AppFeedback(message, replyTo, category, diagnostics))
    }

    suspend fun health(): String {
        val (url, _) = base()
        return try {
            http.get("$url/api/health").bodyAsText()
        } catch (e: Exception) {
            throw BackendException("Can't reach $url: ${e.message}")
        }
    }
}
