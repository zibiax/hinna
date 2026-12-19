package se.martin.hinna.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import se.martin.hinna.container

/**
 * Keeps the Nearby and Closest stop widgets on the stops where you are. While one is on the home
 * screen and Hinna may use location all the time, every position the phone works out for any
 * app reaches [WidgetLocationReceiver]; moving [MOVE_M] or more refreshes the widget. The
 * periodic refresh asks for a fresh fix as well, so it also follows you when nothing else
 * uses location.
 */
object WidgetLocation {
    /** How far you move before the widget looks for other stops */
    const val MOVE_M = 200f

    private fun intent(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, WidgetLocationReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE, // mutable: the system adds the location
    )

    /** A Nearby widget, or a Favorite stop widget (which follows you unless given a fixed stop) */
    fun hasLocationWidget(context: Context) = AppWidgetManager.getInstance(context).let { m ->
        listOf(NearbyWidgetReceiver::class.java, FavoriteStopWidgetReceiver::class.java)
            .any { m.getAppWidgetIds(ComponentName(context, it)).isNotEmpty() }
    }

    /** Start or stop following, to match whether such a widget exists and the permission. */
    fun sync(context: Context) {
        val loc = context.container.location
        val pi = intent(context)
        if (hasLocationWidget(context) && loc.hasBackgroundPermission()) loc.watchPassively(pi, MOVE_M)
        else loc.stopWatching(pi)
    }
}

class WidgetLocationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        @Suppress("DEPRECATION")
        val l = intent.getParcelableExtra<Location>(LocationManager.KEY_LOCATION_CHANGED) ?: return
        if (l.hasAccuracy() && l.accuracy > 500f) return
        val prefs = context.getSharedPreferences("widget_location", Context.MODE_PRIVATE)
        val last = Location("last").apply {
            latitude = prefs.getFloat("lat", 0f).toDouble(); longitude = prefs.getFloat("lon", 0f).toDouble()
        }
        val now = System.currentTimeMillis()
        if (prefs.contains("lat") && l.distanceTo(last) < WidgetLocation.MOVE_M) return
        if (now - prefs.getLong("at", 0) < 60_000) return   // at most once a minute while on the move
        prefs.edit().putFloat("lat", l.latitude.toFloat()).putFloat("lon", l.longitude.toFloat()).putLong("at", now).apply()
        WidgetRefreshWorker.now(context, l)
    }
}
