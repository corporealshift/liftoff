package com.liftoff.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.liftoff.app.settings.SettingsStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Linking a Garmin run at Land, landing an unlaunched run from Garmin, and the one-sortie-per-run rule. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MissionManagerGarminTest {

    @get:Rule
    val storage = TemporaryFolder()

    private lateinit var db: LiftoffDatabase
    private lateinit var manager: MissionManager
    private lateinit var settings: SettingsStore
    private val now = Instant.parse("2026-01-13T12:00:00Z")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, LiftoffDatabase::class.java)
            .allowMainThreadQueries().build()
        settings = SettingsStore(PreferenceDataStoreFactory.create { java.io.File(storage.root, "settings.preferences_pb") })
        manager = MissionManager(db, settings, clock = Clock.fixed(now, ZoneOffset.UTC), zone = { ZoneOffset.UTC })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun mission(weekStart: LocalDate, pattern: String = "R"): Long =
        db.missionDao().insert(Mission(weekStart = weekStart, pattern = pattern, status = MissionStatus.ACTIVE, outlineNotes = null))

    private suspend fun sortie(missionId: Long, state: SortieState, type: SortieType = SortieType.RUN, index: Int = 0): Long =
        db.sortieDao().insert(
            Sortie(
                missionId = missionId, index = index, type = type, focus = "easy", focusRationale = null,
                state = state, launchedAt = if (state == SortieState.IN_FLIGHT) now.toEpochMilli() - 60_000 else null,
                landedAt = null, scrubReason = null, notes = null, runDistance = null, runMinutes = null,
            )
        )

    private fun garmin(activityId: Long, startedAt: Long = now.toEpochMilli() - 3_600_000) = GarminActivity(
        sortieId = 0, activityId = activityId, activityName = "Morning Run", activityType = "running",
        startedAt = startedAt, distanceMeters = 5126.4, durationSeconds = 1835.2, movingDurationSeconds = 1820.0,
        elapsedDurationSeconds = 1902.0, averageHr = 151.6, maxHr = 171.0, calories = 402.0,
        elevationGainMeters = 41.0, elevationLossMeters = 39.0, averageSpeed = 2.793, averageCadence = 164.2,
        startLatitude = 41.8781, startLongitude = -87.6298, endLatitude = 41.879, endLongitude = -87.6301,
        summaryJson = """{"activityId":$activityId}""", detailJson = null, importedAt = now.toEpochMilli(),
    )

    @Test
    fun landLinksTheGarminRunInTheSameWrite() = runBlocking {
        val s = sortie(mission(LocalDate.of(2026, 1, 12)), SortieState.IN_FLIGHT)

        manager.land(s, 3.19, 30.6, garmin(111))

        val landed = db.sortieDao().get(s)!!
        assertEquals(SortieState.LANDED, landed.state)
        assertEquals(3.19, landed.runDistance!!, 0.0)
        val linked = db.garminActivityDao().getForSortie(s)!!
        assertEquals(111L, linked.activityId)
        assertEquals(s, linked.sortieId)
        assertEquals(setOf(111L), manager.linkedGarminActivityIds())
    }

    @Test
    fun landWithoutGarminLinksNothing() = runBlocking {
        val s = sortie(mission(LocalDate.of(2026, 1, 12)), SortieState.IN_FLIGHT)

        manager.land(s, 3.0, 30.0)

        assertNull(db.garminActivityDao().getForSortie(s))
        assertEquals(0L, db.garminActivityDao().countAll())
    }

    @Test
    fun oneGarminRunCannotLandTwoSorties() = runBlocking {
        val first = sortie(mission(LocalDate.of(2026, 1, 5)), SortieState.IN_FLIGHT)
        manager.land(first, 3.0, 30.0, garmin(111))
        val second = sortie(mission(LocalDate.of(2026, 1, 12)), SortieState.IN_FLIGHT)

        try {
            manager.land(second, 3.0, 30.0, garmin(111))
            fail("the same Garmin run went onto a second sortie")
        } catch (expected: IllegalStateException) {
            // Expected.
        }

        // The refused land wrote nothing: still in flight, still one link.
        assertEquals(SortieState.IN_FLIGHT, db.sortieDao().get(second)!!.state)
        assertEquals(1L, db.garminActivityDao().countAll())
    }

    @Test
    fun aLiftNeverTakesAGarminRun() = runBlocking {
        val s = sortie(mission(LocalDate.of(2026, 1, 12), "L"), SortieState.IN_FLIGHT, SortieType.LIFT)

        try {
            manager.land(s, garmin = garmin(111))
            fail("a lift took a Garmin run")
        } catch (expected: IllegalStateException) {
            // Expected.
        }
        assertEquals(SortieState.IN_FLIGHT, db.sortieDao().get(s)!!.state)
    }

    @Test
    fun landFromGarminLandsTheUnlaunchedRunAtTheRunsOwnTimes() = runBlocking {
        val s = sortie(mission(LocalDate.of(2026, 1, 12), "RL"), SortieState.PLANNED)
        val start = now.toEpochMilli() - 3_600_000

        val result = manager.landFromGarmin(s, 3.19, 30.6, garmin(222, startedAt = start))

        val landed = db.sortieDao().get(s)!!
        assertEquals(SortieState.LANDED, landed.state)
        assertEquals(start, landed.launchedAt)
        assertEquals(start + 1_902_000, landed.landedAt)
        assertEquals(3.19, landed.runDistance!!, 0.0)
        assertEquals(222L, db.garminActivityDao().getForSortie(s)!!.activityId)
        assertTrue(result.supersededIds.isEmpty())
    }

    @Test
    fun landFromGarminRefusesALift() = runBlocking {
        val s = sortie(mission(LocalDate.of(2026, 1, 12), "L"), SortieState.PLANNED, SortieType.LIFT)

        try {
            manager.landFromGarmin(s, null, null, garmin(333))
            fail("a lift landed from Garmin")
        } catch (expected: IllegalStateException) {
            // Expected.
        }
        assertEquals(SortieState.PLANNED, db.sortieDao().get(s)!!.state)
        assertEquals(0L, db.garminActivityDao().countAll())
    }

    @Test
    fun landFromGarminRefusesWhileAnotherSortieIsInFlight() = runBlocking {
        sortie(mission(LocalDate.of(2026, 1, 5)), SortieState.IN_FLIGHT)
        val s = sortie(mission(LocalDate.of(2026, 1, 12)), SortieState.PLANNED)

        try {
            manager.landFromGarmin(s, null, null, garmin(444))
            fail("landed from Garmin with another sortie in flight")
        } catch (expected: IllegalStateException) {
            // Expected.
        }
        assertEquals(SortieState.PLANNED, db.sortieDao().get(s)!!.state)
    }

    @Test
    fun exportCarriesTheLinkButNeverTheKey() = runBlocking {
        val key = "garmin-secret-key-value"
        settings.setGarminApiKey(key)
        val s = sortie(mission(LocalDate.of(2026, 1, 12)), SortieState.IN_FLIGHT)
        manager.land(s, 3.19, 30.6, garmin(111))

        val out = java.io.ByteArrayOutputStream()
        exportDatabase(db, out, Clock.fixed(now, ZoneOffset.UTC))
        val text = out.toString(Charsets.UTF_8.name())

        assertTrue("the link is missing from the export", text.contains("\"garmin_activities\""))
        assertTrue(text.contains("\"activity_id\": 111"))
        assertTrue("the Garmin key leaked into the export", !text.contains(key))
        assertTrue(!text.contains("api_key", ignoreCase = true))
    }
}
