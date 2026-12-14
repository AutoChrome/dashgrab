package app.dashgrab.ui

import android.graphics.Color
import android.graphics.PointF
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.dashgrab.Route
import app.dashgrab.TrackPoint
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.hypot

/** Never zoom in further than street level when fitting a route. */
private const val MAX_FIT_ZOOM = 16.0

/** Seconds of driving per coloured piece of the route. */
private const val PIECE = 5

/** Free OpenStreetMap-based map style, no account or key needed. */
private const val STYLE = "https://tiles.openfreemap.org/styles/liberty"

private val SLOW = Color.parseColor("#3B82F6")
private val TOWN = Color.parseColor("#22C55E")
private val FAST = Color.parseColor("#F2B33D")
private val MOTORWAY = Color.parseColor("#EF4444")

/** The legend's speed bands, in mph, matching the line colours. */
val SPEED_BANDS = listOf(0 to SLOW, 30 to TOWN, 50 to FAST, 70 to MOTORWAY)

/**
 * A drive's route on an OpenStreetMap map, coloured by speed. Tapping near
 * the route calls [onPick] with the nearest point.
 */
@Composable
fun RouteMap(route: Route, modifier: Modifier = Modifier, onPick: (TrackPoint) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val pick = rememberUpdatedState(onPick)
    val mapView = remember { MapView(context).apply { onCreate(null) } }

    DisposableEffect(lifecycle, mapView) {
        var started = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> { mapView.onStart(); started = true }
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> { mapView.onStop(); started = false }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (started) {
                mapView.onPause()
                mapView.onStop()
            }
            mapView.onDestroy()
        }
    }

    LaunchedEffect(route) {
        mapView.getMapAsync { map ->
            map.uiSettings.isRotateGesturesEnabled = false
            map.uiSettings.isTiltGesturesEnabled = false
            map.setStyle(Style.Builder().fromUri(STYLE)) { style ->
                val pts = route.points
                if (pts.isEmpty()) return@setStyle
                if (route.isParked || pts.size < 2) {
                    // Parked the whole time: just show where.
                    endDot(style, "parked", pts.first(), SLOW)
                    map.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(pts[0].lat, pts[0].lon), MAX_FIT_ZOOM))
                    return@setStyle
                }
                // Simplification drops lines shorter than its tolerance, which at
                // whole-drive zoom is every short piece: so turn it off.
                val exact = GeoJsonOptions().withTolerance(0f)
                // The white outline is one continuous line...
                val whole = LineString.fromLngLats(pts.map { Point.fromLngLat(it.lon, it.lat) })
                style.addSource(GeoJsonSource("route-all", Feature.fromGeometry(whole), exact))
                // ...and the colour comes from 5-second pieces, each taking its average speed.
                val pieces = pts.indices.step(PIECE).mapNotNull { i ->
                    val run = pts.subList(i, minOf(i + PIECE + 1, pts.size))
                    if (run.size < 2) return@mapNotNull null
                    Feature.fromGeometry(LineString.fromLngLats(run.map { Point.fromLngLat(it.lon, it.lat) }))
                        .apply { addNumberProperty("mph", run.map { it.mph }.average()) }
                }
                style.addSource(GeoJsonSource("route", FeatureCollection.fromFeatures(pieces), exact))
                style.addLayer(
                    LineLayer("route-casing", "route-all").withProperties(
                        PropertyFactory.lineColor(Color.WHITE),
                        PropertyFactory.lineWidth(8f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                    )
                )
                style.addLayer(
                    LineLayer("route-line", "route").withProperties(
                        PropertyFactory.lineColor(
                            Expression.interpolate(
                                Expression.linear(), Expression.get("mph"),
                                *SPEED_BANDS.map { (mph, c) -> Expression.stop(mph, Expression.color(c)) }.toTypedArray(),
                            )
                        ),
                        PropertyFactory.lineWidth(5f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                    )
                )
                endDot(style, "start", pts.first(), TOWN)
                endDot(style, "end", pts.last(), MOTORWAY)

                val bounds = LatLngBounds.Builder().includes(pts.map { LatLng(it.lat, it.lon) }).build()
                map.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, 80))
                // A very short route would otherwise zoom in past street level.
                if (map.cameraPosition.zoom > MAX_FIT_ZOOM) map.moveCamera(CameraUpdateFactory.zoomTo(MAX_FIT_ZOOM))

                map.addOnMapClickListener { tap ->
                    val i = route.nearest(tap.latitude, tap.longitude, Double.MAX_VALUE) ?: return@addOnMapClickListener false
                    // Only count taps close to the line on screen (about a fingertip).
                    val a: PointF = map.projection.toScreenLocation(tap)
                    val b: PointF = map.projection.toScreenLocation(LatLng(pts[i].lat, pts[i].lon))
                    val px = hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble())
                    if (px <= 48 * context.resources.displayMetrics.density) {
                        pick.value(pts[i])
                        true
                    } else false
                }
            }
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}

private fun endDot(style: Style, id: String, p: TrackPoint, colour: Int) {
    style.addSource(GeoJsonSource(id, Feature.fromGeometry(Point.fromLngLat(p.lon, p.lat))))
    style.addLayer(
        CircleLayer(id, id).withProperties(
            PropertyFactory.circleRadius(7f),
            PropertyFactory.circleColor(colour),
            PropertyFactory.circleStrokeColor(Color.WHITE),
            PropertyFactory.circleStrokeWidth(2f),
        )
    )
}
