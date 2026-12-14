package com.municipal.routing.worker

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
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
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class WorkerRoutePoint(val longitude: Double, val latitude: Double) {
    fun isValid(): Boolean = longitude in -180.0..180.0 && latitude in -90.0..90.0
}

internal data class WorkerRouteSection(val points: List<WorkerRoutePoint>, val transfer: Boolean)

/** Canonical outbound route. The return view never makes a routing request. */
internal data class NativeWorkerRoute(val sections: List<WorkerRouteSection>) {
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
                    addProperty("kind", if (section.transfer) "transfer" else "work")
                })
            }
        }
    }

    fun matches(work: List<List<WorkerRoutePoint>>): Boolean {
        var offset = 0
        var previousEnd: WorkerRoutePoint? = null
        for (line in work) {
            if (previousEnd != null && previousEnd != line.first()) {
                val transfer = sections.getOrNull(offset++) ?: return false
                if (!transfer.transfer || !validTransfer(transfer.points)) return false
            }
            val section = sections.getOrNull(offset++) ?: return false
            if (section.transfer || section.points != line) return false
            previousEnd = line.last()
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

private fun validTransfer(points: List<WorkerRoutePoint>): Boolean =
    points.size >= 2 && points.all { it.isValid() } && points.any { it != points.first() }

internal suspend fun buildWorkerRoute(
    work: List<List<WorkerRoutePoint>>,
    connect: suspend (WorkerRoutePoint, WorkerRoutePoint) -> List<WorkerRoutePoint>,
): NativeWorkerRoute {
    val sections = mutableListOf<WorkerRouteSection>()
    var previousEnd: WorkerRoutePoint? = null
    for (line in work) {
        val start = line.first()
        if (previousEnd != null && previousEnd != start) {
            val transfer = connect(previousEnd, start)
            if (!validTransfer(transfer)) throw IOException("No usable driving route")
            sections.add(WorkerRouteSection(transfer, transfer = true))
        }
        sections.add(WorkerRouteSection(line, transfer = false))
        previousEnd = line.last()
    }
    return NativeWorkerRoute(sections)
}

/** Called only after the Activity has started MapKit on its UI thread. */
internal class WorkerDrivingRouter {
    private val router by lazy {
        DirectionsFactory.getInstance().createDrivingRouter(DrivingRouterType.ONLINE)
    }

    suspend fun connect(start: WorkerRoutePoint, finish: WorkerRoutePoint): List<WorkerRoutePoint> =
        withContext(Dispatchers.Main.immediate) {
            val request = DrivingRequest()
            try {
                withTimeoutOrNull(20_000L) {
                    suspendCancellableCoroutine { awaiting ->
                        val listener = object : DrivingSession.DrivingRouteListener {
                            override fun onDrivingRoutes(routes: MutableList<DrivingRoute>) {
                                if (!awaiting.isActive) return
                                val route = routes.firstOrNull()?.geometry?.points.orEmpty()
                                awaiting.resume(route.map { WorkerRoutePoint(it.longitude, it.latitude) })
                            }

                            override fun onDrivingRoutesError(error: Error) {
                                if (awaiting.isActive) awaiting.resumeWithException(IOException("MapKit driving request failed"))
                            }
                        }
                        val waypoints = listOf(start, finish).map {
                            RequestPoint(Point(it.latitude, it.longitude), RequestPointType.WAYPOINT, null, null, null)
                        }
                        request.listener = listener
                        request.session = router.requestRoutes(
                            waypoints, DrivingOptions().setRoutesCount(1), VehicleOptions(), listener,
                        )
                    }
                } ?: throw IOException("MapKit driving request timed out")
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                throw IOException("MapKit driving router is unavailable", failure)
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
        val identity = listOf(backend, worker, id.toString(), gson.toJson(work)).joinToString("\u0000")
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
