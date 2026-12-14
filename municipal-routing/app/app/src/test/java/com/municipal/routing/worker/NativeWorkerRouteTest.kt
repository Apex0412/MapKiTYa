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
import org.junit.Assert.fail
import org.junit.Test

class NativeWorkerRouteTest {
    @Test
    fun preservesEveryWorkingPointAndRoutesOnlyTheGap() = runBlocking {
        val first = listOf(point(1.0), point(1.1), point(1.2))
        val adjoining = listOf(point(1.2), point(1.3))
        val separated = listOf(point(1.5), point(1.4))
        val work = listOf(first, adjoining, separated)
        val requested = mutableListOf<Pair<WorkerRoutePoint, WorkerRoutePoint>>()
        val nativeTransfer = listOf(point(1.301), point(1.33), point(1.497))

        val route = buildWorkerRoute(work) { from, to ->
            requested.add(from to to)
            nativeTransfer
        }

        assertEquals(listOf(adjoining.last() to separated.first()), requested)
        assertEquals(listOf(first, adjoining, nativeTransfer, separated), route.sections.map { it.points })
        assertEquals(listOf(false, false, true, false), route.sections.map { it.transfer })
        assertTrue(route.matches(work))
        assertFalse(route.matches(work.reversed()))
        assertFalse(NativeWorkerRoute(route.sections.filterNot { it.transfer }).matches(work))

        val outbound = route.features(returning = false)
        val returned = route.features(returning = true)
        assertEquals(outbound.map(::kind).reversed(), returned.map(::kind))
        assertEquals(
            outbound.map(::coordinates).reversed().map { it.reversed() },
            returned.map(::coordinates),
        )
    }

    @Test
    fun skipsNativeRouterWhenWholeTaskIsContinuous() = runBlocking {
        val work = listOf(listOf(point(1.0), point(1.1)), listOf(point(1.1), point(1.2)))
        val route = buildWorkerRoute(work) { _, _ -> error("Connected lines should not use MapKit") }
        assertTrue(route.matches(work))
        assertFalse(route.sections.any { it.transfer })
    }

    @Test
    fun doesNotCreateStraightLineWhenTheProviderCannotRoute() = runBlocking {
        val work = listOf(listOf(point(1.0), point(1.1)), listOf(point(1.15), point(1.2)))
        try {
            buildWorkerRoute(work) { _, _ -> emptyList() }
            fail("Expected an unavailable route")
        } catch (expected: IOException) {
            assertEquals("No usable driving route", expected.message)
        }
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
