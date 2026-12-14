package com.municipal.routing.worker

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sign

internal data class CoveredRange(val start: Int, val end: Int) {
    fun wire(): List<Int> = listOf(start, end)

    companion object {
        fun parse(raw: List<Int>): CoveredRange? {
            if (raw.size != 2 || raw[0] < 0 || raw[1] > FULL_COVERAGE || raw[0] >= raw[1]) return null
            return CoveredRange(raw[0], raw[1])
        }
    }
}

internal const val FULL_COVERAGE = 10_000

internal fun mergeCoverage(ranges: List<CoveredRange>): List<CoveredRange> {
    val result = mutableListOf<CoveredRange>()
    for (range in ranges.sortedBy(CoveredRange::start)) {
        val previous = result.lastOrNull()
        if (previous != null && range.start <= previous.end) {
            result[result.lastIndex] = CoveredRange(previous.start, maxOf(range.end, previous.end))
        } else {
            result += range
        }
    }
    return result
}

internal data class GpsFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val elapsedNanos: Long,
)

/** Measures actual motion against canonical work geometry, excluding generated transfers. */
internal class WorkCoverage(features: List<JsonObject>) {
    private data class Coordinate(val lat: Double, val lon: Double)
    private data class Section(val line: Int, val start: Coordinate, val end: Coordinate, val offset: Double, val length: Double)
    private data class Projection(val line: Int, val offset: Double, val distance: Double)
    private data class Match(val fix: GpsFix, val projection: Projection)
    private data class Movement(val start: Double, val end: Double, val direction: Double)

    private val sections: List<Section>
    private val totalLength: Double
    private var baseline: Match? = null
    private var previousMovement: Movement? = null

    init {
        var offset = 0.0
        val assignedLines = features.flatMap(::workLines)
        sections = buildList {
            assignedLines.forEachIndexed { line, coordinates ->
                coordinates.zipWithNext().forEach { (start, end) ->
                    val length = distance(start, end)
                    if (length > 0.05) {
                        add(Section(line, start, end, offset, length))
                        offset += length
                    }
                }
            }
        }
        totalLength = offset
    }

    val hasWork: Boolean get() = sections.isNotEmpty()

    fun resetMotion() {
        baseline = null
        previousMovement = null
    }

    fun measure(fix: GpsFix): CoveredRange? {
        if (!fix.accuracyMeters.isFinite() || fix.accuracyMeters !in 0f..22f ||
            fix.latitude !in -90.0..90.0 || fix.longitude !in -180.0..180.0
        ) {
            resetMotion()
            return null
        }
        val projection = project(fix) ?: run {
            resetMotion()
            return null
        }
        val current = Match(fix, projection)
        val previous = baseline ?: run {
            baseline = current
            return null
        }
        if (fix.elapsedNanos <= previous.fix.elapsedNanos) return null

        val seconds = (fix.elapsedNanos - previous.fix.elapsedNanos) / 1_000_000_000.0
        if (seconds > 18 || projection.line != previous.projection.line) {
            baseline = current
            previousMovement = null
            return null
        }

        val change = projection.offset - previous.projection.offset
        val distance = distance(Coordinate(previous.fix.latitude, previous.fix.longitude), Coordinate(fix.latitude, fix.longitude))
        val movementFloor = maxOf(4.0, (previous.fix.accuracyMeters + fix.accuracyMeters) * 0.34)
        if (distance < movementFloor) return null
        baseline = current

        val along = abs(change)
        val sideslip = abs(projection.distance - previous.projection.distance)
        if (distance / seconds > 36 || along < distance * 0.65 || along > distance * 1.65 || sideslip > distance * 0.55) {
            previousMovement = null
            return null
        }

        val leg = Movement(previous.projection.offset, projection.offset, sign(change))
        val prior = previousMovement
        previousMovement = leg
        if (prior == null || prior.direction != leg.direction) return null

        val from = floor(minOf(prior.start, leg.end) / totalLength * FULL_COVERAGE).toInt().coerceIn(0, FULL_COVERAGE)
        val to = floor(maxOf(prior.start, leg.end) / totalLength * FULL_COVERAGE).toInt().coerceIn(0, FULL_COVERAGE)
        return if (to > from) CoveredRange(from, to) else null
    }

    private fun project(fix: GpsFix): Projection? {
        val limit = (fix.accuracyMeters * 0.8 + 6.0).coerceIn(8.0, 18.0)
        val longitudeScale = METERS_PER_DEGREE * cos(fix.latitude * PI / 180.0)
        val candidates = mutableListOf<Projection>()
        for (section in sections) {
            val fromY = (section.start.lat - fix.latitude) * METERS_PER_DEGREE
            val toY = (section.end.lat - fix.latitude) * METERS_PER_DEGREE
            if (minOf(fromY, toY) > limit || maxOf(fromY, toY) < -limit) continue
            val fromX = longitudeDelta(section.start.lon - fix.longitude) * longitudeScale
            val spanX = longitudeDelta(section.end.lon - section.start.lon) * longitudeScale
            val toX = fromX + spanX
            if (minOf(fromX, toX) > limit || maxOf(fromX, toX) < -limit) continue
            val spanY = toY - fromY
            val spanSquared = spanX * spanX + spanY * spanY
            if (spanSquared <= 0.0) continue
            val fraction = (-(fromX * spanX + fromY * spanY) / spanSquared).coerceIn(0.0, 1.0)
            val offset = section.offset + section.length * fraction
            val separation = hypot(fromX + fraction * spanX, fromY + fraction * spanY)
            if (separation <= limit) candidates += Projection(section.line, offset, separation)
        }
        val closest = candidates.minByOrNull(Projection::distance) ?: return null
        return closest.takeUnless {
            candidates.any { candidate ->
                (candidate.line != closest.line || abs(candidate.offset - closest.offset) > 26.0) &&
                    candidate.distance <= closest.distance + 4.0
            }
        }
    }

    private fun workLines(feature: JsonObject): List<List<Coordinate>> {
        val geometry = feature.get("geometry")?.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: return emptyList()
        val coordinates = geometry.get("coordinates")?.array() ?: return emptyList()
        return when (geometry.get("type")?.asString) {
            "LineString" -> listOf(line(coordinates))
            "MultiLineString" -> coordinates.mapNotNull { it.array() }.map(::line)
            "Polygon" -> listOf(line(coordinates.firstOrNull()?.array()))
            "MultiPolygon" -> coordinates.mapNotNull { it.array() }.map { line(it.firstOrNull()?.array()) }
            else -> emptyList()
        }
    }

    private fun line(array: JsonArray?): List<Coordinate> = array?.mapNotNull { element ->
        val pair = element.array()?.takeIf { it.size() >= 2 } ?: return@mapNotNull null
        val lon = pair[0].let { runCatching { it.asDouble }.getOrNull() } ?: return@mapNotNull null
        val lat = pair[1].let { runCatching { it.asDouble }.getOrNull() } ?: return@mapNotNull null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return@mapNotNull null
        Coordinate(lat, lon)
    }.orEmpty()

    private fun JsonElement.array(): JsonArray? = takeIf(JsonElement::isJsonArray)?.asJsonArray

    private fun longitudeDelta(delta: Double): Double = when {
        delta > 180 -> delta - 360
        delta < -180 -> delta + 360
        else -> delta
    }

    private fun distance(a: Coordinate, b: Coordinate): Double = METERS_PER_DEGREE * hypot(
        b.lat - a.lat,
        longitudeDelta(b.lon - a.lon) * cos((a.lat + b.lat) * PI / 360.0),
    )

    private companion object {
        const val METERS_PER_DEGREE = PI * 6_371_008.8 / 180.0
    }
}
