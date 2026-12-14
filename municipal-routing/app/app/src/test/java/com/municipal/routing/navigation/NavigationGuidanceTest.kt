package com.municipal.routing.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationGuidanceTest {
    @Test
    fun reportsTheNextOrderedTurnAndConfirmsArrivalWithTwoFixes() {
        val start = point(0.0)
        val bend = point(100.0)
        val end = point(100.0, -80.0)
        val geometry = listOf(start, bend, end)
        val route = NavigationPlan.fromLegs(listOf(work(geometry, listOf(
            step("depart", listOf(start, bend)),
            step("turn", listOf(bend, end), modifier = "right", name = "Рабочая улица"),
            step("arrive", listOf(end)),
        ))))
        val guidance = NavigationGuidance(route)

        val firstFix = guidance.update(point(20.0), 5.0, 1_000)
        assertEquals("0:1", firstFix.nextManeuverId)
        assertEquals(80.0, firstFix.distanceToManeuverMeters!!, 0.1)
        assertEquals("Поверните направо. Далее — Рабочая улица", firstFix.instruction)
        guidance.update(point(58.0), 5.0, 3_000)
        guidance.update(point(98.0), 5.0, 5_000)
        val passed = guidance.update(point(100.0, -20.0), 5.0, 7_000)
        assertNull(passed.nextManeuverId)
        assertEquals(120.0, passed.confirmedDistanceMeters, 0.1)
        assertEquals(60.0, passed.remainingDistanceMeters, 0.1)
        guidance.update(point(100.0, -50.0), 5.0, 9_000)
        assertFalse(guidance.update(end, 5.0, 11_000).arrived)
        val arrived = guidance.update(end, 5.0, 12_000)
        assertTrue(arrived.arrived)
        assertEquals("Вы прибыли", arrived.instruction)
        assertEquals(0.0, arrived.remainingDistanceMeters, 0.01)
    }

    @Test
    fun staysOnTheEarlierPassThroughAnIntersectionAndNeverRewinds() {
        val crossing = point(0.0)
        val loop = listOf(point(-60.0), crossing, point(60.0), point(60.0, 80.0), point(0.0, 80.0), crossing, point(-60.0))
        val guidance = NavigationGuidance(NavigationPlan.fromLegs(listOf(work(loop))))
        guidance.update(point(-50.0), 4.0, 1_000)
        guidance.update(point(-25.0), 4.0, 2_000)
        val atCrossing = guidance.update(crossing, 4.0, 3_000)
        assertEquals(60.0, atCrossing.confirmedDistanceMeters, 0.1)
        assertFalse(atCrossing.arrived)
        val jitter = guidance.update(point(-5.0), 4.0, 4_000)
        assertEquals(atCrossing.confirmedDistanceMeters, jitter.confirmedDistanceMeters, 0.1)
    }

    @Test
    fun followsTheReturnLegWhenTheSameRoadIsUsedInBothDirections() {
        val start = point(0.0)
        val end = point(100.0)
        val guidance = NavigationGuidance(NavigationPlan.fromLegs(listOf(
            work(listOf(start, end)),
            work(listOf(end, start)),
        )))

        guidance.update(start, 4.0, 1_000)
        guidance.update(point(35.0), 4.0, 2_000)
        guidance.update(point(65.0), 4.0, 3_000)
        assertFalse(guidance.update(end, 4.0, 4_000).arrived)
        val returning = guidance.update(point(83.0), 4.0, 5_000)
        assertEquals(1, returning.legIndex)
        assertEquals(117.0, returning.confirmedDistanceMeters, 0.1)
    }

    @Test
    fun requiresSeveralAccurateMissesAndRecoversWhenTheWorkerReturns() {
        val guidance = NavigationGuidance(NavigationPlan.fromLegs(listOf(work(listOf(point(0.0), point(150.0))))))
        guidance.update(point(20.0), 5.0, 2_000)
        guidance.update(point(32.0, 85.0), 600.0, 3_000)
        val old = guidance.update(point(45.0), 5.0, 2_500)
        assertEquals(20.0, old.confirmedDistanceMeters, 0.1)
        assertFalse(guidance.update(point(30.0, 85.0), 5.0, 4_000).offRoute)
        assertFalse(guidance.update(point(33.0, 85.0), 5.0, 5_000).offRoute)
        assertTrue(guidance.update(point(36.0, 85.0), 5.0, 6_000).offRoute)
        val recovered = guidance.update(point(40.0), 5.0, 7_000)
        assertFalse(recovered.offRoute)
        assertEquals(40.0, recovered.confirmedDistanceMeters, 0.1)
    }

    @Test
    fun stopsAtAnUnroutedTransferInsteadOfSkippingTheGapOrAnnouncingArrival() {
        val start = point(0.0)
        val endOfPrefix = point(80.0)
        val missingTransfer = NavigationLeg(NavigationLegKind.TRANSFER, 0, emptyList(), emptyList(), 0.0, 0.0)
        val approach = work(listOf(start, endOfPrefix)).copy(kind = NavigationLegKind.APPROACH)
        val guidance = NavigationGuidance(NavigationPlan.fromLegs(listOf(
            approach, missingTransfer, work(listOf(point(170.0), point(250.0))),
        )))

        assertEquals(80.0, guidance.state.remainingDistanceMeters, 0.1)
        guidance.update(point(45.0), 5.0, 1_000)
        guidance.update(endOfPrefix, 5.0, 3_000)
        val atGap = guidance.update(endOfPrefix, 5.0, 4_000)
        assertTrue(atGap.blockedByUnmatchedRoute)
        assertFalse(atGap.arrived)
        assertEquals(0, atGap.legIndex)
        assertEquals(atGap, guidance.update(point(175.0), 5.0, 5_000))
    }

    @Test
    fun neverGuidesAlongRawUnmatchedWork() {
        val raw = listOf(point(0.0), point(75.0))
        val unmatched = NavigationLeg(NavigationLegKind.UNMATCHED_WORK, 0, raw, emptyList(), 0.0, 0.0)
        val guidance = NavigationGuidance(NavigationPlan.fromLegs(listOf(unmatched)))

        val state = guidance.update(point(72.0), 4.0, 1_000)
        assertTrue(state.blockedByUnmatchedRoute)
        assertFalse(state.arrived)
        assertEquals(-1, state.legIndex)
        assertNull(state.nextManeuverId)
    }

    private fun point(eastMeters: Double, northMeters: Double = 0.0): NavigationPoint =
        NavigationPoint(northMeters / 111_195.08, eastMeters / 111_195.08)

    private fun work(
        geometry: List<NavigationPoint>,
        steps: List<NavigationStep> = listOf(step("depart", geometry)),
    ): NavigationLeg = NavigationLeg(
        kind = NavigationLegKind.WORK,
        workIndex = 0,
        geometry = geometry,
        steps = steps,
        distanceMeters = geometry.zipWithNext(::navigationDistance).sum(),
        durationSeconds = 30.0,
    )

    private fun step(
        type: String,
        geometry: List<NavigationPoint>,
        modifier: String? = null,
        name: String = "",
    ): NavigationStep = NavigationStep(
        name = name,
        maneuverType = type,
        maneuverModifier = modifier,
        maneuverLocation = geometry.first(),
        geometry = geometry,
        distanceMeters = geometry.zipWithNext(::navigationDistance).sum(),
        durationSeconds = 15.0,
    )
}
