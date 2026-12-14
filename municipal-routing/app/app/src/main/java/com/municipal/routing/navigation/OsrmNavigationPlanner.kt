package com.municipal.routing.navigation

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.municipal.routing.BuildConfig
import com.municipal.routing.worker.WorkerRoutePoint
import com.municipal.routing.worker.followsWork
import com.municipal.routing.worker.workAnchorTiers
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

internal data class NavigationPoint(val latitude: Double, val longitude: Double) {
    fun isValid(): Boolean = latitude in -90.0..90.0 && longitude in -180.0..180.0
}

internal enum class NavigationLegKind { APPROACH, WORK, TRANSFER, UNMATCHED_WORK }

internal data class NavigationStep(
    val name: String,
    val maneuverType: String,
    val maneuverModifier: String?,
    val maneuverLocation: NavigationPoint,
    val geometry: List<NavigationPoint>,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val startOffsetMeters: Double = 0.0,
    val endOffsetMeters: Double = 0.0,
    val bearingBefore: Int? = null,
    val bearingAfter: Int? = null,
    val roadRef: String? = null,
    val destinations: String? = null,
    val exit: Int? = null,
) {
    val roadText: String get() = listOfNotNull(name.takeIf { it.isNotBlank() }, roadRef).distinct().joinToString(" · ")
}

internal data class NavigationLeg(
    val kind: NavigationLegKind,
    val workIndex: Int?,
    val geometry: List<NavigationPoint>,
    val steps: List<NavigationStep>,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val startOffsetMeters: Double = 0.0,
    val endOffsetMeters: Double = 0.0,
    val assignedGeometry: List<NavigationPoint>? = null,
) {
    val isRouted: Boolean get() = kind != NavigationLegKind.UNMATCHED_WORK && geometry.size >= 2 && steps.isNotEmpty()
}

@ConsistentCopyVisibility
internal data class NavigationPlan private constructor(val legs: List<NavigationLeg>, val returning: Boolean) {
    val start: NavigationPoint?
        get() = legs.firstOrNull { it.kind == NavigationLegKind.WORK || it.kind == NavigationLegKind.UNMATCHED_WORK }
            ?.geometry?.firstOrNull()
    val steps: List<NavigationStep> get() = legs.filter { it.isRouted }.flatMap { it.steps }
    val distanceMeters: Double get() = legs.filter { it.isRouted }.sumOf { it.distanceMeters }
    val durationSeconds: Double get() = legs.filter { it.isRouted }.sumOf { it.durationSeconds }
    val unmatchedWorkIndices: List<Int>
        get() = legs.filter { it.kind == NavigationLegKind.UNMATCHED_WORK }.mapNotNull { it.workIndex }
    val missingTransfers: Int get() = legs.count { it.kind == NavigationLegKind.TRANSFER && !it.isRouted } +
        legs.zipWithNext(::hasBrokenJoin).count { it }
    val hasDiscontinuousJoin: Boolean get() = legs.any { it.isInferredJoinBreak() } ||
        legs.zipWithNext(::hasBrokenJoin).any { it }
    val isComplete: Boolean get() = legs.any { it.kind == NavigationLegKind.WORK } && legs.all { it.isRouted } &&
        !hasDiscontinuousJoin

    fun withoutApproach(): NavigationPlan = fromLegs(legs.filterNot { it.kind == NavigationLegKind.APPROACH }, returning)

    fun withApproach(approach: NavigationLeg?): NavigationPlan {
        require(approach == null || approach.kind == NavigationLegKind.APPROACH)
        return fromLegs(listOfNotNull(approach) + legs.filterNot { it.kind == NavigationLegKind.APPROACH }, returning)
    }

    /** The index refers to this plan's leg list. Every later work line stays in the suffix. */
    fun remainingFromLeg(index: Int): NavigationPlan {
        val remaining = legs.drop(index)
        val first = remaining.firstOrNull()
        // Landing explicitly on a break must not start guidance on the far side of it.
        val suffix = if (first != null && first.isInferredJoinBreak()) {
            listOf(missingTransfer(null)) + remaining.drop(1)
        } else remaining
        return fromLegs(suffix, returning)
    }

    companion object {
        fun fromLegs(legs: List<NavigationLeg>, returning: Boolean = false): NavigationPlan {
            val continuousLegs = buildList<NavigationLeg> {
                for (leg in legs) {
                    if (leg.isInferredJoinBreak()) continue
                    val previous = lastOrNull()
                    if (previous != null && hasBrokenJoin(previous, leg)) add(inferredJoinBreak())
                    add(leg)
                }
            }
            var offset = 0.0
            return NavigationPlan(continuousLegs.map { leg ->
                val begin = offset
                if (leg.isRouted) offset += pathLength(leg.geometry)
                val lengths = leg.steps.map { pathLength(it.geometry) }
                val total = lengths.sum()
                var stepOffset = begin
                val steps = leg.steps.mapIndexed { index, step ->
                    val start = stepOffset
                    if (total > 0.0) stepOffset += lengths[index] * (offset - begin) / total
                    step.copy(startOffsetMeters = start, endOffsetMeters = stepOffset)
                }
                leg.copy(steps = steps, startOffsetMeters = begin, endOffsetMeters = offset)
            }, returning)
        }
    }
}

/** Client for the configured driving profile. No location or response data is logged or persisted here. */
internal class OsrmNavigationPlanner(baseUrl: String, transport: OkHttpClient = OkHttpClient()) {
    private val base = baseUrl.trim().toHttpUrlOrNull()
        ?: throw IllegalArgumentException("Укажите корректный адрес маршрутизатора OSM.")
    private val http = transport.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(4, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()

    init {
        require(base.username.isEmpty() && base.password.isEmpty() && base.query == null && base.fragment == null)
        require(base.isHttps || BuildConfig.DEBUG) { "Для маршрутизатора OSM нужен HTTPS." }
    }

    suspend fun planWork(
        work: List<List<NavigationPoint>>,
        returning: Boolean = false,
        outbound: NavigationPlan? = null,
    ): NavigationPlan {
        if (work.any { it.size < 2 || it.any { point -> !point.isValid() } }) {
            throw IOException("Некорректные координаты рабочего участка.")
        }
        val budget = RequestBudget()
        if (!returning) return buildOutbound(work, budget)
        val canonical = runCatching {
            outbound?.withoutApproach()?.takeIf { plan ->
                !plan.returning && plan.legs.filter { it.kind == NavigationLegKind.WORK || it.kind == NavigationLegKind.UNMATCHED_WORK }
                    .map { it.assignedGeometry } == work && plan.legs.all { leg ->
                        leg.geometry.all { it.isValid() } && (leg.isRouted || leg.kind != NavigationLegKind.WORK)
                    }
            }
        }.getOrNull() ?: buildOutbound(work, budget)
        return buildReturn(canonical, budget)
    }

    /** This path starts at the caller's fresh fix and never enters the persistent work plan. */
    suspend fun approach(origin: NavigationPoint, destination: NavigationPoint): NavigationLeg? {
        if (!origin.isValid() || !destination.isValid()) throw IOException("Нет корректной точки подъезда.")
        if (navigationDistance(origin, destination) <= JOIN_METERS) return null
        val routed = connection(origin, destination, NavigationLegKind.APPROACH, null, RequestBudget(), 100, 25)
        if (!routed.isRouted) throw IOException("Нет автомобильного подъезда к началу работ.")
        return routed
    }

    private suspend fun buildOutbound(work: List<List<NavigationPoint>>, budget: RequestBudget): NavigationPlan {
        val legs = mutableListOf<NavigationLeg>()
        var previousEnd: NavigationPoint? = null
        for ((index, line) in work.withIndex()) {
            val matched = match(line, budget) ?: match(line.asReversed(), budget)
            val leg = matched?.copy(kind = NavigationLegKind.WORK, workIndex = index, assignedGeometry = line)
                ?: unmatched(line, index, line)
            val start = leg.geometry.first()
            previousEnd?.takeIf { navigationDistance(it, start) > JOIN_METERS }?.let { finish ->
                legs.add(connection(finish, start, NavigationLegKind.TRANSFER, index, budget, 30, 30))
            }
            legs.add(leg)
            previousEnd = leg.geometry.last()
        }
        return NavigationPlan.fromLegs(legs)
    }

    private suspend fun buildReturn(outbound: NavigationPlan, budget: RequestBudget): NavigationPlan {
        val reverse = outbound.legs.asReversed().filterNot { it.isInferredJoinBreak() }.map { leg ->
            val expected = leg.geometry.asReversed()
            val index = if (leg.kind == NavigationLegKind.TRANSFER) leg.workIndex?.minus(1) else leg.workIndex
            val matched = if (leg.isRouted) match(expected, budget, exact = true) else null
            when {
                matched != null -> matched.copy(kind = leg.kind, workIndex = index, geometry = expected,
                    assignedGeometry = leg.assignedGeometry)
                leg.kind == NavigationLegKind.TRANSFER -> missingTransfer(index)
                else -> {
                    val assigned = requireNotNull(leg.assignedGeometry)
                    val start = expected.firstOrNull()
                    val rawView = if (start != null &&
                        navigationDistance(start, assigned.first()) < navigationDistance(start, assigned.last())
                    ) assigned else assigned.asReversed()
                    unmatched(rawView, requireNotNull(index), assigned)
                }
            }
        }
        return NavigationPlan.fromLegs(reverse, returning = true)
    }

    private suspend fun match(line: List<NavigationPoint>, budget: RequestBudget, exact: Boolean = false): NavigationLeg? {
        val source = line.map { WorkerRoutePoint(it.longitude, it.latitude) }
        for (anchors in workAnchorTiers(source)) {
            val points = anchors.map { NavigationPoint(it.latitude, it.longitude) }
            val candidates = routesOrEmpty(points, budget, startRadius = 22, endRadius = 22)
            val accepted = withContext(Dispatchers.Default) {
                candidates.firstOrNull { candidate ->
                    val generated = candidate.geometry.map { WorkerRoutePoint(it.longitude, it.latitude) }
                    followsWork(source, generated) && (!exact || matchesReverse(line, candidate.geometry))
                }
            }
            if (accepted != null) return accepted
            if (!budget.available()) break
        }
        return null
    }

    private suspend fun connection(
        start: NavigationPoint,
        end: NavigationPoint,
        kind: NavigationLegKind,
        index: Int?,
        budget: RequestBudget,
        startRadius: Int,
        endRadius: Int,
    ): NavigationLeg {
        val route = routesOrEmpty(listOf(start, end), budget, startRadius, endRadius).firstOrNull { candidate ->
            navigationDistance(start, candidate.geometry.first()) <= startRadius &&
                navigationDistance(end, candidate.geometry.last()) <= endRadius
        }
        return route?.copy(kind = kind, workIndex = index)
            ?: NavigationLeg(kind, index, emptyList(), emptyList(), 0.0, 0.0)
    }

    private suspend fun routesOrEmpty(
        points: List<NavigationPoint>, budget: RequestBudget, startRadius: Int, endRadius: Int,
    ): List<NavigationLeg> {
        if (!budget.claim()) return emptyList()
        return try {
            request(points, startRadius, endRadius)
        } catch (_: IOException) {
            budget.unavailable()
            emptyList()
        }
    }

    private suspend fun request(points: List<NavigationPoint>, startRadius: Int, endRadius: Int): List<NavigationLeg> =
        suspendCancellableCoroutine { waiting ->
            val coordinates = points.joinToString(";") { "${it.longitude},${it.latitude}" }
            val radiuses = points.indices.joinToString(";") { index ->
                when (index) { 0 -> startRadius; points.lastIndex -> endRadius; else -> 22 }.toString()
            }
            val url = base.newBuilder().addPathSegments("route/v1/driving").addPathSegment(coordinates)
                .addQueryParameter("steps", "true")
                .addQueryParameter("geometries", "geojson")
                .addQueryParameter("overview", "full")
                .addQueryParameter("radiuses", radiuses)
                .addQueryParameter("continue_straight", "true")
                .addQueryParameter("alternatives", if (points.size == 2) "true" else "false")
                .addQueryParameter("waypoints", "0;${points.lastIndex}")
                .build()
            val call = http.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build())
            waiting.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (waiting.isActive) waiting.resumeWithException(IOException("Маршрутизатор OSM недоступен."))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use { decode(it) }
                        if (waiting.isActive) waiting.resume(result)
                    } catch (_: IOException) {
                        if (waiting.isActive) waiting.resumeWithException(IOException("Запрос маршрута OSM не выполнен."))
                    }
                }
            })
        }

    private fun decode(response: Response): List<NavigationLeg> {
        if (!response.isSuccessful && response.code != 400) throw IOException("Ошибка маршрутизатора OSM.")
        val source = response.body?.source() ?: throw IOException("Пустой ответ маршрутизатора OSM.")
        val body = Buffer()
        while (source.read(body, 8192L) != -1L) {
            if (body.size > MAX_RESPONSE_BYTES) throw IOException("Ответ маршрутизатора OSM слишком большой.")
        }
        val result = try {
            gson.fromJson(body.readUtf8(), RouteResponse::class.java)
        } catch (_: JsonParseException) {
            throw IOException("Некорректный ответ маршрутизатора OSM.")
        }
        if (result?.code in setOf("NoRoute", "NoSegment")) return emptyList()
        if (!response.isSuccessful || result?.code != "Ok") throw IOException("Ошибка маршрутизатора OSM.")
        return result.routes.orEmpty().take(3).mapNotNull { it?.navigationLeg() }
    }

    private class RouteResponse(val code: String?, val routes: List<OsrmRoute?>?)
    private class OsrmRoute(val distance: Double?, val duration: Double?, val geometry: GeoLine?, val legs: List<OsrmLeg?>?)
    private class OsrmLeg(val steps: List<OsrmStep?>?)
    private class GeoLine(val type: String?, val coordinates: List<List<Double?>?>?)
    private class OsrmManeuver(
        val type: String?, val modifier: String?, val location: List<Double?>?,
        val bearing_before: Int?, val bearing_after: Int?, val exit: Int?,
    )
    private class OsrmStep(
        val name: String?, val ref: String?, val destinations: String?, val distance: Double?, val duration: Double?,
        val geometry: GeoLine?, val maneuver: OsrmManeuver?,
    )

    private fun OsrmRoute.navigationLeg(): NavigationLeg? {
        val points = geometry.toPoints()?.takeIf { it.size >= 2 && it.any { point -> point != it.first() } } ?: return null
        val meters = distance.nonnegative() ?: return null
        val seconds = duration.nonnegative() ?: return null
        val returned = legs.orEmpty().flatMap { it?.steps.orEmpty() }.takeIf { it.size in 1..MAX_STEPS } ?: return null
        val segments = returned.map { it?.navigationStep() ?: return null }
        return NavigationLeg(NavigationLegKind.WORK, null, points, segments, meters, seconds)
    }

    private fun OsrmStep.navigationStep(): NavigationStep? {
        val action = maneuver ?: return null
        val type = action.type?.takeIf { it.isNotBlank() } ?: return null
        return NavigationStep(
            name.orEmpty(), type, action.modifier, action.location.toPoint() ?: return null,
            geometry.toPoints() ?: return null, distance.nonnegative() ?: return null, duration.nonnegative() ?: return null,
            bearingBefore = action.bearing_before, bearingAfter = action.bearing_after,
            roadRef = ref, destinations = destinations, exit = action.exit,
        )
    }

    private fun GeoLine?.toPoints(): List<NavigationPoint>? {
        if (this?.type != "LineString") return null
        return coordinates?.takeIf { it.size in 1..MAX_GEOMETRY_POINTS }?.map { it.toPoint() ?: return null }
    }

    private fun List<Double?>?.toPoint(): NavigationPoint? {
        val lon = this?.getOrNull(0) ?: return null
        val lat = getOrNull(1) ?: return null
        return NavigationPoint(lat, lon).takeIf { it.isValid() }
    }

    private fun Double?.nonnegative(): Double? = this?.takeIf { it.isFinite() && it >= 0.0 }

    private class RequestBudget {
        private val started = System.nanoTime()
        private var requests = 0
        private var offline = false
        fun available(): Boolean = !offline && requests < MAX_REQUESTS &&
            System.nanoTime() - started < REQUEST_BUDGET_NANOSECONDS

        fun unavailable() { offline = true }
        fun claim(): Boolean {
            if (!available()) return false
            requests++
            return true
        }
    }

    private companion object {
        const val MAX_REQUESTS = 64
        const val REQUEST_BUDGET_NANOSECONDS = 85_000_000_000L
        const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024L
        const val MAX_STEPS = 500
        const val MAX_GEOMETRY_POINTS = 4096
    }
}

private const val JOIN_METERS = 2.0
private const val MAX_LEG_JOIN_METERS = 5.0
private const val EXACT_METERS = 2.0
private const val EARTH_RADIUS_METERS = 6_371_008.8

private fun missingTransfer(index: Int?) = NavigationLeg(NavigationLegKind.TRANSFER, index, emptyList(), emptyList(), 0.0, 0.0)

// The empty assignment marker distinguishes a recalculated join break from an OSRM transfer failure.
private fun inferredJoinBreak() = missingTransfer(null).copy(assignedGeometry = emptyList())

private fun NavigationLeg.isInferredJoinBreak(): Boolean =
    kind == NavigationLegKind.TRANSFER && workIndex == null && geometry.isEmpty() && steps.isEmpty() &&
        assignedGeometry?.isEmpty() == true

private fun hasBrokenJoin(before: NavigationLeg, after: NavigationLeg): Boolean {
    if (!before.isRouted || !after.isRouted) return false
    val end = before.geometry.last()
    val start = after.geometry.first()
    return !end.isValid() || !start.isValid() || navigationDistance(end, start) > MAX_LEG_JOIN_METERS
}

private fun unmatched(points: List<NavigationPoint>, index: Int, raw: List<NavigationPoint>) =
    NavigationLeg(NavigationLegKind.UNMATCHED_WORK, index, points, emptyList(), 0.0, 0.0, assignedGeometry = raw)

internal fun navigationDistance(a: NavigationPoint, b: NavigationPoint): Double {
    val lat = Math.toRadians(b.latitude - a.latitude)
    val lon = Math.toRadians(longitudeDelta(b.longitude, a.longitude))
    val h = sin(lat * 0.5).let { it * it } + cos(Math.toRadians(a.latitude)) * cos(Math.toRadians(b.latitude)) *
        sin(lon * 0.5).let { it * it }
    return 2.0 * EARTH_RADIUS_METERS * asin(sqrt(h.coerceIn(0.0, 1.0)))
}

private fun pathLength(points: List<NavigationPoint>): Double = points.zipWithNext(::navigationDistance).sum()

private fun longitudeDelta(value: Double, from: Double): Double = (value - from + 540.0) % 360.0 - 180.0

/** Only coincident legal OSRM geometry may supply maneuvers for the exact reverse line. */
private fun matchesReverse(expected: List<NavigationPoint>, routed: List<NavigationPoint>): Boolean {
    if (navigationDistance(expected.first(), routed.first()) > EXACT_METERS ||
        navigationDistance(expected.last(), routed.last()) > EXACT_METERS ||
        abs(pathLength(expected) - pathLength(routed)) > EXACT_METERS
    ) return false
    return liesOn(expected, routed) && liesOn(routed, expected)
}

private fun liesOn(points: List<NavigationPoint>, reference: List<NavigationPoint>): Boolean {
    val origin = reference.first()
    val latScale = EARTH_RADIUS_METERS * Math.PI / 180.0
    val lonScale = latScale * cos(Math.toRadians(origin.latitude))
    fun planar(p: NavigationPoint) = longitudeDelta(p.longitude, origin.longitude) * lonScale to
        (p.latitude - origin.latitude) * latScale
    val referencePoints = reference.map(::planar)
    fun onLine(x: Double, y: Double): Boolean {
        for (index in 1 until referencePoints.size) {
            val (a, b) = referencePoints[index - 1]
            val (endX, endY) = referencePoints[index]
            val dx = endX - a
            val dy = endY - b
            val squared = dx * dx + dy * dy
            val t = if (squared == 0.0) 0.0 else (((x - a) * dx + (y - b) * dy) / squared).coerceIn(0.0, 1.0)
            val offX = x - (a + t * dx)
            val offY = y - (b + t * dy)
            if (offX * offX + offY * offY <= EXACT_METERS * EXACT_METERS) return true
        }
        return false
    }
    val sampled = points.map(::planar)
    val spacing = maxOf(4.0, pathLength(points) / 2048.0)
    val (firstX, firstY) = sampled.first()
    if (!onLine(firstX, firstY)) return false
    for (index in 1 until sampled.size) {
        val (x, y) = sampled[index - 1]
        val (endX, endY) = sampled[index]
        val steps = ceil(navigationDistance(points[index - 1], points[index]) / spacing).toInt().coerceAtLeast(1)
        for (step in 1..steps) {
            val t = step.toDouble() / steps
            if (!onLine(x + (endX - x) * t, y + (endY - y) * t)) return false
        }
    }
    return true
}
