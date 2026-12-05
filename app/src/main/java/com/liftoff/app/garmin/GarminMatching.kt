package com.liftoff.app.garmin

import com.liftoff.app.settings.DistanceUnit
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import kotlin.math.abs
import kotlin.math.roundToLong

private const val METERS_PER_MILE = 1609.344
private const val METERS_PER_KM = 1000.0

/** A run sortie's distance is stored in the owner's unit, so Garmin's meters are converted once, at import. */
fun metersToDistance(meters: Double, unit: DistanceUnit): Double = when (unit) {
    DistanceUnit.MI -> meters / METERS_PER_MILE
    DistanceUnit.KM -> meters / METERS_PER_KM
}

/** What the Land dialog's three fields should read for one Garmin run. */
data class RunPrefill(val distance: String, val minutes: String, val seconds: String)

/**
 * The run as text the owner could have typed, so it goes through `parseRunEntry` like any other entry.
 * Distance keeps two decimals; the duration is whole seconds, split into minutes and 0-59 seconds.
 */
fun prefillFor(summary: GarminActivitySummary, unit: DistanceUnit): RunPrefill {
    val distance = summary.distance?.takeIf { it > 0 }?.let { "%.2f".format(java.util.Locale.ROOT, metersToDistance(it, unit)) }
    val totalSeconds = runSeconds(summary)?.takeIf { it > 0 }?.roundToLong()
    return RunPrefill(
        distance = distance.orEmpty(),
        minutes = totalSeconds?.let { (it / 60).toString() }.orEmpty(),
        seconds = totalSeconds?.let { (it % 60).toString() }.orEmpty(),
    )
}

/** Timer time is what a runner means by "how long"; moving and elapsed time stand in when it's missing. */
fun runSeconds(summary: GarminActivitySummary): Double? =
    summary.duration ?: summary.movingDuration ?: summary.elapsedDuration

/** Epoch millis the activity started, from beginTimestamp or else startTimeGMT; null when neither reads. */
fun startedAt(summary: GarminActivitySummary): Long? {
    summary.beginTimestamp?.let { return it }
    val text = summary.startTimeGmt ?: return null
    // The list writes `2026-08-31 07:15:00`; the detail endpoint writes ISO 8601 with a `T`.
    return try {
        LocalDateTime.parse(text.trim().replace(' ', 'T')).toInstant(ZoneOffset.UTC).toEpochMilli()
    } catch (e: DateTimeParseException) {
        null
    }
}

/** The search asks Garmin for running only; this guards against anything else coming back anyway. */
fun isRun(summary: GarminActivitySummary): Boolean =
    summary.activityType?.typeKey?.contains("run", ignoreCase = true) == true

/**
 * The runs a sortie could take: running, not already linked to a sortie, and started inside
 * [fromMillis]..[toMillis]. Closest to [anchorMillis] first, so the likeliest one is on top.
 */
fun matchCandidates(
    runs: List<GarminRun>,
    linkedActivityIds: Set<Long>,
    fromMillis: Long,
    toMillis: Long,
    anchorMillis: Long,
): List<GarminRun> = runs
    .filter { isRun(it.summary) && it.summary.activityId !in linkedActivityIds }
    .mapNotNull { run -> startedAt(run.summary)?.let { run to it } }
    .filter { (_, start) -> start in fromMillis..toMillis }
    .sortedBy { (_, start) -> abs(start - anchorMillis) }
    .map { it.first }

/** How far before a launch a run can have started and still belong to it: Launch is often pressed late. */
const val LAUNCH_LOOKBACK_MILLIS: Long = 12 * 60 * 60 * 1000L

/**
 * Garmin filters by the activity's local start date, which can be a day off the phone's; the dates are
 * padded by one day each side and [matchCandidates] does the exact cut.
 */
fun searchDates(fromMillis: Long, toMillis: Long, zone: ZoneId): Pair<LocalDate, LocalDate> {
    val from = Instant.ofEpochMilli(fromMillis).atZone(zone).toLocalDate().minusDays(1)
    val to = Instant.ofEpochMilli(toMillis).atZone(zone).toLocalDate().plusDays(1)
    return from to to
}
