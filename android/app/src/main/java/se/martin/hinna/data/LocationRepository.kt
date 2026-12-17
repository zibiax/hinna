package se.martin.hinna.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flatMapLatest

/** Location from the platform LocationManager only: works on GrapheneOS without Play Services.
 *  Never FusedLocationProviderClient (that lives in Google Play Services). */
/** Debug builds: a fixed test position that replaces GPS everywhere (Settings or adb). */
object TestLocation {
    val position = kotlinx.coroutines.flow.MutableStateFlow<Pair<Double, Double>?>(null)
    fun asLocation(p: Pair<Double, Double>) = Location("test").apply {
        latitude = p.first; longitude = p.second; accuracy = 5f; time = System.currentTimeMillis()
    }
}

class LocationRepository(private val context: Context) {
    private val lm = context.getSystemService(LocationManager::class.java)

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Every live provider: the platform fused provider (if the OS has one) plus GPS and network directly.
     *  Without Play Services there is often no network location, and AOSP's fused provider only turns
     *  GPS on for high-accuracy requests, so asking GPS directly is what gets a first fix. */
    private fun providers(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31 && lm.hasProvider(LocationManager.FUSED_PROVIDER)) add(LocationManager.FUSED_PROVIDER)
        if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
        if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
        if (isEmpty() && lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER)) add(LocationManager.PASSIVE_PROVIDER)
    }

    /** False on de-Googled phones until the user enables an OS network-location service
     *  (GrapheneOS: Settings → Location → Location services → Network location). Without it,
     *  indoor fixes depend on GPS alone. */
    fun networkLocationEnabled(): Boolean = runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)

    /** Last known position across all providers: instant result while waiting for a fresh fix. */
    @SuppressLint("MissingPermission")
    fun lastKnown(): Location? {
        TestLocation.position.value?.let { return TestLocation.asLocation(it) }
        if (!hasPermission()) return null
        return lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    @SuppressLint("MissingPermission")
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun updates(minDistanceM: Float = 100f): Flow<Location> = TestLocation.position.flatMapLatest { test ->
        if (test != null) kotlinx.coroutines.flow.flowOf(TestLocation.asLocation(test)) else realUpdates(minDistanceM)
    }

    @SuppressLint("MissingPermission")
    private fun realUpdates(minDistanceM: Float): Flow<Location> = callbackFlow {
        if (!hasPermission()) {
            close(); return@callbackFlow
        }
        lastKnown()?.let { trySend(it) }
        val listener = LocationListenerCompat { trySend(it) }
        val request = LocationRequestCompat.Builder(10_000L)
            .setMinUpdateDistanceMeters(minDistanceM)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)   // only while a screen is visible
            .build()
        providers().forEach { p ->
            runCatching { LocationManagerCompat.requestLocationUpdates(lm, p, request, listener, Looper.getMainLooper()) }
        }
        awaitClose { LocationManagerCompat.removeUpdates(lm, listener) }
    }
}
