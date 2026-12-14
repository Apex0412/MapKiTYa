package com.municipal.routing.worker

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeWorkerRouteTest {
    @Test
    fun requestsDrivingForAllWorkingLinesAndBetweenOnlySeparatedEnds() = runBlocking {
        val first = listOf(point(1.0), point(1.1), point(1.2))
        val adjoining = listOf(point(1.2), point(1.3))
        val separated = listOf(point(1.5), point(1.4))
        val work = listOf(first, adjoining, separated)
        val requested = mutableListOf<Pair<WorkerRoutePoint, WorkerRoutePoint>>()
        val nativeTransfer = listOf(point(1.301), point(1.33), point(1.497))

        val matched = mutableListOf<List<WorkerRoutePoint>>()
        val route = buildWorkerRoute(work, connect = { from, to ->
            requested.add(from to to)
            listOf(from, point(1.33), to)
        }, match = { line ->
            matched.add(line)
            line
        })

        assertEquals(listOf(adjoining.last() to separated.first()), requested)
        assertEquals(work, matched)
        assertEquals(listOf(first, adjoining, listOf(adjoining.last(), nativeTransfer[1], separated.first()), separated),
            route.sections.map { it.points })
        assertEquals(listOf(false, false, true, false), route.sections.map { it.transfer })
        assertEquals(first.first(), route.start(returning = false))
        assertEquals(separated.last(), route.start(returning = true))
        assertTrue(route.matches(work))
        assertFalse(route.matches(work.asReversed()))
        assertFalse(NativeWorkerRoute(route.sections.filterNot { it.transfer }).matches(work))

        val outbound = route.features(returning = false)
        val returned = route.features(returning = true)
        assertEquals(outbound.map(::kind).asReversed(), returned.map(::kind))
        assertEquals(
            outbound.map(::coordinates).asReversed().map { it.asReversed() },
            returned.map(::coordinates),
        )
    }

    @Test
    fun buildsWorkingLinesEvenWhenNoTransferIsNeeded() = runBlocking {
        val work = listOf(listOf(point(1.0), point(1.1)), listOf(point(1.1), point(1.2)))
        var calls = 0
        val route = buildWorkerRoute(work, connect = { _, _ -> error("Connected lines need no transfer") }, match = {
            calls++
            it
        })
        assertEquals(2, calls)
        assertTrue(route.matches(work))
        assertFalse(route.sections.any { it.transfer })
    }

    @Test
    fun partialFailureKeepsRawAssignmentWithoutMakingItLookRouted() = runBlocking {
        val work = listOf(listOf(point(1.0), point(1.001)), listOf(point(1.0015), point(1.002)))
        val route = buildWorkerRoute(work, connect = { _, _ -> throw IOException("No connecting road") }, match = {
            if (it == work[0]) it else listOf(it.first(), WorkerRoutePoint(1.002, 55.003), it.last())
        })
        assertEquals(1, route.unmatchedWork)
        assertEquals(1, route.missingTransfers)
        assertFalse(route.isComplete)
        assertEquals(listOf("work", "work_unmatched"), route.features(returning = false).map(::kind))
        assertEquals(work, route.sections.map { it.points })
        assertFalse(route.matches(work))
    }

    @Test
    fun triesReversedDirectionWithoutChangingTheAssignedLineOrItsOrder() = runBlocking {
        val first = listOf(point(1.0), point(1.0005), point(1.001))
        val second = listOf(point(1.0015), point(1.002))
        val work = listOf(first, second)
        val attempted = mutableListOf<List<WorkerRoutePoint>>()
        val transfers = mutableListOf<Pair<WorkerRoutePoint, WorkerRoutePoint>>()
        val reversePath = first.asReversed().map { it.copy(latitude = it.latitude + 0.00001) }
        val route = buildWorkerRoute(work, connect = { from, to ->
            transfers.add(from to to)
            listOf(from, to)
        }, match = { direction ->
            attempted.add(direction)
            when (direction) {
                first -> emptyList()
                first.asReversed() -> reversePath
                else -> direction
            }
        })

        assertEquals(listOf(first, first.asReversed(), second), attempted)
        assertEquals(listOf(reversePath.last() to second.first()), transfers)
        assertEquals(work, route.sections.filterNot { it.transfer }.map { it.assigned })
        assertEquals(reversePath.first(), route.start(returning = false))
        assertEquals(second.last(), route.start(returning = true))
        assertTrue(route.isComplete)
        assertTrue(route.matches(work))
        assertTrue(route.features(returning = false).first().getAsJsonObject("properties").get("work_reversed").asBoolean)
        val restored = Gson().fromJson(Gson().toJson(route), NativeWorkerRoute::class.java)
        assertTrue(restored.matches(work))
        assertEquals(route.features(returning = true), restored.features(returning = true))
    }

    @Test
    fun validatesOffsetRoadButRejectsDetourCornerCutAndWrongDirection() {
        val a = point(1.0)
        val b = point(1.001)
        val c = WorkerRoutePoint(1.001, 55.001)
        val work = listOf(a, b, c)
        val close = work.map { it.copy(latitude = it.latitude + 0.000025) }
        assertTrue(followsWork(work, close))
        assertFalse(followsWork(work, listOf(a, c)))
        assertFalse(followsWork(work, listOf(a, WorkerRoutePoint(1.0003, 54.9994), b, c)))
        assertFalse(followsWork(work, work.asReversed()))
        assertFalse(followsWork(work, listOf(a, b, a, b, c)))
    }

    @Test
    fun keepsWaypointBoundAndOrderedEndpoints() {
        val line = (0..200).map { point(1.0 + it / 1000.0) }
        val points = workWaypoints(line)
        assertEquals(24, points.size)
        assertEquals(line.first(), points.first())
        assertEquals(line.last(), points.last())
        assertTrue(points.zipWithNext().all { (a, b) -> a.longitude < b.longitude })
        val short = listOf(point(1.0), point(1.0001), point(1.0002))
        assertEquals(short, workWaypoints(short))
        val closed = listOf(point(1.0), WorkerRoutePoint(1.0001, 55.0001), point(1.0))
        assertEquals(closed, workWaypoints(closed))
    }

    @Test
    fun retriesFewerAnchorsWhenDenseWaypointsSendDrivingOffTheAssignedRoad() = runBlocking {
        val work = (0..8).map { index -> point(1.0 + index * 0.00025) }
        val offRoad = listOf(work.first(), WorkerRoutePoint(1.001, 55.0006), work.last())
        val requests = mutableListOf<List<WorkerRoutePoint>>()
        val route = matchWithWorkAnchors(work) { anchors ->
            requests.add(anchors)
            if (anchors.size == 2) listOf(offRoad, work) else listOf(offRoad)
        }

        assertEquals(listOf(9, 3, 2), requests.map { it.size })
        assertTrue(requests.all { it.first() == work.first() && it.last() == work.last() })
        assertEquals(work[4], requests[1][1])
        assertEquals(work, route)
        assertFalse(followsWork(work, offRoad))
    }

    @Test
    fun stopsTryingAlternateAnchorsAsSoonAsARouteFitsTheWork() = runBlocking {
        val work = (0..8).map { index -> point(1.0 + index * 0.00025) }
        var attempts = 0
        val route = matchWithWorkAnchors(work) {
            attempts++
            listOf(work.asReversed(), work)
        }
        assertEquals(1, attempts)
        assertEquals(work, route)
    }

    @Test
    fun boundsAssignmentRequestsWithoutDiscardingWork() = runBlocking {
        val work = (0..80).map { index -> listOf(point(1.0 + index * 0.0003), point(1.0 + (index + 1) * 0.0003)) }
        var calls = 0
        val route = buildWorkerRoute(work, connect = { _, _ -> error("No gap") }, match = {
            calls++
            it
        })
        assertEquals(64, calls)
        assertEquals(17, route.unmatchedWork)
        assertEquals(81, route.sections.size)
        assertEquals(work, route.sections.map { it.assigned })
    }

    @Test
    fun readsLineAndMultiLineInStoredOrderWithoutReorienting() {
        val features = Gson().fromJson("""[
            {"geometry":{"type":"MultiLineString","coordinates":[[[1.2,55],[1.1,55]],[[1.3,55],[1.4,55]]]}},
            {"geometry":{"type":"LineString","coordinates":[[1.7,55],[1.6,55]]}},
            {"geometry":{"type":"Point","coordinates":[1.9,55]}}
        ]""", JsonArray::class.java).map { it.asJsonObject }

        assertTrue(hasWorkerLines(features))
        assertEquals(
            listOf(listOf(point(1.2), point(1.1)), listOf(point(1.3), point(1.4)), listOf(point(1.7), point(1.6))),
            workerLines(features),
        )
        val invalid = Gson().fromJson(
            """{"geometry":{"type":"LineString","coordinates":[[1,200],[1,55]]}}""",
            JsonObject::class.java,
        )
        assertNull(workerLines(features + invalid))
    }

    private fun point(longitude: Double) = WorkerRoutePoint(longitude, 55.0)

    private fun kind(feature: JsonObject) = feature.getAsJsonObject("properties").get("kind").asString

    private fun coordinates(feature: JsonObject) =
        feature.getAsJsonObject("geometry").getAsJsonArray("coordinates").toList()
}
