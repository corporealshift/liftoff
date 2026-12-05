package com.liftoff.app.ui.landed

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Point
import android.view.ViewOutlineProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.liftoff.app.ui.theme.Cream
import com.liftoff.app.ui.theme.Ink
import com.liftoff.app.ui.theme.LiftoffType
import com.liftoff.app.ui.theme.Muted
import com.liftoff.app.ui.theme.Teal
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import java.io.File

/**
 * Slow to fast as red, yellow, green, the owner's choice. Red and green share a lightness here, so the
 * legend and the splits table, not hue alone, carry the numbers.
 */
private val HeatRamp = listOf(
    Color(0xFFC0392B),
    Color(0xFFE67E22),
    Color(0xFFF1C40F),
    Color(0xFF8BC34A),
    Color(0xFF1E8449),
)

/** 0 at the slowest pace of the band, 1 at the fastest. */
private fun heatColor(pace: Double, route: RouteMap): Int {
    val t = ((route.slowestPace - pace) / (route.slowestPace - route.fastestPace)).coerceIn(0.0, 1.0)
    val x = t * (HeatRamp.size - 1)
    val i = x.toInt().coerceAtMost(HeatRamp.size - 2)
    val f = (x - i).toFloat()
    val a = HeatRamp[i]
    val b = HeatRamp[i + 1]
    return Color(
        red = a.red + (b.red - a.red) * f,
        green = a.green + (b.green - a.green) * f,
        blue = a.blue + (b.blue - a.blue) * f,
    ).toArgb()
}

/** The route map card body: the map, then the legend. */
@Composable
fun RouteMapView(route: RouteMap) {
    Column {
        AndroidView(
            factory = { context -> routeMapView(context, route) },
            onRelease = { it.onDetach() },
            // osmdroid draws tiles past its own bounds; inside a scrolling page they land on the cards around it.
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .clipToBounds(),
        )
        PaceLegend(route)
    }
}

@Composable
private fun PaceLegend(route: RouteMap) {
    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .border(1.dp, Ink)
                .background(Brush.horizontalGradient(HeatRamp)),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = "Slower · ${route.slowestLabel}", style = LiftoffType.note().copy(color = Muted))
            Text(text = "Faster · ${route.fastestLabel}", style = LiftoffType.note().copy(color = Muted))
        }
    }
}

@SuppressLint("ClickableViewAccessibility")
private fun routeMapView(context: android.content.Context, route: RouteMap): MapView {
    Configuration.getInstance().apply {
        // OSM's tile policy asks for an identifying user agent; tiles cache in the app's own cache dir.
        userAgentValue = context.packageName
        osmdroidBasePath = File(context.cacheDir, "osmdroid")
        osmdroidTileCache = File(context.cacheDir, "osmdroid/tiles")
    }
    val density = context.resources.displayMetrics.density
    val geo = route.points.map { GeoPoint(it.latitude, it.longitude) }
    return MapView(context).apply {
        setTileSource(TileSourceFactory.MAPNIK)
        isTilesScaledToDpi = true
        setMultiTouchControls(true)
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        // A gray base map, so the only color on it is the pace.
        overlayManager.tilesOverlay.setColorFilter(
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        )
        overlays.add(PaceRouteOverlay(route, geo, density))
        outlineProvider = ViewOutlineProvider.BOUNDS
        clipToOutline = true
        // One copy of the world, and only the run's neighborhood to pan and zoom around in.
        isHorizontalMapRepetitionEnabled = false
        isVerticalMapRepetitionEnabled = false
        val box = BoundingBox.fromGeoPointsSafe(geo)
        val padLat = maxOf(box.latitudeSpan, 0.005)
        val padLon = maxOf(box.longitudeSpan, 0.005)
        setScrollableAreaLimitDouble(
            BoundingBox(box.latNorth + padLat, box.lonEast + padLon, box.latSouth - padLat, box.lonWest - padLon)
        )
        minZoomLevel = 11.0
        maxZoomLevel = 19.0
        // Panning the map must not scroll the page around it.
        setOnTouchListener { v, _ ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            false
        }
        addOnFirstLayoutListener { _, _, _, _, _ ->
            zoomToBoundingBox(box, false, (28 * density).toInt())
        }
        onResume()
    }
}

/** The route as one stroke per record pair, colored by pace over a dark casing, then the markers. */
private class PaceRouteOverlay(
    private val route: RouteMap,
    private val geo: List<GeoPoint>,
    private val density: Float,
) : Overlay() {
    private val colors = route.points.zipWithNext { a, b -> heatColor((a.pace + b.pace) / 2, route) }
    private val markers = route.markers.map { GeoPoint(it.latitude, it.longitude) to it.label }

    private val casing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8 * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Ink.copy(alpha = 0.75f).toArgb()
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5 * density
        strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        color = Cream.toArgb()
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Cream.toArgb()
        textSize = 11 * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow || geo.size < 2) return
        val projection = mapView.projection
        val px = geo.map { projection.toPixels(it, Point()) }

        val path = android.graphics.Path().apply {
            moveTo(px[0].x.toFloat(), px[0].y.toFloat())
            for (i in 1 until px.size) lineTo(px[i].x.toFloat(), px[i].y.toFloat())
        }
        canvas.drawPath(path, casing)
        for (i in 0 until px.size - 1) {
            line.color = colors[i]
            canvas.drawLine(px[i].x.toFloat(), px[i].y.toFloat(), px[i + 1].x.toFloat(), px[i + 1].y.toFloat(), line)
        }

        val start = px.first()
        dot.color = Teal.toArgb()
        canvas.drawCircle(start.x.toFloat(), start.y.toFloat(), 6 * density, dot)
        canvas.drawCircle(start.x.toFloat(), start.y.toFloat(), 6 * density, ring)

        for ((point, label) in markers) {
            val p = projection.toPixels(point, Point())
            dot.color = Ink.toArgb()
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), 9 * density, dot)
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), 9 * density, ring)
            canvas.drawText(label, p.x.toFloat(), p.y - (text.ascent() + text.descent()) / 2, text)
        }
    }
}
