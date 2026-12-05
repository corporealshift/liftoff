package com.liftoff.app.ui.landed

import com.liftoff.app.data.FitFile
import com.liftoff.app.data.GarminActivity
import com.liftoff.app.data.Sortie
import com.liftoff.app.data.SortieState
import com.liftoff.app.data.SortieType
import com.liftoff.app.garmin.FitFixtures
import com.liftoff.app.garmin.PaceRange
import com.liftoff.app.garmin.PaceVerdict
import com.liftoff.app.garmin.SegmentActual
import com.liftoff.app.settings.DistanceUnit
import com.liftoff.app.settings.WeightUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.ZoneOffset

class LandedRunGarminTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val sortie = Sortie(
        id = 7, missionId = 1, index = 2, type = SortieType.RUN, focus = "tempo", focusRationale = null,
        state = SortieState.LANDED, launchedAt = FitFixtures.START.toEpochMilli(),
        landedAt = FitFixtures.START.toEpochMilli() + 1_800_000, scrubReason = null, notes = null,
        runDistance = 3.0, runMinutes = 28.5,
    )

    private fun garmin(fit: FitFile?) = GarminActivity(
        sortieId = 7, activityId = 1, activityName = "Run", activityType = "running",
        startedAt = FitFixtures.START.toEpochMilli(), distanceMeters = 4828.0, durationSeconds = 1710.0,
        movingDurationSeconds = null, elapsedDurationSeconds = null, averageHr = 150.0, maxHr = 165.0,
        calories = null, elevationGainMeters = null, elevationLossMeters = null, averageSpeed = null,
        averageCadence = null, startLatitude = null, startLongitude = null, endLatitude = null,
        endLongitude = null, summaryJson = "{}", detailJson = null, importedAt = 0, fitFile = fit,
    )

    private fun detail(garmin: GarminActivity?) = deriveLandedDetail(
        null, sortie, null, WeightUnit.LB, DistanceUnit.MI, ZoneOffset.UTC, garmin,
    ) as LandedDetail.Run

    @Test
    fun `a linked run with its FIT file shows splits and a route with a marker per mile`() {
        val bytes = FitFixtures.encode(FitFixtures.track(540, 570, 600), tmp.newFile("run.fit"))

        val run = detail(garmin(FitFile(bytes)))

        assertEquals(listOf("1", "2", "3"), run.splits.map { it.label })
        assertEquals(listOf("9:00/mi", "9:30/mi", "10:00/mi"), run.splits.map { it.pace })
        assertEquals("150", run.splits.first().heartRate)
        val route = requireNotNull(run.route)
        assertEquals(listOf("1", "2", "3"), route.markers.map { it.label })
        assertTrue(route.fastestPace < route.slowestPace)
        assertFalse(run.fitMissing)
    }

    @Test
    fun `a linked run without its FIT file offers to fetch it`() {
        val run = detail(garmin(null))

        assertTrue(run.fitMissing)
        assertTrue(run.splits.isEmpty())
        assertNull(run.route)
    }

    @Test
    fun `a typed-in run offers nothing from Garmin`() {
        val run = detail(null)

        assertFalse(run.fitMissing)
        assertNull(run.garminLine)
    }

    @Test
    fun `segment results read as pace and how far off the band`() {
        val fast = segmentResult(
            SegmentActual(516.0, 516.0, PaceRange(580.0, 600.0), PaceVerdict.FAST, 64.0, partial = false),
            DistanceUnit.MI,
        )
        assertEquals("8:36/mi", fast.actual)
        assertEquals("1:04 fast", fast.verdictLabel)

        val two = segmentResult(
            SegmentActual(1145.0, 572.5, PaceRange(560.0, 580.0), PaceVerdict.ON, 0.0, partial = true),
            DistanceUnit.MI,
        )
        assertEquals("19:05 · 9:33/mi (run ended)", two.actual)
        assertEquals("on pace", two.verdictLabel)
    }
}
