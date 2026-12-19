package se.martin.hinna.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import se.martin.hinna.BuildConfig
import se.martin.hinna.model.Stop
import se.martin.hinna.model.TransitMode

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "hinna")

data class Settings(
    val backendUrl: String,
    val appToken: String,
    val stepFree: Boolean,
    val preferredModes: Set<TransitMode>,
    val hiddenModes: Set<TransitMode>,
    val lastChip: TransitMode?,
    val showVehicles: Boolean,
    val allowSeparateTickets: Boolean,
    /** Trip planner: rank by fewest changes instead of arrival */
    val fewestTransfers: Boolean,
)

class SettingsRepository(private val store: DataStore<Preferences>) {
    private object K {
        val url = stringPreferencesKey("backend_url")
        val token = stringPreferencesKey("app_token")
        val stepFree = booleanPreferencesKey("step_free")
        val preferred = stringPreferencesKey("preferred_modes")
        val hidden = stringPreferencesKey("hidden_modes")
        val chip = stringPreferencesKey("last_chip")
        val vehicles = booleanPreferencesKey("show_vehicles")
        val separate = booleanPreferencesKey("allow_separate_tickets")
        val fewest = booleanPreferencesKey("fewest_transfers")
        val lastLat = doublePreferencesKey("last_lat")
        val lastLon = doublePreferencesKey("last_lon")
        val lastAt = longPreferencesKey("last_loc_at")
    }

    private fun modes(s: String?) = s?.split(',')?.mapNotNull { m -> TransitMode.entries.firstOrNull { it.name == m } }?.toSet()

    val settings: Flow<Settings> = store.data.map { p ->
        Settings(
            // A saved loopback address only worked through `adb reverse` during development
            backendUrl = p[K.url]?.takeUnless { "127.0.0.1" in it || "localhost" in it } ?: BuildConfig.BACKEND_URL,
            appToken = p[K.token] ?: BuildConfig.APP_TOKEN,
            stepFree = p[K.stepFree] ?: false,
            preferredModes = modes(p[K.preferred]) ?: setOf(TransitMode.METRO, TransitMode.COMMUTER_RAIL),
            hiddenModes = modes(p[K.hidden]) ?: emptySet(),
            lastChip = p[K.chip]?.let { c -> TransitMode.entries.firstOrNull { it.name == c } },
            showVehicles = p[K.vehicles] ?: true,
            allowSeparateTickets = p[K.separate] ?: false,
            fewestTransfers = p[K.fewest] ?: false,
        )
    }.distinctUntilChanged()   // DataStore emits on every write (e.g. last location); only real changes matter

    suspend fun current(): Settings = settings.first()

    suspend fun setBackend(url: String, token: String) = store.edit { it[K.url] = url.trim(); it[K.token] = token.trim() }
    suspend fun setStepFree(v: Boolean) = store.edit { it[K.stepFree] = v }
    suspend fun setShowVehicles(v: Boolean) = store.edit { it[K.vehicles] = v }
    suspend fun setAllowSeparateTickets(v: Boolean) = store.edit { it[K.separate] = v }
    suspend fun setFewestTransfers(v: Boolean) = store.edit { it[K.fewest] = v }
    suspend fun setPreferred(m: Set<TransitMode>) = store.edit { it[K.preferred] = m.joinToString(",") { x -> x.name } }
    suspend fun setHidden(m: Set<TransitMode>) = store.edit { it[K.hidden] = m.joinToString(",") { x -> x.name } }
    suspend fun setLastChip(m: TransitMode?) = store.edit { if (m == null) it.remove(K.chip) else it[K.chip] = m.name }

    /** The widget uses the last position the app saw (no background location permission needed). */
    suspend fun saveLastLocation(lat: Double, lon: Double) = store.edit {
        it[K.lastLat] = lat; it[K.lastLon] = lon; it[K.lastAt] = System.currentTimeMillis()
    }
    private val TEST_LAT = doublePreferencesKey("test_lat")
    private val TEST_LON = doublePreferencesKey("test_lon")

    suspend fun setTestLocation(p: Pair<Double, Double>?) = store.edit {
        if (p == null) { it.remove(TEST_LAT); it.remove(TEST_LON) } else { it[TEST_LAT] = p.first; it[TEST_LON] = p.second }
    }

    suspend fun testLocation(): Pair<Double, Double>? {
        val p = store.data.first()
        return p[TEST_LAT]?.let { la -> p[TEST_LON]?.let { lo -> la to lo } }
    }

    /** When [lastLocation] was saved (epoch ms) */
    suspend fun lastLocationAt(): Long? = store.data.first()[K.lastAt]

    suspend fun lastLocation(): Pair<Double, Double>? {
        TestLocation.position.value?.let { return it }
        val p = store.data.first()
        val lat = p[K.lastLat] ?: return null
        val lon = p[K.lastLon] ?: return null
        return lat to lon
    }
}

/** Lines the user follows for disruption notifications, and which disruptions were already notified. */
class FollowRepository(private val store: DataStore<Preferences>) {
    private val LINES = stringPreferencesKey("followed_lines")
    private val NOTIFIED = stringPreferencesKey("notified_disruptions")

    val lines: Flow<List<se.martin.hinna.model.FollowedLine>> = store.data.map { p ->
        p[LINES]?.let { runCatching { json.decodeFromString<List<se.martin.hinna.model.FollowedLine>>(it) }.getOrNull() } ?: emptyList()
    }.distinctUntilChanged()

    suspend fun current() = lines.first()

    suspend fun toggle(l: se.martin.hinna.model.FollowedLine) = store.edit { p ->
        val cur = p[LINES]?.let { runCatching { json.decodeFromString<List<se.martin.hinna.model.FollowedLine>>(it) }.getOrNull() } ?: emptyList()
        p[LINES] = json.encodeToString(if (cur.any { it.key() == l.key() }) cur.filterNot { it.key() == l.key() } else cur + l)
    }

    /** Returns the ids not notified before, and remembers them (keeps the last 300). */
    suspend fun markNew(ids: List<String>): Set<String> {
        var fresh = emptySet<String>()
        store.edit { p ->
            val seen = p[NOTIFIED]?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()
            fresh = ids.toSet() - seen.toSet()
            p[NOTIFIED] = (seen + fresh).takeLast(300).joinToString("\n")
        }
        return fresh
    }
}

class SavedTripsRepository(private val store: DataStore<Preferences>) {
    private val KEY = stringPreferencesKey("saved_trips")
    private fun decode(s: String?) =
        s?.let { runCatching { json.decodeFromString<List<se.martin.hinna.model.SavedTrip>>(it) }.getOrNull() } ?: emptyList()

    val trips: Flow<List<se.martin.hinna.model.SavedTrip>> = store.data.map { decode(it[KEY]) }.distinctUntilChanged()

    suspend fun toggle(t: se.martin.hinna.model.SavedTrip) = store.edit { p ->
        val cur = decode(p[KEY])
        p[KEY] = json.encodeToString(if (cur.any { it.key() == t.key() }) cur.filterNot { it.key() == t.key() } else cur + t)
    }
}

class FavoritesRepository(private val store: DataStore<Preferences>) {
    private val KEY = stringPreferencesKey("favorites")

    val favorites: Flow<List<Stop>> = store.data.map { p -> decode(p[KEY]) }.distinctUntilChanged()

    private fun decode(s: String?): List<Stop> =
        s?.let { runCatching { json.decodeFromString<List<Stop>>(it) }.getOrNull() } ?: emptyList()

    suspend fun current(): List<Stop> = favorites.first()

    suspend fun toggle(stop: Stop) = store.edit { p ->
        val cur = decode(p[KEY])
        val clean = stop.copy(distanceM = null)
        p[KEY] = json.encodeToString(
            if (cur.any { it.key() == stop.key() }) cur.filterNot { it.key() == stop.key() } else cur + clean
        )
    }
}
