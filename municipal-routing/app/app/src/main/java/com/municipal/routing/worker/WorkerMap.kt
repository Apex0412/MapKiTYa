package com.municipal.routing.worker

import android.content.Context
import androidx.core.content.ContextCompat
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.municipal.routing.R
import com.yandex.mapkit.MapKitFactory
import com.yandex.mapkit.ScreenPoint
import com.yandex.mapkit.ScreenRect
import com.yandex.mapkit.geometry.BoundingBox
import com.yandex.mapkit.geometry.LinearRing
import com.yandex.mapkit.geometry.Point
import com.yandex.mapkit.geometry.Polygon
import com.yandex.mapkit.geometry.Polyline
import com.yandex.mapkit.map.CameraPosition
import com.yandex.mapkit.map.MapLoadedListener
import com.yandex.mapkit.mapview.MapView

/** Renders a task in the map area above the bottom sheet. */
internal class WorkerMap(context: Context, onMapLoaded: () -> Unit) {
    val view = MapView(context)
    private val map = view.mapWindow.map
    private val collection = map.mapObjects.addCollection()
    private val accent = ContextCompat.getColor(context, R.color.worker_mint)
    private val listener = MapLoadedListener { onMapLoaded() }
    private var visibleFeatures: List<JsonObject> = emptyList()
    private var points: List<Point> = emptyList()

    init {
        map.isNightModeEnabled = true
        map.setMapLoadedListener(listener)
        map.move(CameraPosition(Point(54.92, 37.42), 11f, 0f, 0f))
    }

    fun start() {
        MapKitFactory.getInstance().onStart()
        view.onStart()
    }

    fun stop() {
        view.onStop()
        MapKitFactory.getInstance().onStop()
    }

    fun render(features: List<JsonObject>): Boolean {
        if (features == visibleFeatures) return points.isNotEmpty()
        visibleFeatures = features
        collection.clear()
        val positions = mutableListOf<Point>()
        for (feature in features) {
            val geometry = feature.get("geometry")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val coords = geometry.get("coordinates")?.arrayOrNull() ?: continue
            when (geometry.get("type")?.asString) {
                "LineString" -> drawLine(coords, positions)
                "MultiLineString" -> coords.forEach { it.arrayOrNull()?.let { line -> drawLine(line, positions) } }
                "Polygon" -> drawPolygon(coords, positions)
                "MultiPolygon" -> coords.forEach { it.arrayOrNull()?.let { polygon -> drawPolygon(polygon, positions) } }
            }
        }
        points = positions
        view.post { fit() }
        return points.isNotEmpty()
    }

    fun fit() {
        if (points.isEmpty() || view.width <= 1 || view.height <= 1) return
        val south = points.minOf { it.latitude }
        val north = points.maxOf { it.latitude }
        val west = points.minOf { it.longitude }
        val east = points.maxOf { it.longitude }
        val square = BoundingBox(Point(south, west), Point(north, east))
        val inset = minOf(view.width, view.height) * 0.13f
        val padded = ScreenRect(ScreenPoint(inset, inset), ScreenPoint(view.width - inset, view.height - inset))
        val camera = map.cameraPosition(square, padded)
        map.move(CameraPosition(camera.target, minOf(camera.zoom, 17f), 0f, 0f))
    }

    private fun drawLine(coordinates: JsonArray, positions: MutableList<Point>) {
        val line = coordinates.mapNotNull(::position)
        if (line.size < 2) return
        positions.addAll(line)
        collection.addPolyline(Polyline(line)).apply {
            setStrokeColor(accent)
            strokeWidth = 5f
            outlineWidth = 2f
            outlineColor = 0xFF112C28.toInt()
            zIndex = 2f
        }
    }

    private fun drawPolygon(coordinates: JsonArray, positions: MutableList<Point>) {
        val rings = coordinates.mapNotNull { it.arrayOrNull() }.map { it.mapNotNull(::position) }
        val outer = rings.firstOrNull()?.takeIf { it.size >= 4 } ?: return
        positions.addAll(outer)
        val holes = rings.drop(1).filter { it.size >= 4 }.map(::LinearRing)
        collection.addPolygon(Polygon(LinearRing(outer), holes)).apply {
            strokeColor = accent
            fillColor = (accent and 0x00FFFFFF) or 0x38000000
            strokeWidth = 2f
            zIndex = 1f
        }
    }

    private fun position(value: JsonElement): Point? {
        val pair = value.arrayOrNull()?.takeIf { it.size() >= 2 } ?: return null
        val longitude = runCatching { pair[0].asDouble }.getOrNull() ?: return null
        val latitude = runCatching { pair[1].asDouble }.getOrNull() ?: return null
        if (longitude !in -180.0..180.0 || latitude !in -90.0..90.0) return null
        return Point(latitude, longitude)
    }

    private fun JsonElement.arrayOrNull(): JsonArray? = if (isJsonArray) asJsonArray else null
}
