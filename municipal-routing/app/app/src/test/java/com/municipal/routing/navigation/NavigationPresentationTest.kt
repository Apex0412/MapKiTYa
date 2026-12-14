package com.municipal.routing.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavigationPresentationTest {
    private fun point(east: Double, north: Double = 0.0) =
        NavigationPoint(north / 111_195.08, east / 111_195.08)

    private fun leg(start: Double, end: Double, duration: Double, kind: NavigationLegKind): NavigationLeg {
        val line = listOf(point(start), point(end))
        return NavigationLeg(kind, 0, line, listOf(NavigationStep("", "depart", null, line.first(), line,
            end - start, duration)), end - start, duration)
    }

    private val approach = leg(0.0, 100.0, 10.0, NavigationLegKind.APPROACH)
    private val work = leg(100.0, 200.0, 100.0, NavigationLegKind.WORK)
    private val plan = NavigationPlan.fromLegs(listOf(approach, work))

    @Test fun courtyardPreviewsOnlyTheRoadEntranceAndExitsOnce() {
        val gate = RoadEntry(plan, point(0.0, 32.0))
        val preview = gate.preview(point(0.0, 30.0))!!
        assertEquals(30.0, preview.meters, 0.1)
        assertEquals(point(0.0), preview.point)
        assertEquals(90f, preview.bearing!!, 0.01f)
        assertNull(gate.preview(point(0.0, 10.0)))
        assertNull(gate.preview(point(0.0, 30.0)))
    }

    @Test fun distantStartNeverPullsTheDriverOntoARoadOrBackFromAnExit() {
        val gate = RoadEntry(plan, point(0.0, 75.0))
        assertNull(gate.preview(point(0.0, 72.0))!!.point)
        assertNull(gate.preview(point(45.0, 75.0)))
        assertNull(RoadEntry(plan, point(0.0)).preview(point(0.0, 40.0)))
        assertNull(RoadEntry(plan.withoutApproach(), point(100.0, 30.0)).preview(point(100.0, 30.0)))
    }

    @Test fun timeFollowsEachLegAndStopsAtAnUnverifiedGap() {
        assertEquals(110.0, plan.secondsLeft(0.0), 0.01)
        assertEquals(100.0, plan.secondsLeft(100.0), 0.01)
        assertEquals(50.0, plan.secondsLeft(150.0), 0.01)
        assertEquals(0.0, plan.secondsLeft(300.0), 0.01)
        val gap = NavigationPlan.fromLegs(listOf(approach, leg(130.0, 200.0, 10.0, NavigationLegKind.WORK)))
        assertEquals(10.0, gap.secondsLeft(0.0), 0.01)
    }
}
