package com.municipal.routing.worker

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.municipal.routing.BuildConfig
import com.yandex.mapkit.RequestPoint
import com.yandex.mapkit.RequestPointType
import com.yandex.mapkit.directions.DirectionsFactory
import com.yandex.mapkit.directions.driving.DrivingOptions
import com.yandex.mapkit.directions.driving.DrivingRoute
import com.yandex.mapkit.directions.driving.DrivingRouterType
import com.yandex.mapkit.directions.driving.DrivingSession
import com.yandex.mapkit.directions.driving.VehicleOptions
import com.yandex.mapkit.geometry.Point
import com.yandex.runtime.Error
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class WorkerRoutePoint(val longitude: Double, val latitude: Double) {
    fun isValid(): Boolean = longitude in -180.0..180.0 && latitude in -90.0..90.0
}

internal data class WorkerRouteSection(
    val points: List<WorkerRoutePoint>,
    val transfer: Boolean,
    val assigned: List<WorkerRoutePoint>? = null,
    val matched: Boolean = true,
    val reversedWork: Boolean = false,
)

/** Canonical outbound route. The return view never makes a routing request. */
internal data class NativeWorkerRoute(
    val sections: List<WorkerRouteSection>,
    val missingTransfers: Int = 0,
) {
    val unmatchedWork: Int get() = sections.count { !it.transfer && !it.matched }
    val isComplete: Boolean get() = sections.isNotEmpty() && missingTransfers == 0 && unmatchedWork == 0

    fun start(returning: Boolean): WorkerRoutePoint? = if (returning) {
        sections.lastOrNull { !it.transfer }?.points?.lastOrNull()
    } else {
        sections.firstOrNull { !it.transfer }?.points?.firstOrNull()
    }

    fun features(returning: Boolean): List<JsonObject> {
        val ordered = if (returning) sections.asReversed() else sections
        return ordered.map { section ->
            val coordinates = JsonArray()
            val points = if (returning) section.points.asReversed() else section.points
            points.forEach { point ->
                coordinates.add(JsonArray().apply {
                    add(point.longitude)
                    add(point.latitude)
                })
            }
            JsonObject().apply {
                addProperty("type", "Feature")
                add("geometry", JsonObject().apply {
                    addProperty("type", "LineString")
                    add("coordinates", coordinates)
                })
                add("properties", JsonObject().apply {
                    addProperty("kind", when {
                        section.transfer -> "transfer"
                        section.matched -> "work"
                        else -> "work_unmatched"
                    })
                    if (section.reversedWork) addProperty("work_reversed", true)
                })
            }
        }
    }

    fun matches(work: List<List<WorkerRoutePoint>>): Boolean {
        if (!isComplete) return false
        var offset = 0
        var previousEnd: WorkerRoutePoint? = null
        for (line in work) {
            val transfer = sections.getOrNull(offset)?.takeIf { it.transfer }
            if (transfer != null) offset++
            val section = sections.getOrNull(offset++) ?: return false
            val expected = if (section.reversedWork) line.asReversed() else line
            if (section.transfer || section.assigned != line || !followsWork(expected, section.points)) return false
            val start = section.points.first()
            if (previousEnd != null && needsTransfer(previousEnd, start)) {
                if (transfer == null || !connected(transfer.points, previousEnd, start)) return false
            } else if (transfer != null) {
                return false
            }
            previousEnd = section.points.last()
        }
        return offset == sections.size
    }
}

internal fun hasWorkerLines(features: List<JsonObject>): Boolean = features.any {
    val type = geometry(it)?.get("type").stringOrNull()
    type == "LineString" || type == "MultiLineString"
}

internal fun workerLines(features: List<JsonObject>): List<List<WorkerRoutePoint>>? {
    return buildList {
        for (feature in features) {
            val geometry = geometry(feature) ?: continue
            when (geometry.get("type").stringOrNull()) {
                "LineString" -> add(line(geometry.get("coordinates")) ?: return null)
                "MultiLineString" -> {
                    val parts = geometry.get("coordinates").arrayOrNull() ?: return null
                    if (parts.size() == 0) return null
                    for (part in parts) add(line(part) ?: return null)
                }
            }
        }
    }
}

private fun geometry(feature: JsonObject): JsonObject? =
    feature.get("geometry")?.takeIf { it.isJsonObject }?.asJsonObject

private fun line(value: JsonElement?): List<WorkerRoutePoint>? {
    val points = value.arrayOrNull()?.map { element ->
        val pair = element.arrayOrNull()?.takeIf { it.size() >= 2 } ?: return null
        val longitude = pair[0].numberOrNull() ?: return null
        val latitude = pair[1].numberOrNull() ?: return null
        WorkerRoutePoint(longitude, latitude).takeIf { it.isValid() } ?: return null
    } ?: return null
    return points.takeIf { it.size >= 2 }
}

private fun JsonElement?.arrayOrNull(): JsonArray? = this?.takeIf { it.isJsonArray }?.asJsonArray

private fun JsonElement?.stringOrNull(): String? =
    this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun JsonElement?.numberOrNull(): Double? =
    this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble

private fun validLine(points: List<WorkerRoutePoint>): Boolean =
    points.size >= 2 && points.all { it.isValid() } && points.any { it != points.first() }

private const val WORK_CORRIDOR_METERS = 18.0
private const val WORK_ENDPOINT_METERS = 15.0
private const val BACKTRACK_METERS = 8.0
private const val ROAD_ENDPOINT_METERS = 65.0
private const val JOIN_METERS = 2.0
private const val MAX_WAYPOINTS = 24
private const val MAX_VALIDATION_VERTICES = 4096
private const val MAX_ASSIGNMENT_REQUESTS = 64
private const val ASSIGNMENT_BUDGET_NS = 90_000_000_000L
private const val METERS_PER_DEGREE = 111_195.0

private data class PlanePoint(val x: Double, val y: Double) {
    fun distanceTo(other: PlanePoint): Double = hypot(x - other.x, y - other.y)
}

private class LocalPlane(private val origin: WorkerRoutePoint) {
    private val longitudeScale = METERS_PER_DEGREE * cos(Math.toRadians(origin.latitude))

    fun at(point: WorkerRoutePoint): PlanePoint = PlanePoint(
        longitudeDelta(point.longitude, origin.longitude) * longitudeScale,
        (point.latitude - origin.latitude) * METERS_PER_DEGREE,
    )
}

private fun longitudeDelta(longitude: Double, from: Double): Double =
    (longitude - from + 540.0) % 360.0 - 180.0

private fun distance(a: WorkerRoutePoint, b: WorkerRoutePoint): Double =
    LocalPlane(a).at(b).distanceTo(PlanePoint(0.0, 0.0))

private fun needsTransfer(start: WorkerRoutePoint, finish: WorkerRoutePoint): Boolean =
    distance(start, finish) > JOIN_METERS

private fun connected(
    points: List<WorkerRoutePoint>,
    start: WorkerRoutePoint,
    finish: WorkerRoutePoint,
    startTolerance: Double = ROAD_ENDPOINT_METERS,
): Boolean = validLine(points) && distance(start, points.first()) <= startTolerance &&
    distance(finish, points.last()) <= ROAD_ENDPOINT_METERS

private class MeasuredLine(val points: List<PlanePoint>) {
    val offsets = DoubleArray(points.size).apply {
        for (index in 1 until size) this[index] = this[index - 1] + points[index - 1].distanceTo(points[index])
    }
    val length: Double get() = offsets.last()

    fun nearForward(point: PlanePoint, minOffset: Double): Double? {
        var nearest: Double? = null
        var bestDistance = WORK_CORRIDOR_METERS
        for (index in 1 until points.size) {
            val edgeLength = offsets[index] - offsets[index - 1]
            if (edgeLength == 0.0 || offsets[index] < minOffset) continue
            val start = points[index - 1]
            val end = points[index]
            val dx = end.x - start.x
            val dy = end.y - start.y
            val firstAllowed = ((minOffset - offsets[index - 1]) / edgeLength).coerceAtLeast(0.0)
            val fraction = (((point.x - start.x) * dx + (point.y - start.y) * dy) / (edgeLength * edgeLength))
                .coerceIn(firstAllowed.coerceAtMost(1.0), 1.0)
            val projected = PlanePoint(start.x + fraction * dx, start.y + fraction * dy)
            val distance = point.distanceTo(projected)
            if (distance <= WORK_CORRIDOR_METERS && (nearest == null || distance < bestDistance)) {
                bestDistance = distance
                nearest = offsets[index - 1] + edgeLength * fraction
            }
        }
        return nearest
    }

    fun sampleNear(other: MeasuredLine): Boolean {
        var furthest = 0.0
        val spacing = maxOf(8.0, length / 2048.0)
        for (index in 1 until points.size) {
            val start = points[index - 1]
            val end = points[index]
            val steps = ceil((offsets[index] - offsets[index - 1]) / spacing).toInt().coerceAtLeast(1)
            for (step in 1..steps) {
                val portion = step.toDouble() / steps
                val sample = PlanePoint(start.x + portion * (end.x - start.x), start.y + portion * (end.y - start.y))
                val offset = other.nearForward(sample, furthest - BACKTRACK_METERS) ?: return false
                furthest = maxOf(furthest, offset)
            }
        }
        return true
    }
}

private enum class WorkFit(val detail: String) {
    MATCHED("matched"), GEOMETRY("no_usable_geometry"), ENDPOINTS("endpoints"), LENGTH("length"), CORRIDOR("corridor_or_order"),
}

private data class WorkCheck(val fit: WorkFit, val assignedMeters: Int? = null, val routedMeters: Int? = null) {
    fun summary(): String = if (assignedMeters == null || routedMeters == null) fit.detail
        else "${fit.detail}(${assignedMeters}m/${routedMeters}m)"
}

internal fun followsWork(work: List<WorkerRoutePoint>, routed: List<WorkerRoutePoint>): Boolean =
    checkWork(work, routed).fit == WorkFit.MATCHED

private fun checkWork(work: List<WorkerRoutePoint>, routed: List<WorkerRoutePoint>): WorkCheck {
    if (work.size > MAX_VALIDATION_VERTICES || routed.size > MAX_VALIDATION_VERTICES ||
        !validLine(work) || !validLine(routed)
    ) return WorkCheck(WorkFit.GEOMETRY)
    val plane = LocalPlane(work.first())
    val assigned = MeasuredLine(work.map(plane::at))
    val driven = MeasuredLine(routed.map(plane::at))
    val lengthTolerance = (assigned.length * 0.2).coerceIn(10.0, 30.0)
    val endpointTolerance = (assigned.length * 0.25).coerceIn(5.0, WORK_ENDPOINT_METERS)
    val fit = when {
        assigned.points.first().distanceTo(driven.points.first()) > endpointTolerance ||
            assigned.points.last().distanceTo(driven.points.last()) > endpointTolerance -> WorkFit.ENDPOINTS
        abs(assigned.length - driven.length) > lengthTolerance -> WorkFit.LENGTH
        !driven.sampleNear(assigned) || !assigned.sampleNear(driven) -> WorkFit.CORRIDOR
        else -> WorkFit.MATCHED
    }
    return WorkCheck(fit, assigned.length.roundToInt(), driven.length.roundToInt())
}

internal fun workWaypoints(line: List<WorkerRoutePoint>): List<WorkerRoutePoint> {
    if (line.size > MAX_VALIDATION_VERTICES || !validLine(line)) return emptyList()
    val vertices = line.filterIndexed { index, point -> index == 0 || point != line[index - 1] }
    val plane = LocalPlane(vertices.first())
    val track = MeasuredLine(vertices.map(plane::at))
    val count = maxOf(vertices.size, ceil(track.length / 35.0).toInt() + 1).coerceAtMost(MAX_WAYPOINTS)
    if (count == vertices.size) return vertices
    val original = if (vertices.size < MAX_WAYPOINTS) vertices.size else 2
    val anchors = if (original == 2) {
        mutableListOf(0.0 to vertices.first(), track.length to vertices.last())
    } else {
        vertices.mapIndexed { index, point -> track.offsets[index] to point }.toMutableList()
    }
    var segment = 1
    val extras = count - original
    for (index in 1..extras) {
        val offset = track.length * index / (extras + 1)
        while (segment < vertices.lastIndex && track.offsets[segment] <= offset) segment++
        val a = vertices[segment - 1]
        val b = vertices[segment]
        val edge = track.offsets[segment] - track.offsets[segment - 1]
        if (edge == 0.0) continue
        val fraction = (offset - track.offsets[segment - 1]) / edge
        val longitude = (a.longitude + longitudeDelta(b.longitude, a.longitude) * fraction + 540.0) % 360.0 - 180.0
        val latitude = a.latitude + (b.latitude - a.latitude) * fraction
        anchors.add(offset to WorkerRoutePoint(longitude, latitude))
    }
    val ordered = anchors.sortedBy { it.first }.map { it.second }
    return ordered.filterIndexed { index, point -> index == 0 || point != ordered[index - 1] }
}

internal fun workAnchorTiers(line: List<WorkerRoutePoint>): List<List<WorkerRoutePoint>> {
    val dense = workWaypoints(line)
    if (dense.size < 2) return emptyList()
    val endpoints = listOf(dense.first(), dense.last())
    if (dense.size == 2) return listOf(endpoints)
    val plane = LocalPlane(dense.first())
    val track = MeasuredLine(dense.map(plane::at))
    val midpoint = (1 until dense.lastIndex).minBy { abs(track.offsets[it] - track.length / 2.0) }
    return listOf(dense, listOf(dense.first(), dense[midpoint], dense.last()), endpoints).distinct()
}

internal suspend fun matchWithWorkAnchors(
    line: List<WorkerRoutePoint>,
    request: suspend (List<WorkerRoutePoint>) -> List<List<WorkerRoutePoint>>,
): List<WorkerRoutePoint> {
    var firstCandidate: List<WorkerRoutePoint>? = null
    var lastFailure: DrivingRequestFailure? = null
    for (anchors in workAnchorTiers(line)) {
        val candidates = try {
            request(anchors)
        } catch (failure: DrivingRequestFailure) {
            routeDebug("work anchors=${anchors.size}: ${failure.category}")
            if (failure.category == "provider_NotFoundError") {
                lastFailure = failure
                continue
            }
            if (firstCandidate != null) return firstCandidate
            throw failure
        }
        val checked = withContext(Dispatchers.Default) {
            candidates.map { candidate -> candidate to checkWork(line, candidate) }
        }
        routeDebug("work anchors=${anchors.size}: ${checked.joinToString { it.second.summary() }.ifEmpty { "no_options" }}")
        checked.firstOrNull { it.second.fit == WorkFit.MATCHED }?.let { return it.first }
        if (firstCandidate == null) firstCandidate = candidates.firstOrNull { it.isNotEmpty() }
    }
    firstCandidate?.let { return it }
    lastFailure?.let { throw it }
    return emptyList()
}

internal suspend fun buildWorkerRoute(
    work: List<List<WorkerRoutePoint>>,
    connect: suspend (WorkerRoutePoint, WorkerRoutePoint) -> List<WorkerRoutePoint>,
    match: suspend (List<WorkerRoutePoint>) -> List<WorkerRoutePoint>,
): NativeWorkerRoute {
    val budget = AssignmentDrivingBudget()
    var requests = 0
    suspend fun request(load: suspend () -> List<WorkerRoutePoint>): RouteAttempt {
        if (requests >= MAX_ASSIGNMENT_REQUESTS || !budget.available()) {
            return RouteAttempt(null, "request_budget")
        }
        requests++
        return try {
            RouteAttempt(withContext(budget) { load() }, "geometry_received")
        } catch (failure: IOException) {
            RouteAttempt(null, (failure as? DrivingRequestFailure)?.category ?: "request_failed")
        }
    }

    suspend fun tryWork(direction: List<WorkerRoutePoint>): RouteAttempt {
        val attempt = request { match(direction) }
        val points = attempt.points ?: return attempt
        val check = withContext(Dispatchers.Default) { checkWork(direction, points) }
        return RouteAttempt(points.takeIf { check.fit == WorkFit.MATCHED }, check.summary())
    }

    val sections = mutableListOf<WorkerRouteSection>()
    var missingTransfers = 0
    var previousEnd: WorkerRoutePoint? = null
    for ((index, line) in work.withIndex()) {
        val forward = tryWork(line)
        val reverse = if (forward.points == null && forward.detail != "request_budget") tryWork(line.asReversed()) else null
        val routedWork = forward.points ?: reverse?.points
        val reversedWork = reverse?.points != null
        routeDebug("work ${index + 1}/${work.size}: forward=${forward.detail}, reverse=${reverse?.detail ?: "not_needed"}")
        val points = routedWork ?: line
        val start = points.first()
        val end = previousEnd
        if (end != null && needsTransfer(end, start)) {
            val attempt = request { connect(end, start) }
            val transfer = attempt.points?.takeIf { connected(it, end, start) }
            if (transfer == null) {
                missingTransfers++
                routeDebug("gap $index-${index + 1}: ${if (attempt.points == null) attempt.detail else "endpoints_or_geometry"}")
            } else {
                sections.add(WorkerRouteSection(transfer, transfer = true))
                routeDebug("gap $index-${index + 1}: matched")
            }
        }
        sections.add(WorkerRouteSection(points, transfer = false, assigned = line, matched = routedWork != null,
            reversedWork = reversedWork))
        previousEnd = points.last()
    }
    val result = NativeWorkerRoute(sections, missingTransfers)
    routeDebug("work=${work.size}, unmatched=${result.unmatchedWork}, reversed=${sections.count { it.reversedWork }}, " +
        "gaps=${sections.count { it.transfer } + missingTransfers}, missing_gaps=$missingTransfers, " +
        "operations=$requests, sdk_requests=${budget.requests}")
    return result
}

private data class RouteAttempt(val points: List<WorkerRoutePoint>?, val detail: String)

private class DrivingRequestFailure(val category: String) : IOException(category)

private class AssignmentDrivingBudget : AbstractCoroutineContextElement(Key) {
    private val started = System.nanoTime()
    var requests = 0
        private set

    fun available(): Boolean = requests < MAX_ASSIGNMENT_REQUESTS && System.nanoTime() - started < ASSIGNMENT_BUDGET_NS

    fun claim() {
        if (!available()) throw DrivingRequestFailure("request_budget")
        requests++
    }

    companion object Key : CoroutineContext.Key<AssignmentDrivingBudget>
}

private fun routeDebug(message: String) {
    if (BuildConfig.DEBUG) runCatching { Log.d("MapKiTYaRoute", message) }
}

/** Called only after the Activity has started MapKit on its UI thread. */
internal class WorkerDrivingRouter {
    private val router by lazy {
        DirectionsFactory.getInstance().createDrivingRouter(DrivingRouterType.ONLINE)
    }

    suspend fun connect(start: WorkerRoutePoint, finish: WorkerRoutePoint): List<WorkerRoutePoint> {
        val points = requestRoute(listOf(start, finish)).firstOrNull().orEmpty()
        if (!connected(points, start, finish)) throw DrivingRequestFailure("endpoints_or_geometry")
        return points
    }

    suspend fun matchWork(line: List<WorkerRoutePoint>): List<WorkerRoutePoint> =
        matchWithWorkAnchors(line) { anchors -> requestRoute(anchors, alternatives = 3) }

    suspend fun approach(current: WorkerRoutePoint, start: WorkerRoutePoint): List<WorkerRoutePoint> {
        if (!current.isValid() || !start.isValid()) throw IOException("Invalid approach endpoints")
        if (!needsTransfer(current, start)) return emptyList()
        val points = requestRoute(listOf(current, start)).firstOrNull().orEmpty()
        if (!connected(points, current, start, startTolerance = 150.0) ||
            distance(points.last(), start) > WORK_CORRIDOR_METERS
        ) throw IOException("No road connection to the work start")
        return points
    }

    private suspend fun requestRoute(points: List<WorkerRoutePoint>, alternatives: Int = 1): List<List<WorkerRoutePoint>> {
        if (points.size !in 2..MAX_WAYPOINTS || !validLine(points)) throw DrivingRequestFailure("invalid_waypoints")
        currentCoroutineContext()[AssignmentDrivingBudget]?.claim()
        return requestDrivingRoute(points, alternatives)
    }

    private suspend fun requestDrivingRoute(points: List<WorkerRoutePoint>, alternatives: Int): List<List<WorkerRoutePoint>> =
        withContext(Dispatchers.Main.immediate) {
            val request = DrivingRequest()
            try {
                withTimeoutOrNull(20_000L) {
                    suspendCancellableCoroutine { awaiting ->
                        val listener = object : DrivingSession.DrivingRouteListener {
                            override fun onDrivingRoutes(routes: MutableList<DrivingRoute>) {
                                if (!awaiting.isActive) return
                                awaiting.resume(routes.take(alternatives).map { route ->
                                    route.geometry.points.takeIf { it.size <= MAX_VALIDATION_VERTICES }
                                        .orEmpty().map { WorkerRoutePoint(it.longitude, it.latitude) }
                                })
                            }

                            override fun onDrivingRoutesError(error: Error) {
                                if (awaiting.isActive) awaiting.resumeWithException(
                                    DrivingRequestFailure("provider_${error.javaClass.simpleName}"),
                                )
                            }
                        }
                        val waypoints = points.mapIndexed { index, point ->
                            val type = if (index == 0 || index == points.lastIndex) RequestPointType.WAYPOINT
                            else RequestPointType.VIAPOINT
                            RequestPoint(Point(point.latitude, point.longitude), type, null, null, null)
                        }
                        request.listener = listener
                        request.session = router.requestRoutes(
                            waypoints, DrivingOptions().setRoutesCount(alternatives), VehicleOptions(), listener,
                        )
                    }
                } ?: throw DrivingRequestFailure("timeout")
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                throw DrivingRequestFailure("router_${failure.javaClass.simpleName}")
            } finally {
                request.release()
            }
        }

    private class DrivingRequest {
        // Retain both SDK objects until the request returns or the foreground coroutine cancels.
        var session: DrivingSession? = null
        var listener: DrivingSession.DrivingRouteListener? = null

        fun release() {
            runCatching { session?.cancel() }
            session = null
            listener = null
        }
    }
}

/** Keeps temporary MapKit results on the device for exact reversal after reopening. */
internal class WorkerRouteCache(context: Context, private val backend: String) {
    private val preferences = context.applicationContext.getSharedPreferences("worker_route_cache_v1", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun key(worker: String, id: Int, work: List<List<WorkerRoutePoint>>): String {
        val identity = listOf("matched-work-1", backend, worker, id.toString(), gson.toJson(work)).joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun load(key: String, work: List<List<WorkerRoutePoint>>): NativeWorkerRoute? = synchronized(preferences) {
        val text = runCatching { preferences.getString(key, null) }.getOrNull() ?: return@synchronized null
        val checked = runCatching {
            val record = text.takeIf { it.length <= MAX_CHARS }?.let { gson.fromJson(it, Record::class.java) }
            record?.route?.takeIf { fresh(record.savedAt) && it.matches(work) }
        }.getOrNull()
        if (checked == null) preferences.edit().remove(key).remove("time:$key").apply()
        checked
    }

    fun store(key: String, route: NativeWorkerRoute): Boolean = synchronized(preferences) {
        if (!route.isComplete) return@synchronized false
        val time = System.currentTimeMillis()
        val text = gson.toJson(Record(time, route))
        if (text.length > MAX_CHARS) return@synchronized false
        val editor = preferences.edit()
        val retained = retainFresh(keys().filter { it != key }, editor)
        retained.drop(MAX_ROUTES - 1).forEach { editor.remove(it).remove("time:$it") }
        editor.putString(INDEX, (listOf(key) + retained.take(MAX_ROUTES - 1)).joinToString(","))
            .putString(key, text)
            .putLong("time:$key", time)
            .commit()
    }

    fun pruneExpired() = synchronized(preferences) {
        val known = keys()
        val editor = preferences.edit()
        val retained = retainFresh(known, editor)
        if (retained != known) editor.putString(INDEX, retained.joinToString(",")).apply()
    }

    private fun keys(): List<String> = runCatching { preferences.getString(INDEX, "") }
        .getOrNull().orEmpty().split(',').filter { it.length == 64 }.distinct()

    private fun retainFresh(keys: List<String>, editor: android.content.SharedPreferences.Editor): List<String> =
        keys.filter { key ->
            val timestamp = runCatching { preferences.getLong("time:$key", 0L) }.getOrDefault(0L)
            if (fresh(timestamp)) true else {
                editor.remove(key).remove("time:$key")
                false
            }
        }

    private fun fresh(savedAt: Long): Boolean =
        System.currentTimeMillis() - savedAt in 0L..MAX_AGE_MS

    private data class Record(val savedAt: Long, val route: NativeWorkerRoute)

    private companion object {
        const val INDEX = "recent"
        const val MAX_ROUTES = 12
        const val MAX_CHARS = 500_000
        const val MAX_AGE_MS = 29L * 24 * 60 * 60 * 1000
    }
}
