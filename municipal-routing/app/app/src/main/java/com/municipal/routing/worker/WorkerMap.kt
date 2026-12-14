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
    private val workTeal = ContextCompat.getColor(context, R.color.worker_home_map_work)
    private val unmatchedAmber = ContextCompat.getColor(context, R.color.worker_home_map_unmatched)
    private val ink = ContextCompat.getColor(context, R.color.worker_home_ink)
    private val lineOutline = ContextCompat.getColor(context, R.color.worker_home_surface)
    private val approachBlue = ContextCompat.getColor(context, R.color.worker_home_map_approach)
    private val transferGray = ContextCompat.getColor(context, R.color.worker_home_map_transfer)
    private val assignmentBlue = ContextCompat.getColor(context, R.color.worker_home_map_assignment)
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
        marker(context.getString(R.string.worker_map_start), ContextCompat.getColor(context, R.color.worker_home_teal_soft), image)
    }
    private val finishMark by lazy {
        marker(context.getString(R.string.worker_map_finish), ContextCompat.getColor(context, R.color.worker_home_blue_soft))
    }
    private var visibleFeatures: List<JsonObject> = emptyList()
    private var visibleLeg: String? = null
    private var points: List<Point> = emptyList()
    private var allowAutomaticFit = true

    init {
        map.isNightModeEnabled = false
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
        val workPositions = mutableListOf<Point>()
        for (feature in features) {
            val geometry = feature.get("geometry")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val coords = geometry.get("coordinates")?.arrayOrNull() ?: continue
            val kind = kindOf(feature)
            when (geometry.get("type")?.asString) {
                "LineString" -> addLinePoints(drawLine(coords, leg, kind), positions, workPositions, kind)
                "MultiLineString" -> coords.forEach {
                    it.arrayOrNull()?.let { line -> addLinePoints(drawLine(line, leg, kind), positions, workPositions, kind) }
                }
                "Polygon" -> drawPolygon(coords, positions, kind)
                "MultiPolygon" -> coords.forEach { it.arrayOrNull()?.let { polygon -> drawPolygon(polygon, positions, kind) } }
            }
        }
        points = positions
        if (leg != null && workPositions.isNotEmpty()) drawEndpoints(workPositions)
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

    private fun addLinePoints(
        line: List<Point>,
        visible: MutableList<Point>,
        work: MutableList<Point>,
        kind: SegmentKind,
    ) {
        visible.addAll(line)
        if (kind == SegmentKind.WORK || kind == SegmentKind.WORK_UNMATCHED) work.addAll(line)
    }

    private fun kindOf(feature: JsonObject): SegmentKind {
        val properties = feature.get("properties")?.takeIf(JsonElement::isJsonObject)?.asJsonObject
        val type = (properties?.get("kind") ?: properties?.get("type"))?.takeIf(JsonElement::isJsonPrimitive)?.asString
        return when (type) {
            "approach" -> SegmentKind.APPROACH
            "assignment" -> SegmentKind.ASSIGNMENT
            "transfer" -> SegmentKind.TRANSFER
            "work_unmatched" -> SegmentKind.WORK_UNMATCHED
            else -> SegmentKind.WORK
        }
    }

    private fun drawLine(coordinates: JsonArray, leg: String?, kind: SegmentKind): List<Point> {
        val line = coordinates.mapNotNull(::position)
        if (line.size < 2) return emptyList()
        val color = when (kind) {
            SegmentKind.APPROACH -> approachBlue
            SegmentKind.TRANSFER -> transferGray
            SegmentKind.WORK_UNMATCHED -> unmatchedAmber
            SegmentKind.ASSIGNMENT -> assignmentBlue
            SegmentKind.WORK -> workTeal
        }
        collection.addPolyline(Polyline(line)).apply {
            setStrokeColor(color)
            strokeWidth = when (kind) {
                SegmentKind.APPROACH -> 5f
                SegmentKind.TRANSFER -> 4f
                SegmentKind.WORK_UNMATCHED -> 5.5f
                SegmentKind.ASSIGNMENT -> 2.75f
                SegmentKind.WORK -> 6f
            }
            outlineWidth = if (kind == SegmentKind.ASSIGNMENT) 0f else 2f
            outlineColor = lineOutline
            zIndex = if (kind == SegmentKind.ASSIGNMENT) 0f else if (kind == SegmentKind.WORK) 3f else 2f
            when (kind) {
                SegmentKind.APPROACH -> {
                    setDashLength(14f)
                    setGapLength(8f)
                }
                SegmentKind.TRANSFER -> {
                    setDashLength(8f)
                    setGapLength(7f)
                }
                SegmentKind.WORK_UNMATCHED -> {
                    setDashLength(3f)
                    setGapLength(7f)
                }
                else -> Unit
            }
            if (leg != null && kind != SegmentKind.ASSIGNMENT && kind != SegmentKind.WORK_UNMATCHED) {
                val segment = (0 until line.lastIndex).maxByOrNull { index ->
                    val a = line[index]
                    val b = line[index + 1]
                    val dy = b.latitude - a.latitude
                    val dx = b.longitude - a.longitude
                    dx * dx + dy * dy
                } ?: return@apply
                addArrow(PolylinePosition(segment, 0.55), 17f, color).setOutlineColor(lineOutline)
            }
        }
        return line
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

    private fun drawPolygon(coordinates: JsonArray, positions: MutableList<Point>, kind: SegmentKind) {
        val rings = coordinates.mapNotNull { it.arrayOrNull() }.map { it.mapNotNull(::position) }
        val outer = rings.firstOrNull()?.takeIf { it.size >= 4 } ?: return
        positions.addAll(outer)
        val holes = rings.drop(1).filter { it.size >= 4 }.map(::LinearRing)
        collection.addPolygon(Polygon(LinearRing(outer), holes)).apply {
            strokeColor = if (kind == SegmentKind.ASSIGNMENT) assignmentBlue else workTeal
            fillColor = (workTeal and 0x00FFFFFF) or (if (kind == SegmentKind.ASSIGNMENT) 0x25000000 else 0x38000000)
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

    private enum class SegmentKind { APPROACH, TRANSFER, WORK_UNMATCHED, ASSIGNMENT, WORK }
}
