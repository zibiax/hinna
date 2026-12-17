package se.martin.hinna.map

import android.annotation.SuppressLint
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import se.martin.hinna.data.LocationRepository
import se.martin.hinna.model.Stop
import se.martin.hinna.model.TransitMode
import se.martin.hinna.model.Vehicle
import se.martin.hinna.model.lineColor

/** OpenFreeMap: free OSM vector tiles, no key. Never tile.openstreetmap.org (usage policy). */
private const val STYLE_LIGHT = "https://tiles.openfreemap.org/styles/positron"
private const val STYLE_DARK = "https://tiles.openfreemap.org/styles/dark"

data class RouteSegment(val mode: TransitMode, val points: List<LatLng>)

data class MapBounds(val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double, val zoom: Double) {
    val center get() = LatLng((minLat + maxLat) / 2, (minLon + maxLon) / 2)
}

private fun hexOf(argb: Long) = String.format("#%06X", 0xFFFFFF and argb.toInt())
private fun hex(mode: TransitMode) = hexOf(mode.color)

@SuppressLint("MissingPermission")
@Composable
fun OsmMap(
    modifier: Modifier = Modifier,
    stops: List<Stop> = emptyList(),
    vehicles: List<Vehicle> = emptyList(),
    route: List<RouteSegment> = emptyList(),
    initialCenter: LatLng = LatLng(59.3326, 18.0649),
    initialZoom: Double = 14.0,
    /** Change the value to move the camera there. */
    focus: LatLng? = null,
    showMyLocation: Boolean = false,
    /** Extra points the camera should frame together with the route (e.g. your approaching train). */
    frameAlso: List<LatLng> = emptyList(),
    /** The one vehicle being tracked: drawn larger, moved smoothly between updates. */
    tracked: Vehicle? = null,
    /** Keep the camera on [tracked]. */
    follow: Boolean = false,
    onStopClick: (Stop) -> Unit = {},
    onVehicleClick: (Vehicle) -> Unit = {},
    onCameraIdle: (MapBounds) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dark = isSystemInDarkTheme()
    val mapView = remember { MapView(context) }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }

    val currentStops by rememberUpdatedState(stops)
    val currentVehicles by rememberUpdatedState(vehicles)
    val stopClick by rememberUpdatedState(onStopClick)
    val vehicleClick by rememberUpdatedState(onVehicleClick)
    val idle by rememberUpdatedState(onCameraIdle)

    // MapView needs the lifecycle forwarded, and must be torn down when it leaves the screen
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> {}
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            // Forget the style first: updates still queued for this frame must not touch a dead map
            style = null; map = null
            mapView.onPause(); mapView.onStop(); mapView.onDestroy()
        }
    }

    AndroidView(modifier = modifier, factory = {
        mapView.apply {
            onCreate(null)
            getMapAsync { m ->
                m.cameraPosition = CameraPosition.Builder().target(initialCenter).zoom(initialZoom).build()
                m.uiSettings.isAttributionEnabled = true   // © OpenStreetMap contributors, OpenFreeMap
                m.uiSettings.isLogoEnabled = false
                style = null
                m.setStyle(if (dark) STYLE_DARK else STYLE_LIGHT) { s ->
                    addLayers(s)
                    style = s
                }
                m.addOnMapClickListener { point ->
                    val screen = m.projection.toScreenLocation(point)
                    val v = m.queryRenderedFeatures(screen, "vehicles-layer").firstOrNull()
                        ?.getStringProperty("id")?.let { id -> currentVehicles.find { it.id == id } }
                    if (v != null) { vehicleClick(v); return@addOnMapClickListener true }
                    val s = m.queryRenderedFeatures(screen, "stops-layer").firstOrNull()
                        ?.getStringProperty("key")?.let { k -> currentStops.find { it.key() == k } }
                    if (s != null) { stopClick(s); true } else false
                }
                m.addOnCameraIdleListener {
                    val b = m.projection.visibleRegion.latLngBounds
                    idle(MapBounds(b.latitudeSouth, b.longitudeWest, b.latitudeNorth, b.longitudeEast, m.cameraPosition.zoom))
                }
                map = m
            }
        }
    })

    LaunchedEffect(style, stops) { style?.let { setStops(it, stops) } }
    LaunchedEffect(style, vehicles) { style?.let { setVehicles(it, vehicles) } }

    // Tracked vehicle: glide from the last drawn position to the new one instead of jumping
    var drawn by remember { mutableStateOf<LatLng?>(null) }
    LaunchedEffect(style, tracked) {
        val s = style ?: return@LaunchedEffect
        val v = tracked ?: run { setTracked(s, null, null); drawn = null; return@LaunchedEffect }
        val to = LatLng(v.lat, v.lon)
        val from = drawn
        if (from == null || from.distanceTo(to) > 3000) {
            setTracked(s, to, v); drawn = to
        } else {
            val steps = 20
            for (i in 1..steps) {
                val f = i / steps.toDouble()
                val p = LatLng(from.latitude + (to.latitude - from.latitude) * f, from.longitude + (to.longitude - from.longitude) * f)
                setTracked(s, p, v); drawn = p
                kotlinx.coroutines.delay(40)   // ~0.8 s glide
            }
        }
        if (follow) map?.animateCamera(CameraUpdateFactory.newLatLng(to), 800)
    }
    LaunchedEffect(map, follow) {
        val m = map ?: return@LaunchedEffect
        val v = tracked ?: return@LaunchedEffect
        if (follow) m.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(v.lat, v.lon), maxOf(m.cameraPosition.zoom, 14.0)), 800)
    }
    // Re-frame when the route changes or when an extra point first appears, not on every move
    LaunchedEffect(style, route, frameAlso.isNotEmpty()) {
        val s = style ?: return@LaunchedEffect
        setRoute(s, route)
        val pts = route.flatMap { it.points } + frameAlso
        if (pts.size >= 2) map?.animateCamera(
            CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().includes(pts).build(), 90)
        )
    }
    LaunchedEffect(map, focus) {
        val m = map ?: return@LaunchedEffect
        focus?.let { m.animateCamera(CameraUpdateFactory.newLatLngZoom(it, maxOf(m.cameraPosition.zoom, 14.5))) }
    }
    LaunchedEffect(style, showMyLocation) {
        val s = style ?: return@LaunchedEffect
        val m = map ?: return@LaunchedEffect
        if (showMyLocation && s.isFullyLoaded && LocationRepository(context).hasPermission()) {
            // Default location engine = platform LocationManager, so this works without Play Services
            m.locationComponent.activateLocationComponent(
                LocationComponentActivationOptions.builder(context, s).useDefaultLocationEngine(true).build()
            )
            m.locationComponent.isLocationComponentEnabled = true
            m.locationComponent.renderMode = RenderMode.COMPASS
        }
    }
}

/**
 * A GeoJSON source of this style, or null once the style is gone (map left the screen, or a new
 * style replaced it). MapLibre throws instead of returning null in that case, and the throw
 * happens on the main thread, so it would take the whole app down.
 */
private fun Style.source(id: String): GeoJsonSource? =
    if (!isFullyLoaded) null else try { getSourceAs<GeoJsonSource>(id) } catch (_: IllegalStateException) { null }

private fun addLayers(s: Style) {
    s.addSource(GeoJsonSource("route"))
    s.addSource(GeoJsonSource("stops"))
    s.addSource(GeoJsonSource("vehicles"))
    s.addLayer(LineLayer("route-ride", "route").withProperties(
        PropertyFactory.lineWidth(5f), PropertyFactory.lineColor(Expression.toColor(Expression.get("color"))),
        PropertyFactory.lineCap("round"), PropertyFactory.lineJoin("round"),
    ).withFilter(Expression.eq(Expression.get("walk"), Expression.literal(false))))
    s.addLayer(LineLayer("route-walk", "route").withProperties(
        PropertyFactory.lineWidth(3f), PropertyFactory.lineColor("#757575"),
        PropertyFactory.lineDasharray(arrayOf(1.5f, 1.5f)),
    ).withFilter(Expression.eq(Expression.get("walk"), Expression.literal(true))))
    s.addLayer(CircleLayer("stops-layer", "stops").withProperties(
        PropertyFactory.circleRadius(6.5f),
        PropertyFactory.circleColor(Expression.toColor(Expression.get("color"))),
        PropertyFactory.circleStrokeColor("#FFFFFF"),
        PropertyFactory.circleStrokeWidth(2f),
    ))
    s.addLayer(CircleLayer("vehicles-layer", "vehicles").withProperties(
        PropertyFactory.circleRadius(10f),
        PropertyFactory.circleColor(Expression.toColor(Expression.get("color"))),
        PropertyFactory.circleStrokeColor("#FFFFFF"),
        PropertyFactory.circleStrokeWidth(1.5f),
        PropertyFactory.circleOpacity(0.92f),
    ))
    s.addSource(GeoJsonSource("tracked"))
    s.addLayer(CircleLayer("tracked-halo", "tracked").withProperties(
        PropertyFactory.circleRadius(22f),
        PropertyFactory.circleColor(Expression.toColor(Expression.get("color"))),
        PropertyFactory.circleOpacity(0.25f),
    ))
    s.addLayer(CircleLayer("tracked-dot", "tracked").withProperties(
        PropertyFactory.circleRadius(13f),
        PropertyFactory.circleColor(Expression.toColor(Expression.get("color"))),
        PropertyFactory.circleStrokeColor("#FFFFFF"),
        PropertyFactory.circleStrokeWidth(3f),
    ))
    s.addLayer(SymbolLayer("tracked-label", "tracked").withProperties(
        PropertyFactory.textField(Expression.get("line")),
        PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
        PropertyFactory.textSize(11f),
        PropertyFactory.textColor("#FFFFFF"),
        PropertyFactory.textAllowOverlap(true),
        PropertyFactory.textIgnorePlacement(true),
    ))
    s.addLayer(SymbolLayer("vehicles-label", "vehicles").withProperties(
        PropertyFactory.textField(Expression.get("line")),
        PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
        PropertyFactory.textSize(9.5f),
        PropertyFactory.textColor("#FFFFFF"),
        PropertyFactory.textAllowOverlap(true),
        PropertyFactory.textIgnorePlacement(true),
    ))
}

private fun primaryMode(st: Stop): TransitMode =
    TransitMode.entries.firstOrNull { it in st.modeSet } ?: TransitMode.BUS

private fun setStops(s: Style, stops: List<Stop>) {
    val f = stops.map {
        Feature.fromGeometry(Point.fromLngLat(it.lon, it.lat)).apply {
            addStringProperty("key", it.key())
            addStringProperty("color", hex(primaryMode(it)))
        }
    }
    s.source("stops")?.setGeoJson(FeatureCollection.fromFeatures(f))
}

private fun setVehicles(s: Style, vehicles: List<Vehicle>) {
    val f = vehicles.map {
        Feature.fromGeometry(Point.fromLngLat(it.lon, it.lat)).apply {
            addStringProperty("id", it.id)
            addStringProperty("line", it.line.take(4))
            addStringProperty("color", hexOf(lineColor(it.line, TransitMode.of(it.mode))))
        }
    }
    s.source("vehicles")?.setGeoJson(FeatureCollection.fromFeatures(f))
}

private fun setTracked(s: Style, at: LatLng?, v: Vehicle?) {
    val src = s.source("tracked") ?: return
    if (at == null || v == null) {
        src.setGeoJson(FeatureCollection.fromFeatures(emptyList())); return
    }
    val f = Feature.fromGeometry(Point.fromLngLat(at.longitude, at.latitude)).apply {
        addStringProperty("line", v.line.take(4))
        addStringProperty("color", hexOf(lineColor(v.line, TransitMode.of(v.mode))))
    }
    src.setGeoJson(FeatureCollection.fromFeatures(listOf(f)))
}

private fun setRoute(s: Style, route: List<RouteSegment>) {
    val f = route.filter { it.points.size >= 2 }.map { seg ->
        Feature.fromGeometry(LineString.fromLngLats(seg.points.map { Point.fromLngLat(it.longitude, it.latitude) })).apply {
            addBooleanProperty("walk", seg.mode == TransitMode.WALK)
            addStringProperty("color", hex(seg.mode))
        }
    }
    s.source("route")?.setGeoJson(FeatureCollection.fromFeatures(f))
}

/**
 * Live vehicles inside [bounds], optionally only on [lines], refreshed every 10 s while the
 * screen is visible (stops when the app is in the background).
 */
@Composable
fun rememberLiveVehicles(bounds: MapBounds?, lines: Set<String>?): List<Vehicle> {
    val c = LocalContext.current.applicationContext.let { (it as se.martin.hinna.App).container }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var list by remember { mutableStateOf(emptyList<Vehicle>()) }
    LaunchedEffect(bounds, lines) {
        val b = bounds ?: return@LaunchedEffect
        if (b.maxLat - b.minLat > 1.4 || b.maxLon - b.minLon > 2.8) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                runCatching { c.backend.vehicles(b.minLat, b.minLon, b.maxLat, b.maxLon) }
                    .onSuccess { v -> list = if (lines == null) v else v.filter { it.line in lines } }
                kotlinx.coroutines.delay(10_000)
            }
        }
    }
    return list
}

/** A box around some points, padded by [padDeg]. */
fun boundsAround(points: List<LatLng>, padDeg: Double = 0.01): MapBounds? {
    if (points.isEmpty()) return null
    return MapBounds(points.minOf { it.latitude } - padDeg, points.minOf { it.longitude } - padDeg * 2,
        points.maxOf { it.latitude } + padDeg, points.maxOf { it.longitude } + padDeg * 2, 14.0)
}
