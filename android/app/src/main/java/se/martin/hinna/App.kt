package se.martin.hinna

import android.app.Application
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.maplibre.android.MapLibre
import se.martin.hinna.data.Backend
import se.martin.hinna.data.FavoritesRepository
import se.martin.hinna.data.LocationRepository
import se.martin.hinna.data.SettingsRepository
import se.martin.hinna.data.dataStore
import se.martin.hinna.model.Stop
import se.martin.hinna.model.TripPlace
import se.martin.hinna.widget.WidgetRefreshWorker

/** Manual DI: one instance of each repository for the app, the widgets and the worker. */
class Container(context: Context) {
    val settings = SettingsRepository(context.dataStore)
    val favorites = FavoritesRepository(context.dataStore)
    val follows = se.martin.hinna.data.FollowRepository(context.dataStore)
    val savedTrips = se.martin.hinna.data.SavedTripsRepository(context.dataStore)
    val backend = Backend(settings)
    val location = LocationRepository(context)

    /** Cross-screen hand-offs (keeps navigation routes free of serialized objects). */
    val selectedStop = MutableStateFlow<Stop?>(null)
    val tripPrefill = MutableStateFlow<Pair<TripPlace?, TripPlace?>?>(null)
    /** Lines the trip planner should route around (set from a disruption). */
    val tripAvoid = MutableStateFlow<List<se.martin.hinna.model.LineRef>?>(null)
    /** Set when a disruption notification is tapped. */
    val openDisruptions = MutableStateFlow(false)
}

class App : Application() {
    lateinit var container: Container
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        MapLibre.getInstance(this)
        container = Container(this)
        WidgetRefreshWorker.schedule(this)
        se.martin.hinna.widget.WidgetLocation.sync(this)
        se.martin.hinna.disruptions.DisruptionWorker.schedule(this)
        if (BuildConfig.DEBUG) kotlinx.coroutines.runBlocking {
            se.martin.hinna.data.TestLocation.position.value = container.settings.testLocation()
        }
    }

    companion object {
        lateinit var instance: App
            private set
        val container get() = instance.container
    }
}

val Context.container: Container get() = (applicationContext as App).container
