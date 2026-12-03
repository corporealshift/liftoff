package com.liftoff.app.garmin

import com.liftoff.app.data.FitFile
import com.liftoff.app.data.GarminActivity
import com.liftoff.app.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.ZoneId

/**
 * What the Land dialog and the Launchpad ask of Garmin: the runs a sortie could take, and a picked run as the
 * row Land links. Every success stamps the key's last-success time for Mission Control.
 */
class GarminRuns(
    private val client: GarminClient,
    private val settingsStore: SettingsStore,
    private val linkedActivityIds: suspend () -> Set<Long>,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    /** Runs that started in [fromMillis]..now, unlinked, closest to [anchorMillis] first. */
    suspend fun candidates(fromMillis: Long, anchorMillis: Long): List<GarminRun> {
        val now = clock.millis()
        val (startDate, endDate) = searchDates(fromMillis, now, zone)
        val runs = client.searchRuns(startDate, endDate, limit = SEARCH_LIMIT)
        settingsStore.setGarminLastSuccessAt(clock.millis())
        return matchCandidates(runs, linkedActivityIds(), fromMillis, now, anchorMillis)
    }

    /**
     * The row to link. The single-activity reply and the FIT file (laps and route) are fetched now, so Land
     * itself needs no network; if either can't be had, the run is still linked without it, and the landed run
     * offers to fetch the FIT file again.
     */
    suspend fun toActivity(run: GarminRun): GarminActivity {
        val id = run.summary.activityId
        val detail = orNull { client.activityJson(id) }
        val fit = orNull { fitFile(id) }
        return activityFor(run, detail, clock.millis()).copy(fitFile = fit)
    }

    /** A linked run's FIT file, for a row that was linked without one. Throws [GarminException]. */
    suspend fun fitFile(activityId: Long): FitFile {
        val bytes = client.activityFit(activityId)
        settingsStore.setGarminLastSuccessAt(clock.millis())
        return FitFile(bytes)
    }

    private suspend fun <T> orNull(fetch: suspend () -> T): T? = try {
        fetch()
    } catch (e: CancellationException) {
        throw e
    } catch (e: GarminException) {
        null
    }

    /** Mission Control's Test Garmin. */
    suspend fun test() {
        client.test()
        settingsStore.setGarminLastSuccessAt(clock.millis())
    }

    private companion object {
        // A sortie's window is at most a week; Garmin's own default page is 99.
        const val SEARCH_LIMIT = 50
    }
}

/** sortieId is 0 here: MissionManager sets it when it links the row. */
fun activityFor(run: GarminRun, detailJson: String?, importedAt: Long): GarminActivity {
    val s = run.summary
    return GarminActivity(
        sortieId = 0,
        activityId = s.activityId,
        activityName = s.activityName,
        activityType = s.activityType?.typeKey,
        startedAt = requireNotNull(startedAt(s)) { "A matched run always has a start time" },
        distanceMeters = s.distance,
        durationSeconds = s.duration,
        movingDurationSeconds = s.movingDuration,
        elapsedDurationSeconds = s.elapsedDuration,
        averageHr = s.averageHr,
        maxHr = s.maxHr,
        calories = s.calories,
        elevationGainMeters = s.elevationGain,
        elevationLossMeters = s.elevationLoss,
        averageSpeed = s.averageSpeed,
        averageCadence = s.averageRunningCadence,
        startLatitude = s.startLatitude,
        startLongitude = s.startLongitude,
        endLatitude = s.endLatitude,
        endLongitude = s.endLongitude,
        summaryJson = run.rawJson,
        detailJson = detailJson,
        importedAt = importedAt,
    )
}
