package com.liftoff.app.garmin

import com.garmin.fit.DateTime
import com.garmin.fit.LapMesg
import com.liftoff.app.settings.DistanceUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunSplitsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val start = FitFixtures.START
    private val mile = FitFixtures.MILE

    private fun track(vararg paces: Int, pauseAfterMeters: Double? = null, pauseSeconds: Long = 0) =
        FitFixtures.track(*paces, pauseAfterMeters = pauseAfterMeters, pauseSeconds = pauseSeconds)

    @Test
    fun `a FIT file decodes into its laps and track`() {
        val points = track(540, 570)
        val bytes = FitFixtures.encode(points, tmp.newFile("run.fit")) { encoder ->
            encoder.write(LapMesg().apply {
                startTime = DateTime(start)
                timestamp = DateTime(start.plusSeconds(540))
                totalTimerTime = 540f
                totalDistance = mile.toFloat()
                avgHeartRate = 148.toShort()
            })
        }

        val run = FitRun.parse(bytes)!!

        assertEquals(points.size, run.track.size)
        assertEquals(35.0, run.track.first().latitude!!, 1e-6)
        assertEquals(-82.0, run.track.first().longitude!!, 1e-6)
        assertEquals(150, run.track.first().heartRate)
        assertEquals(1, run.laps.size)
        assertEquals(540.0, run.laps.single().timerSeconds, 0.01)
        assertEquals(148, run.laps.single().averageHr)
    }

    @Test
    fun `bytes that aren't FIT parse as null`() {
        assertNull(FitRun.parse("not a fit file at all".toByteArray()))
    }

    @Test
    fun `splits are read off the track by the owner's unit`() {
        val splits = splitsOf(track(517, 580, 568), DistanceUnit.MI)

        assertEquals(3, splits.size)
        assertEquals(517.0, splits[0].pace, 1.0)
        assertEquals(580.0, splits[1].pace, 1.0)
        assertEquals(568.0, splits[2].pace, 1.0)
        assertEquals(150, splits[0].averageHr)
    }

    @Test
    fun `a pause is not counted as running time`() {
        val splits = splitsOf(track(540, 540, pauseAfterMeters = 800.0, pauseSeconds = 120), DistanceUnit.MI)

        assertEquals(540.0, splits[0].pace, 1.0 + 15.0)
        assertTrue("the 2 min stop is not in mile 1", splits[0].seconds < 540 + 30)
    }

    @Test
    fun `segments are laid end to end and judged against their written pace`() {
        val segments = listOf(
            PlannedStretch("Walk easy to loosen up", 0.0, 3.0),
            PlannedStretch("Mile 1 easy and conversational, 9:40-10:00/mi", 1.0, 10.0),
            PlannedStretch("Mile 2 a step quicker, 9:10-9:20/mi", 1.0, 9.5),
            PlannedStretch("Mile 3 easy, let the pace settle back down", 1.0, 10.0),
            PlannedStretch("Walk to cool down", 0.0, 3.0),
        )

        val actual = compareSegments(segments, track(517, 555, 600), DistanceUnit.MI)

        assertNull(actual[0])
        assertEquals(PaceVerdict.FAST, actual[1]!!.verdict)
        assertEquals(63.0, actual[1]!!.offBy, 1.0)
        assertEquals(PaceVerdict.ON, actual[2]!!.verdict)
        // No pace written: 10 min over 1 mi, with 10 s either side.
        assertEquals(PaceRange(590.0, 610.0), actual[3]!!.target)
        assertEquals(PaceVerdict.ON, actual[3]!!.verdict)
        assertNull(actual[4])
    }

    @Test
    fun `a segment the run fell short of is partial`() {
        val segments = listOf(PlannedStretch("Miles 1-3 steady", 3.0, 28.5))

        val actual = compareSegments(segments, track(570, 570), DistanceUnit.MI).single()!!

        assertTrue(actual.partial)
        assertEquals(570.0, actual.pace, 1.0)
    }

    @Test
    fun `written paces convert between units`() {
        val perKm = targetPace(PlannedStretch("steady at 6:00/km", 5.0, null), DistanceUnit.MI)!!
        assertEquals(360 * 1.609344, perKm.fastest + 10, 0.5)
        val single = targetPace(PlannedStretch("hold 9:35/mi", 1.0, null), DistanceUnit.MI)!!
        assertEquals(PaceRange(565.0, 585.0), single)
        assertNull(targetPace(PlannedStretch("just run", null, null), DistanceUnit.MI))
        assertNotNull(targetPace(PlannedStretch("9:10 – 9:20 / mi", 1.0, null), DistanceUnit.MI))
    }

    @Test
    fun `smoothed pace follows the running speed`() {
        val points = track(540, 600)
        val paces = smoothedPaces(points, DistanceUnit.MI)
        assertEquals(points.size, paces.size)
        assertEquals(540.0, paces[50]!!, 2.0)
        assertEquals(600.0, paces[paces.size - 50]!!, 2.0)
        assertEquals("9:00", formatPace(paces[50]!!))
    }
}
