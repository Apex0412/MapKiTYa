package com.municipal.routing.worker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Typeface
import androidx.core.content.ContextCompat
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.municipal.routing.R
import com.yandex.mapkit.Animation
import com.yandex.mapkit.MapKitFactory
import com.yandex.mapkit.ScreenPoint
import com.yandex.mapkit.ScreenRect
import com.yandex.mapkit.geometry.BoundingBox
import com.yandex.mapkit.geometry.Geometry
import com.yandex.mapkit.geometry.LinearRing
import com.yandex.mapkit.geometry.Point
import com.yandex.mapkit.geometry.Polygon
import com.yandex.mapkit.geometry.Polyline
import com.yandex.mapkit.geometry.PolylinePosition
import com.yandex.mapkit.layers.ObjectEvent
import com.yandex.mapkit.map.CameraListener
import com.yandex.mapkit.map.CameraPosition
import com.yandex.mapkit.map.CameraUpdateReason
import com.yandex.mapkit.map.IconStyle
import com.yandex.mapkit.map.MapLoadedListener
import com.yandex.mapkit.mapview.MapView
import com.yandex.mapkit.user_location.UserLocationLayer
import com.yandex.mapkit.user_location.UserLocationObjectListener
import com.yandex.mapkit.user_location.UserLocationView
import com.yandex.runtime.image.ImageProvider
import java.lang.ref.WeakReference

/** Renders a task in the map area above the bottom sheet. */
internal class WorkerMap(
    context: Context,
    onMapLoaded: () -> Unit,
    onLocationAvailable: () -> Unit,
    onMapGesture: () -> Unit,
) {
    val view = MapView(context)
    private val map = view.mapWindow.map
    private val collection = map.mapObjects.addCollection()
    private val accent = ContextCompat.getColor(context, R.color.worker_mint)
    private val amber = ContextCompat.getColor(context, R.color.worker_new)
    private val ink = ContextCompat.getColor(context, R.color.worker_mint_ink)
    private val listener = MapLoadedListener { onMapLoaded() }
    private val cameraListener = CameraListener { _, _, reason, _ ->
        if (reason == CameraUpdateReason.GESTURES) {
            allowAutomaticFit = false
            onMapGesture()
        }
    }
    private val userLocationListener = object : UserLocationObjectListener {
        override fun onObjectAdded(view: UserLocationView) = onLocationAvailable()

        override fun onObjectRemoved(view: UserLocationView) = Unit

        override fun onObjectUpdated(view: UserLocationView, event: ObjectEvent) = onLocationAvailable()
    }
    private var userLocation: UserLocationLayer? = null
    private val startMark by lazy {
        val image = BitmapFactory.decodeResource(context.resources, R.drawable.worker_start_pin)
        marker(context.getString(R.string.worker_map_start), accent, image)
    }
    private val finishMark by lazy { marker(context.getString(R.string.worker_map_finish), amber) }
    private var visibleFeatures: List<JsonObject> = emptyList()
    private var visibleLeg: String? = null
    private var points: List<Point> = emptyList()
    private var allowAutomaticFit = true

    init {
        map.isNightModeEnabled = true
        map.setMapLoadedListener(WeakReference(listener))
        map.addCameraListener(WeakReference(cameraListener))
        map.move(CameraPosition(Point(54.92, 37.42), 11f, 0f, 0f))
    }

    fun start() {
        MapKitFactory.getInstance().onStart()
        view.onStart()
    }

    fun stop() {
        setUserLocationVisible(false)
        view.onStop()
        MapKitFactory.getInstance().onStop()
    }

    fun setUserLocationVisible(visible: Boolean) {
        if (!visible && userLocation == null) return
        val layer = userLocation ?: MapKitFactory.getInstance().createUserLocationLayer(view.mapWindow).apply {
            setAutoZoomEnabled(false)
            setHeadingModeActive(false)
            resetAnchor()
            setObjectListener(WeakReference(userLocationListener))
        }.also { userLocation = it }
        if (layer.isVisible != visible) layer.isVisible = visible
    }

    fun currentUserPosition(): Point? =
        userLocation?.takeIf { it.isVisible }?.cameraPosition()?.target

    fun centerOnUserLocation(precise: Boolean): Boolean {
        val position = currentUserPosition() ?: return false
        allowAutomaticFit = false
        val camera = map.cameraPosition
        val zoom = if (precise) maxOf(camera.zoom, 16f) else 13.5f
        map.move(CameraPosition(position, zoom, camera.azimuth, camera.tilt), Animation(Animation.Type.SMOOTH, 0.3f), null)
        return true
    }

    fun render(features: List<JsonObject>, leg: String? = null): Boolean {
        if (features == visibleFeatures && leg == visibleLeg) return points.isNotEmpty()
        visibleFeatures = features
        visibleLeg = leg
        collection.clear()
        val positions = mutableListOf<Point>()
        for (feature in features) {
            val geometry = feature.get("geometry")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val coords = geometry.get("coordinates")?.arrayOrNull() ?: continue
            val transfer = feature.getAsJsonObject("properties")?.get("kind")?.asString == "transfer"
            when (geometry.get("type")?.asString) {
                "LineString" -> drawLine(coords, positions, leg, transfer)
                "MultiLineString" -> coords.forEach {
                    it.arrayOrNull()?.let { line -> drawLine(line, positions, leg, transfer) }
                }
                "Polygon" -> drawPolygon(coords, positions)
                "MultiPolygon" -> coords.forEach { it.arrayOrNull()?.let { polygon -> drawPolygon(polygon, positions) } }
            }
        }
        points = positions
        if (leg != null && positions.isNotEmpty()) drawEndpoints(positions)
        view.post { if (allowAutomaticFit) fitGeometry() }
        return points.isNotEmpty()
    }

    fun fit() {
        allowAutomaticFit = true
        fitGeometry()
    }

    private fun fitGeometry() {
        if (points.isEmpty() || view.width <= 1 || view.height <= 1) return
        val south = points.minOf { it.latitude }
        val north = points.maxOf { it.latitude }
        val west = points.minOf { it.longitude }
        val east = points.maxOf { it.longitude }
        val square = BoundingBox(Point(south, west), Point(north, east))
        val inset = minOf(view.width, view.height) * 0.13f
        val padded = ScreenRect(ScreenPoint(inset, inset), ScreenPoint(view.width - inset, view.height - inset))
        val camera = map.cameraPosition(Geometry.fromBoundingBox(square), padded)
        map.move(CameraPosition(camera.target, minOf(camera.zoom, 17f), 0f, 0f))
    }

    private fun drawLine(coordinates: JsonArray, positions: MutableList<Point>, leg: String?, transfer: Boolean) {
        val line = coordinates.mapNotNull(::position)
        if (line.size < 2) return
        positions.addAll(line)
        val color = if (leg == "return") amber else accent
        collection.addPolyline(Polyline(line)).apply {
            setStrokeColor(color)
            strokeWidth = if (leg != null && transfer) 4f else 6f
            outlineWidth = 2f
            outlineColor = ink
            zIndex = 2f
            if (leg != null && transfer) {
                setDashLength(9f)
                setGapLength(6f)
            }
            if (leg != null) {
                val segment = (0 until line.lastIndex).maxByOrNull { index ->
                    val a = line[index]
                    val b = line[index + 1]
                    val dy = b.latitude - a.latitude
                    val dx = b.longitude - a.longitude
                    dx * dx + dy * dy
                } ?: return@apply
                addArrow(PolylinePosition(segment, 0.55), 17f, color).setOutlineColor(ink)
            }
        }
    }

    private fun drawEndpoints(positions: List<Point>) {
        val anchor = IconStyle().setAnchor(PointF(0.5f, 1f))
        val start = positions.first()
        val finish = positions.last()
        collection.addPlacemark().apply {
            geometry = start
            setIcon(startMark, anchor)
            zIndex = 4f
        }
        if (start.latitude != finish.latitude || start.longitude != finish.longitude) {
            collection.addPlacemark().apply {
                geometry = finish
                setIcon(finishMark, anchor)
                zIndex = 4f
            }
        }
    }

    private fun marker(label: String, color: Int, symbol: Bitmap? = null): ImageProvider {
        val density = view.resources.displayMetrics.density
        val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = density * 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val imageSize = if (symbol == null) 0 else (17f * density).toInt()
        val graphicWidth = imageSize + if (symbol == null) 0f else 4f * density
        val width = (brush.measureText(label) + graphicWidth + 22f * density).toInt()
        val height = (31f * density).toInt()
        val bodyHeight = 25f * density
        val middle = width / 2f
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        brush.color = color
        canvas.drawRoundRect(0f, 0f, width.toFloat(), bodyHeight, 10f * density, 10f * density, brush)
        canvas.drawPath(Path().apply {
            moveTo(middle - 5f * density, bodyHeight - density)
            lineTo(middle, height.toFloat())
            lineTo(middle + 5f * density, bodyHeight - density)
            close()
        }, brush)
        if (symbol != null) {
            val scaled = Bitmap.createScaledBitmap(symbol, imageSize, imageSize, true)
            canvas.drawBitmap(scaled, 8f * density, (bodyHeight - imageSize) / 2f, brush)
        }
        brush.color = ink
        brush.textAlign = Paint.Align.CENTER
        canvas.drawText(label, middle + graphicWidth / 2f, (bodyHeight - brush.ascent() - brush.descent()) / 2f, brush)
        return ImageProvider.fromBitmap(bitmap)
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
