package com.municipal.routing.navigation

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** An OSRM road entrance may lie outside a courtyard. Preview its heading before guidance starts. */
internal class RoadEntry(plan: NavigationPlan, private val origin: NavigationPoint) {
    private val approach = plan.legs.firstOrNull()?.takeIf { it.kind == NavigationLegKind.APPROACH && it.isRouted }
    private val start = approach?.geometry?.firstOrNull()
    private val toward = start?.let { first -> approach?.geometry?.firstOrNull { navigationDistance(first, it) >= 1.0 } }
    private var waiting = start != null && navigationDistance(origin, start) > 20.0

    data class Preview(val meters: Double, val point: NavigationPoint?, val bearing: Float?)

    fun preview(fix: NavigationPoint): Preview? {
        if (!waiting || start == null || toward == null) return null
        val meters = navigationDistance(fix, start)
        // Release permanently on reaching the road, or when moving away from the departure area.
        if (meters <= 19.0 || navigationDistance(origin, fix) > 24.0) {
            waiting = false
            return null
        }
        if (meters > 45.0) return Preview(meters, null, null)
        return Preview(meters, start, headingTo(start, toward))
    }
}

internal fun headingTo(start: NavigationPoint, toward: NavigationPoint): Float {
    val lat = Math.toRadians(start.latitude)
    val end = Math.toRadians(toward.latitude)
    val lon = Math.toRadians(toward.longitude - start.longitude)
    val heading = atan2(sin(lon) * cos(end), cos(lat) * sin(end) - sin(lat) * cos(end) * cos(lon))
    return ((Math.toDegrees(heading) + 360.0) % 360.0).toFloat()
}

internal fun NavigationLeg.traveledFraction(offset: Double): Double {
    val length = endOffsetMeters - startOffsetMeters
    return if (length > 0.0) ((offset - startOffsetMeters) / length).coerceIn(0.0, 1.0) else 0.0
}

/** Count only the navigable prefix and weight each leg by its own travel time. */
internal fun NavigationPlan.secondsLeft(offset: Double): Double {
    var seconds = 0.0
    for (leg in legs) {
        if (!leg.isRouted) break
        seconds += leg.durationSeconds * (1.0 - leg.traveledFraction(offset))
    }
    return seconds
}
