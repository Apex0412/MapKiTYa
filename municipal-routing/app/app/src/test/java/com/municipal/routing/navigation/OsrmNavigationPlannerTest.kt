package com.municipal.routing.navigation

import com.google.gson.Gson
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OsrmNavigationPlannerTest {
    private val gson = Gson()

    @Test
    fun plansRealWorkTransfersAndAnIndependentApproach() = runBlocking {
        val work = listOf(listOf(point(37.0), point(37.0006)), listOf(point(37.0012), point(37.0018)))
        val requests = mutableListOf<Request>()
        val planner = fixture { request, points ->
            requests.add(request)
            answer(points)
        }
        val plan = planner.planWork(work)
        assertTrue(plan.isComplete)
        assertEquals(listOf(NavigationLegKind.WORK, NavigationLegKind.TRANSFER, NavigationLegKind.WORK), plan.legs.map { it.kind })
        assertEquals(work.first().first(), plan.start)
        assertEquals(3, requests.size)
        assertTrue(requests.all { it.url.encodedPath.startsWith("/osm/route/v1/driving/") })
        assertTrue(requests.all { it.url.queryParameter("steps") == "true" && it.url.queryParameter("geometries") == "geojson" })
        assertTrue(requests.all { it.url.queryParameter("waypoints") == "0;${coordinates(it).lastIndex}" })
        val firstStep = plan.steps.first()
        assertEquals("Test street", firstStep.name)
        assertEquals("Test street · A1", firstStep.roadText)
        assertEquals("depart", firstStep.maneuverType)
        assertEquals(90, firstStep.bearingAfter)
        assertTrue(plan.durationSeconds > 0 && plan.distanceMeters > 0)

        val origin = point(36.9990)
        val withApproach = plan.withApproach(planner.approach(origin, requireNotNull(plan.start)))
        assertEquals(NavigationLegKind.APPROACH, withApproach.legs.first().kind)
        assertEquals(origin, withApproach.legs.first().geometry.first())
        assertTrue(withApproach.legs[1].startOffsetMeters > 0)
        assertEquals(plan, withApproach.withoutApproach())
        assertNull(planner.approach(origin, origin))
        assertEquals(4, requests.size)
        val remaining = withApproach.remainingFromLeg(3)
        assertEquals(1, remaining.legs.size)
        assertEquals(0.0, remaining.legs.single().startOffsetMeters, 0.001)
        assertEquals(work.last().first(), remaining.start)
    }

    @Test
    fun retainsRawWorkWhenRoutingInViableDirection() = runBlocking {
        val line = listOf(point(37.0), point(37.0008))
        val planner = fixture { _, shape -> if (shape.first() == line.first()) noRoute() else answer(shape) }
        val plan = planner.planWork(listOf(line))
        assertTrue(plan.isComplete)
        assertEquals(line, plan.legs.single().assignedGeometry)
        assertEquals(line.last(), plan.start)
        assertEquals(line.first(), plan.legs.single().geometry.last())
    }

    @Test
    fun verifiesReverseGeometryAndReadsSeparateReturnManeuvers() = runBlocking {
        val line = listOf(point(37.0), point(37.0008))
        val planner = fixture { _, shape -> answer(shape) }
        val outbound = planner.planWork(listOf(line))
        val returnPlan = planner.planWork(listOf(line), returning = true, outbound = outbound)
        assertTrue(returnPlan.returning)
        assertTrue(returnPlan.isComplete)
        assertEquals(outbound.legs.single().geometry.asReversed(), returnPlan.legs.single().geometry)
        assertEquals(outbound.legs.single().geometry.last(), returnPlan.steps.first().maneuverLocation)
        assertEquals(270, returnPlan.steps.first().bearingAfter)
        assertEquals(line, returnPlan.legs.single().assignedGeometry)
    }

    @Test
    fun leavesBlockedReturnWithoutInventedManeuvers() = runBlocking {
        val line = listOf(point(37.0), point(37.0008))
        val planner = fixture { _, shape ->
            if (shape.first() == line.first()) answer(shape)
            else answer(listOf(shape.first(), NavigationPoint(55.001, 37.0004), shape.last()))
        }
        val outbound = planner.planWork(listOf(line))
        val returning = planner.planWork(listOf(line), returning = true, outbound = outbound)
        assertFalse(returning.isComplete)
        assertEquals(listOf(0), returning.unmatchedWorkIndices)
        assertTrue(returning.steps.isEmpty())
        assertEquals(line.asReversed(), returning.legs.single().geometry)
    }

    @Test
    fun keepsMissingTransferInTheLegSequenceForGuidance() = runBlocking {
        val work = listOf(listOf(point(37.0), point(37.0006)), listOf(point(37.0012), point(37.0018)))
        val planner = fixture { request, shape ->
            if (request.url.queryParameter("radiuses") == "30;30") noRoute() else answer(shape)
        }
        val plan = planner.planWork(work)
        assertEquals(1, plan.missingTransfers)
        assertEquals(NavigationLegKind.TRANSFER, plan.legs[1].kind)
        assertFalse(plan.legs[1].isRouted)
        assertTrue(plan.legs[1].geometry.isEmpty())
        assertTrue(plan.legs[1].steps.isEmpty())
        assertEquals(plan.legs[0].endOffsetMeters, plan.legs[2].startOffsetMeters, 0.001)
    }

    @Test
    fun disconnectedRoutedLegsStopGuidanceAndRetainTheirOriginalGeometry() {
        val first = routedLeg(NavigationLegKind.WORK, 0, listOf(point(37.0), point(37.001)))
        val nearby = routedLeg(NavigationLegKind.WORK, 1, listOf(point(37.00107), point(37.002)))
        val separated = routedLeg(NavigationLegKind.WORK, 1, listOf(point(37.0014), point(37.002)))
        assertTrue(navigationDistance(first.geometry.last(), nearby.geometry.first()) < 5.0)
        assertTrue(NavigationPlan.fromLegs(listOf(first, nearby)).isComplete)

        val plan = NavigationPlan.fromLegs(listOf(first, separated))
        assertTrue(plan.hasDiscontinuousJoin)
        assertFalse(plan.isComplete)
        assertEquals(1, plan.missingTransfers)
        assertEquals(NavigationLegKind.TRANSFER, plan.legs[1].kind)
        assertTrue(plan.legs[1].geometry.isEmpty())
        assertTrue(plan.legs[1].steps.isEmpty())
        assertEquals(listOf(first.geometry, separated.geometry), plan.legs.filter { it.isRouted }.map { it.geometry })
        assertEquals(plan.legs[0].endOffsetMeters, plan.legs[2].startOffsetMeters, 0.001)

        val guidance = NavigationGuidance(plan)
        guidance.update(first.geometry.last(), 3.0, 1_000)
        val stopped = guidance.update(first.geometry.last(), 3.0, 2_000)
        assertTrue(stopped.blockedByUnmatchedRoute)
        assertNull(stopped.nextManeuverId)
        assertFalse(stopped.arrived)
    }

    @Test
    fun removesObsoleteApproachBreakAndKeepsExplicitlySelectedBreakInSuffix() {
        val work = routedLeg(NavigationLegKind.WORK, 0, listOf(point(37.0014), point(37.002)))
        val base = NavigationPlan.fromLegs(listOf(work))
        val bad = routedLeg(NavigationLegKind.APPROACH, null, listOf(point(37.0), point(37.001)))
        val fixed = routedLeg(NavigationLegKind.APPROACH, null, listOf(point(37.0), work.geometry.first()))
        val withBreak = base.withApproach(bad)

        assertTrue(withBreak.hasDiscontinuousJoin)
        assertEquals(base, withBreak.withoutApproach())
        assertTrue(withBreak.withApproach(fixed).isComplete)
        assertEquals(withBreak, withBreak.remainingFromLeg(0))
        val atBreak = withBreak.remainingFromLeg(1).withoutApproach()
        assertFalse(atBreak.isComplete)
        assertFalse(atBreak.legs.first().isRouted)
        assertEquals(work.geometry, atBreak.legs.last().geometry)
        assertEquals(base, withBreak.remainingFromLeg(2))
    }

    @Test
    fun recognizesAndRecreatesHiddenJoinBreakFromOldCachedRoute() = runBlocking {
        val first = routedLeg(NavigationLegKind.WORK, 0, listOf(point(37.0), point(37.001)))
        val second = routedLeg(NavigationLegKind.WORK, 1, listOf(point(37.0014), point(37.002)))
        val work = listOf(first.geometry, second.geometry)
        val cached = gson.toJsonTree(NavigationPlan.fromLegs(emptyList())).asJsonObject.apply {
            add("legs", gson.toJsonTree(listOf(first, second)))
        }
        val old = gson.fromJson(cached, NavigationPlan::class.java)
        assertTrue(old.hasDiscontinuousJoin)
        assertFalse(old.isComplete)
        assertEquals(1, old.missingTransfers)

        val returning = fixture { _, shape -> answer(shape) }.planWork(work, returning = true, outbound = old)
        assertTrue(returning.hasDiscontinuousJoin)
        assertFalse(returning.isComplete)
        assertEquals(1, returning.missingTransfers)
        assertEquals(listOf(second.geometry.asReversed(), first.geometry.asReversed()),
            returning.legs.filter { it.isRouted }.map { it.geometry })
        assertFalse(returning.legs[1].isRouted)
    }

    @Test
    fun stopsRetryingIfTheRouterIsOfflineAndKeepsEveryAssignedLine() = runBlocking {
        var requests = 0
        val work = listOf(listOf(point(37.0), point(37.0006)), listOf(point(37.0012), point(37.0018)))
        val planner = fixture { _, _ ->
            requests++
            error("This fixture must represent an unavailable endpoint")
        }
        val unavailable = OsrmNavigationPlanner("https://router.invalid", OkHttpClient.Builder()
            .addInterceptor { requests++; throw IOException("Synthetic timeout") }.build())
        val plan = unavailable.planWork(work)
        assertEquals(1, requests)
        assertFalse(plan.isComplete)
        assertEquals(listOf(0, 1), plan.unmatchedWorkIndices)
        assertEquals(work, plan.legs.mapNotNull { it.assignedGeometry })
        assertEquals(1, plan.missingTransfers)
        assertTrue(plan.steps.isEmpty())
        assertTrue(runCatching { planner.approach(NavigationPoint(Double.NaN, 0.0), point(37.0)) }.isFailure)
        assertEquals(1, requests)
    }

    private fun fixture(reply: (Request, List<NavigationPoint>) -> Pair<Int, String>): OsrmNavigationPlanner {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (status, body) = reply(request, coordinates(request))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return OsrmNavigationPlanner("https://router.invalid/osm/", http)
    }

    private fun coordinates(request: Request): List<NavigationPoint> = request.url.pathSegments.last().split(';').map { pair ->
        val (lon, lat) = pair.split(',').map(String::toDouble)
        NavigationPoint(lat, lon)
    }

    private fun noRoute(): Pair<Int, String> = 400 to """{"code":"NoRoute"}"""

    private fun answer(points: List<NavigationPoint>): Pair<Int, String> {
        val geometry = mapOf("type" to "LineString", "coordinates" to points.map(::wire))
        val meters = points.zipWithNext(::navigationDistance).sum()
        val departure = mapOf("type" to "depart", "location" to wire(points.first()),
            "bearing_after" to if (points.first().longitude < points.last().longitude) 90 else 270)
        val arrival = mapOf("type" to "arrive", "location" to wire(points.last()))
        val steps = listOf(
            mapOf("name" to "Test street", "ref" to "A1", "distance" to meters, "duration" to meters / 8,
                "geometry" to geometry, "maneuver" to departure),
            mapOf("name" to "Test street", "distance" to 0, "duration" to 0,
                "geometry" to mapOf("type" to "LineString", "coordinates" to listOf(wire(points.last()))),
                "maneuver" to arrival),
        )
        val route = mapOf("geometry" to geometry, "distance" to meters, "duration" to meters / 8,
            "legs" to listOf(mapOf("steps" to steps)))
        return 200 to gson.toJson(mapOf("code" to "Ok", "routes" to listOf(route)))
    }

    private fun point(longitude: Double) = NavigationPoint(55.0, longitude)

    private fun wire(point: NavigationPoint) = listOf(point.longitude, point.latitude)

    private fun routedLeg(kind: NavigationLegKind, workIndex: Int?, geometry: List<NavigationPoint>): NavigationLeg {
        val meters = geometry.zipWithNext(::navigationDistance).sum()
        val step = NavigationStep("Рабочая дорога", "turn", "right", geometry.first(), geometry, meters, meters / 8)
        return NavigationLeg(kind, workIndex, geometry, listOf(step), meters, meters / 8,
            assignedGeometry = geometry.takeIf { kind == NavigationLegKind.WORK })
    }
}
