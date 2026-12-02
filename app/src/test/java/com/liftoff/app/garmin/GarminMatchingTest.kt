package com.liftoff.app.garmin

import com.liftoff.app.settings.DistanceUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class GarminMatchingTest {

    private fun run(
        id: Long,
        start: Long?,
        typeKey: String? = "running",
        distance: Double? = 5000.0,
        duration: Double? = 1800.0,
    ) = GarminRun(
        GarminActivitySummary(
            activityId = id,
            beginTimestamp = start,
            activityType = GarminActivityType(typeKey = typeKey),
            distance = distance,
            duration = duration,
        ),
        rawJson = "{}",
    )

    @Test
    fun `meters convert to miles and kilometers`() {
        assertEquals(1.0, metersToDistance(1609.344, DistanceUnit.MI), 1e-9)
        assertEquals(5.0, metersToDistance(5000.0, DistanceUnit.KM), 1e-9)
    }

    @Test
    fun `prefill splits whole seconds into minutes and seconds`() {
        val summary = GarminActivitySummary(activityId = 1, distance = 5126.4, duration = 1835.2)
        assertEquals(RunPrefill("3.19", "30", "35"), prefillFor(summary, DistanceUnit.MI))
        assertEquals(RunPrefill("5.13", "30", "35"), prefillFor(summary, DistanceUnit.KM))
    }

    @Test
    fun `prefill rounds 59-and-a-bit seconds up into the next minute`() {
        val summary = GarminActivitySummary(activityId = 1, duration = 59.6)
        assertEquals(RunPrefill("", "1", "0"), prefillFor(summary, DistanceUnit.KM))
    }

    @Test
    fun `prefill leaves a missing value blank and falls back to moving time`() {
        val summary = GarminActivitySummary(activityId = 1, movingDuration = 600.0)
        assertEquals(RunPrefill("", "10", "0"), prefillFor(summary, DistanceUnit.MI))
    }

    @Test
    fun `start time comes from beginTimestamp, else the GMT string in either format`() {
        assertEquals(1000L, startedAt(GarminActivitySummary(activityId = 1, beginTimestamp = 1000L)))
        val spaced = startedAt(GarminActivitySummary(activityId = 1, startTimeGmt = "2026-11-30 13:12:04"))
        val iso = startedAt(GarminActivitySummary(activityId = 1, startTimeGmt = "2026-11-30T13:12:04"))
        assertEquals(1796044324000L, spaced)
        assertEquals(spaced, iso)
        assertNull(startedAt(GarminActivitySummary(activityId = 1, startTimeGmt = "yesterday")))
    }

    @Test
    fun `running variants count as runs and other activities do not`() {
        assertTrue(isRun(run(1, 0, "running").summary))
        assertTrue(isRun(run(1, 0, "treadmill_running").summary))
        assertTrue(isRun(run(1, 0, "trail_running").summary))
        assertFalse(isRun(run(1, 0, "walking").summary))
        assertFalse(isRun(run(1, 0, null).summary))
    }

    @Test
    fun `candidates are runs in the window, unlinked, closest to the anchor first`() {
        val runs = listOf(
            run(1, start = 1_000),
            run(2, start = 5_000),
            run(3, start = 9_000),
            run(4, start = 20_000), // after the window
            run(5, start = 4_000, typeKey = "cycling"),
            run(6, start = 6_000), // already linked
            run(7, start = null),
        )

        val found = matchCandidates(runs, linkedActivityIds = setOf(6L), fromMillis = 0, toMillis = 10_000, anchorMillis = 8_000)

        assertEquals(listOf(3L, 2L, 1L), found.map { it.summary.activityId })
    }

    @Test
    fun `the window's edges are inclusive`() {
        val found = matchCandidates(listOf(run(1, 0), run(2, 10)), emptySet(), 0, 10, 5)
        assertEquals(2, found.size)
    }

    @Test
    fun `search dates are padded a day each side in the phone's zone`() {
        val zone = ZoneId.of("America/Chicago")
        val from = java.time.ZonedDateTime.of(2026, 11, 30, 0, 30, 0, 0, zone).toInstant().toEpochMilli()
        val to = java.time.ZonedDateTime.of(2026, 12, 1, 23, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(LocalDate.of(2026, 11, 29) to LocalDate.of(2026, 12, 2), searchDates(from, to, zone))
    }
}
