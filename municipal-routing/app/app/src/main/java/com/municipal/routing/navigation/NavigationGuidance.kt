package com.municipal.routing.navigation

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal data class NavigationGuidanceState(
    val confirmedDistanceMeters: Double,
    val remainingDistanceMeters: Double,
    val legIndex: Int,
    val nextManeuverId: String?,
    val distanceToManeuverMeters: Double?,
    val instruction: String,
    val offRoute: Boolean,
    val arrived: Boolean,
    val blockedByUnmatchedRoute: Boolean,
)

/** Tracks one immutable plan using foreground GPS fixes in monotonic time order. */
internal class NavigationGuidance(plan: NavigationPlan) {
    private val routedLegs = plan.legs.takeWhile { it.isRouted }
    private val segments = routedLegs.flatMapIndexed(::routeSegments)
    private val endOffset = segments.lastOrNull()?.endOffset ?: 0.0
    private val hasGap = !plan.isComplete || routedLegs.size < plan.legs.size
    private val maneuvers = routedLegs.flatMapIndexed { legIndex, leg ->
        leg.steps.mapIndexedNotNull { stepIndex, step ->
            if (step.maneuverType in silentManeuvers || step.startOffsetMeters !in 0.0..endOffset) null
            else Maneuver("$legIndex:$stepIndex", step)
        }
    }

    private var confirmed = 0.0
    private var nextIndex = 0
    private var lastObservationTime: Long? = null
    private var lastFix: NavigationPoint? = null
    private var lastFixTime: Long? = null
    private var misses = 0
    private var endpointHits = 0
    private var offRoute = false
    private var arrived = false
    private var blocked = segments.isEmpty() && hasGap

    val state: NavigationGuidanceState
        get() {
            val next = maneuvers.getOrNull(nextIndex)?.takeUnless { arrived || blocked || offRoute }
            val instruction = when {
                arrived -> "Вы прибыли"
                blocked -> "Дальше маршрут не построен"
                offRoute -> "Вы отклонились от маршрута"
                next != null -> turnInstruction(next.step)
                segments.isEmpty() -> "Маршрут недоступен"
                else -> "Продолжайте движение"
            }
            val activeLeg = segments.getOrNull(firstSegmentAfter(confirmed)) ?: segments.lastOrNull()
            return NavigationGuidanceState(
                confirmedDistanceMeters = confirmed,
                remainingDistanceMeters = (endOffset - confirmed).coerceAtLeast(0.0),
                legIndex = activeLeg?.legIndex ?: -1,
                nextManeuverId = next?.id,
                distanceToManeuverMeters = next?.let { (it.step.startOffsetMeters - confirmed).coerceAtLeast(0.0) },
                instruction = instruction,
                offRoute = offRoute,
                arrived = arrived,
                blockedByUnmatchedRoute = blocked,
            )
        }

    fun update(point: NavigationPoint, accuracyMeters: Double?, elapsedRealtimeMillis: Long): NavigationGuidanceState {
        if (arrived || blocked || segments.isEmpty() || !point.isValid()) return state
        if (lastObservationTime?.let { elapsedRealtimeMillis <= it } == true) return state
        lastObservationTime = elapsedRealtimeMillis
        val previousTime = lastFixTime
        val accuracy = accuracyMeters ?: DEFAULT_ACCURACY_METERS
        if (!accuracy.isFinite() || accuracy !in 0.0..MAX_ACCURACY_METERS) return state

        val elapsed = previousTime?.let { ((elapsedRealtimeMillis - it) / 1000.0).coerceIn(0.0, 5.0) }
        val previous = lastFix
        val movement = previous?.let { describeMotion(it, point, accuracy, elapsed ?: 0.0) }
        val lookAhead = if (movement == null) INITIAL_LOOK_AHEAD_METERS
        else min(max(24.0, 38.0 * (elapsed ?: 0.0) + 12.0), 22.0 + movement.distance * 1.5)
        lastFix = point
        lastFixTime = elapsedRealtimeMillis

        val projection = findProjection(point, accuracy, movement, lookAhead)
        if (projection == null || projection.lateralMeters > max(24.0, accuracy * 1.35)) {
            endpointHits = 0
            misses += 1
            if (misses >= 3) offRoute = true
            return state
        }

        misses = 0
        offRoute = false
        confirmed = max(confirmed, projection.offset)
        while (nextIndex < maneuvers.size &&
            maneuvers[nextIndex].step.startOffsetMeters < confirmed - PASSED_MANEUVER_METERS
        ) {
            nextIndex += 1
        }
        val nearEnd = endOffset - confirmed <= max(10.0, min(accuracy, 18.0)) &&
            navigationDistance(point, segments.last().end) <= max(12.0, min(accuracy * 1.2, 22.0))
        endpointHits = if (nearEnd) endpointHits + 1 else 0
        if (endpointHits >= 2) {
            confirmed = endOffset
            blocked = hasGap
            arrived = !hasGap
        }
        return state
    }

    private fun firstSegmentAfter(offset: Double): Int {
        var low = 0
        var high = segments.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (segments[middle].endOffset <= offset) low = middle + 1
            else high = middle
        }
        return low
    }

    private fun findProjection(
        point: NavigationPoint,
        accuracy: Double,
        motion: Motion?,
        lookAhead: Double,
    ): Projection? {
        val earliest = (confirmed - LOOK_BEHIND_METERS).coerceAtLeast(-0.01)
        val latest = confirmed + lookAhead
        val candidates = mutableListOf<Projection>()
        var index = firstSegmentAfter(earliest)
        while (index < segments.size && segments[index].startOffset <= latest) {
            val projection = segments[index].project(point, motion)
            if (projection.offset in earliest..latest) candidates += projection
            index += 1
        }
        val nearest = candidates.minOfOrNull { it.lateralMeters } ?: return null
        val ambiguity = (accuracy * 0.45).coerceIn(3.0, 10.0)
        val plausible = candidates.filter { it.lateralMeters <= nearest + ambiguity }
        val ordered = plausible.first()
        // A crossing keeps its earlier plausible position. Use movement direction only
        // when that position would rewind progress, such as after turning back on the same road.
        if (ordered.offset >= confirmed - PASSED_MANEUVER_METERS) return ordered
        return plausible.firstOrNull {
            it.offset >= confirmed - PASSED_MANEUVER_METERS && (it.alignment ?: 0.0) > 0.45
        } ?: ordered
    }

    private data class Maneuver(val id: String, val step: NavigationStep)

    private data class Projection(val offset: Double, val lateralMeters: Double, val alignment: Double?)

    private data class Motion(val vector: FlatPoint, val distance: Double, val hasReliableDirection: Boolean)

    private data class FlatPoint(val east: Double, val north: Double) {
        val length: Double get() = hypot(east, north)
        fun dot(other: FlatPoint): Double = east * other.east + north * other.north
    }

    private data class Segment(
        val legIndex: Int,
        val start: NavigationPoint,
        val end: NavigationPoint,
        val startOffset: Double,
        val endOffset: Double,
    ) {
        fun project(point: NavigationPoint, motion: Motion?): Projection {
            val line = localVector(start, end)
            val fix = localVector(start, point)
            val fraction = (fix.dot(line) / line.dot(line)).coerceIn(0.0, 1.0)
            val distance = hypot(fix.east - line.east * fraction, fix.north - line.north * fraction)
            val alignment = if (motion?.hasReliableDirection == true) {
                line.dot(motion.vector) / (line.length * motion.distance)
            } else null
            return Projection(startOffset + (endOffset - startOffset) * fraction, distance, alignment)
        }
    }

    private companion object {
        const val EARTH_RADIUS_METERS = 6_371_008.8
        const val DEGREES_TO_RADIANS = PI / 180.0
        const val INITIAL_LOOK_AHEAD_METERS = 90.0
        const val LOOK_BEHIND_METERS = 24.0
        const val PASSED_MANEUVER_METERS = 9.0
        const val DEFAULT_ACCURACY_METERS = 15.0
        const val MAX_ACCURACY_METERS = 65.0
        val silentManeuvers = setOf("depart", "arrive", "new name", "notification")

        fun routeSegments(legIndex: Int, leg: NavigationLeg): List<Segment> {
            val length = leg.endOffsetMeters - leg.startOffsetMeters
            if (length <= 0.0 || !length.isFinite() || leg.geometry.any { !it.isValid() }) return emptyList()
            val edges = leg.geometry.zipWithNext { start, end -> Triple(start, end, navigationDistance(start, end)) }
                .filter { (_, _, distance) -> distance >= 0.01 }
            val total = edges.sumOf { it.third }
            var offset = leg.startOffsetMeters
            return edges.mapIndexed { index, (start, end, distance) ->
                val next = if (index == edges.lastIndex) leg.endOffsetMeters
                else min(leg.endOffsetMeters, offset + distance * length / total)
                val segment = Segment(legIndex, start, end, offset, next)
                offset = next
                segment
            }
        }

        fun describeMotion(start: NavigationPoint, end: NavigationPoint, accuracy: Double, elapsed: Double): Motion {
            val vector = localVector(start, end)
            val distance = vector.length
            val plausibleDirection = distance in max(7.0, accuracy * 0.7)..max(38.0, 42.0 * elapsed + accuracy)
            return Motion(vector, distance, plausibleDirection)
        }

        fun longitudeDelta(start: NavigationPoint, end: NavigationPoint): Double =
            ((end.longitude - start.longitude + 540.0) % 360.0 - 180.0) * DEGREES_TO_RADIANS

        fun localVector(start: NavigationPoint, end: NavigationPoint): FlatPoint {
            val latitude = (start.latitude + end.latitude) / 2 * DEGREES_TO_RADIANS
            return FlatPoint(
                longitudeDelta(start, end) * cos(latitude) * EARTH_RADIUS_METERS,
                (end.latitude - start.latitude) * DEGREES_TO_RADIANS * EARTH_RADIUS_METERS,
            )
        }

        fun turnInstruction(step: NavigationStep): String {
            val modifier = step.maneuverModifier
            val turn = when (modifier) {
                "left" -> "Поверните налево"
                "right" -> "Поверните направо"
                "sharp left" -> "Резко поверните налево"
                "sharp right" -> "Резко поверните направо"
                "slight left" -> "Держитесь левее"
                "slight right" -> "Держитесь правее"
                else -> "Продолжайте движение прямо"
            }
            val instruction = when {
                modifier == "uturn" -> "Развернитесь"
                step.maneuverType in setOf("roundabout", "rotary", "roundabout turn") ->
                    step.exit?.takeIf { it > 0 }?.let { "На круговом движении выберите съезд номер $it" }
                        ?: "Въезжайте на круговое движение"
                step.maneuverType in setOf("exit roundabout", "exit rotary") -> "Съезжайте с кругового движения"
                step.maneuverType == "off ramp" -> when {
                    modifier?.endsWith("left") == true -> "Съезжайте налево"
                    modifier?.endsWith("right") == true -> "Съезжайте направо"
                    else -> "На ближайшем съезде покиньте дорогу"
                }
                step.maneuverType == "fork" || step.maneuverType == "merge" -> when {
                    modifier?.endsWith("left") == true -> "Держитесь левее"
                    modifier?.endsWith("right") == true -> "Держитесь правее"
                    else -> turn
                }
                else -> turn
            }
            val road = step.name.ifBlank { step.roadRef.orEmpty() }.trim()
            return if (road.isBlank()) instruction else "$instruction. Далее — $road"
        }
    }
}
