package com.liftoff.app.garmin

import com.liftoff.app.settings.DistanceUnit
import kotlin.math.abs
import kotlin.math.roundToInt

private const val METERS_PER_MILE = 1609.344
private const val METERS_PER_KM = 1000.0

/** Records further apart than this are a pause (the watch stops writing), not running time. */
private const val PAUSE_GAP_MILLIS = 15_000L

/** A planned pace with no range of its own is judged with this much room either side. */
private const val TOLERANCE_SECONDS = 10.0

fun metersPerUnit(unit: DistanceUnit): Double = when (unit) {
    DistanceUnit.MI -> METERS_PER_MILE
    DistanceUnit.KM -> METERS_PER_KM
}

/**
 * The track as running distance against running time: every record with a distance, time counted from the
 * first, pauses taken out. This is what splits and segment actuals are read from.
 */
class RunClock private constructor(private val meters: DoubleArray, private val seconds: DoubleArray) {
    val totalMeters: Double get() = meters.lastOrNull() ?: 0.0
    val isEmpty: Boolean get() = meters.size < 2

    /** Running seconds at [atMeters], interpolated between records; clamped to the run's ends. */
    fun secondsAt(atMeters: Double): Double {
        if (meters.isEmpty()) return 0.0
        if (atMeters <= meters.first()) return seconds.first()
        if (atMeters >= meters.last()) return seconds.last()
        var lo = 0
        var hi = meters.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (meters[mid] <= atMeters) lo = mid else hi = mid
        }
        val span = meters[hi] - meters[lo]
        if (span <= 0.0) return seconds[lo]
        return seconds[lo] + (seconds[hi] - seconds[lo]) * (atMeters - meters[lo]) / span
    }

    companion object {
        fun of(track: List<TrackPoint>): RunClock {
            val m = ArrayList<Double>()
            val s = ArrayList<Double>()
            var prevAt: Long? = null
            var running = 0.0
            for (p in track) {
                val d = p.distanceMeters ?: continue
                prevAt?.let { running += (p.at - it).coerceIn(0, PAUSE_GAP_MILLIS) / 1000.0 }
                prevAt = p.at
                // Distance never runs backwards; a GPS correction that does is held at the last value.
                m += maxOf(d, m.lastOrNull() ?: d)
                s += running
            }
            return RunClock(m.toDoubleArray(), s.toDoubleArray())
        }
    }
}

/** One whole mile or km of the run, or the part left at the end. */
data class Split(
    val number: Int,
    /** In the owner's unit: 1.0 for a whole split, less for the last. */
    val distance: Double,
    val seconds: Double,
    /** Seconds per unit. */
    val pace: Double,
    val averageHr: Int?,
)

/** Splits by the owner's unit, read off the track; a remainder under 0.01 unit is dropped. */
fun splitsOf(track: List<TrackPoint>, unit: DistanceUnit): List<Split> {
    val clock = RunClock.of(track)
    if (clock.isEmpty) return emptyList()
    val per = metersPerUnit(unit)
    val out = mutableListOf<Split>()
    var start = 0.0
    var n = 1
    while (start < clock.totalMeters) {
        val end = minOf(start + per, clock.totalMeters)
        val distance = (end - start) / per
        if (distance < 0.01) break
        val seconds = clock.secondsAt(end) - clock.secondsAt(start)
        out += Split(n, distance, seconds, seconds / distance, averageHr(track, start, end))
        start = end
        n++
    }
    return out
}

private fun averageHr(track: List<TrackPoint>, fromMeters: Double, toMeters: Double): Int? {
    val beats = track.filter { p ->
        val d = p.distanceMeters
        d != null && d >= fromMeters && d <= toMeters && p.heartRate != null && p.heartRate > 0
    }.map { it.heartRate!! }
    return if (beats.isEmpty()) null else beats.average().roundToInt()
}

/** A target pace band, seconds per the owner's unit, low (faster) to high (slower). */
data class PaceRange(val fastest: Double, val slowest: Double)

enum class PaceVerdict { ON, FAST, SLOW }

/** One planned segment beside what the run did over the same stretch. */
data class SegmentActual(
    val seconds: Double,
    /** Seconds per unit. */
    val pace: Double,
    val target: PaceRange?,
    val verdict: PaceVerdict?,
    /** Seconds per unit outside the band; 0 when on it. */
    val offBy: Double,
    /** True when the run ended before this segment did. */
    val partial: Boolean,
)

/** A planned run segment as [compareSegments] needs it: distance in the owner's unit, minutes as planned. */
data class PlannedStretch(val description: String, val distance: Double?, val minutes: Double?)

/**
 * Lay the plan's distance segments end to end along the run from its start, and read each one's actual
 * time off the track. Segments without a distance (the walks) have no actual: the watch is started at the
 * run, so they aren't on the track. Returns one entry per segment, null where there is nothing to compare.
 */
fun compareSegments(
    segments: List<PlannedStretch>,
    track: List<TrackPoint>,
    unit: DistanceUnit,
): List<SegmentActual?> {
    val clock = RunClock.of(track)
    if (clock.isEmpty) return segments.map { null }
    val per = metersPerUnit(unit)
    var cursor = 0.0
    return segments.map { segment ->
        val distance = segment.distance?.takeIf { it > 0.0 } ?: return@map null
        val start = cursor
        val end = cursor + distance * per
        cursor = end
        if (start >= clock.totalMeters) return@map null
        val coveredEnd = minOf(end, clock.totalMeters)
        val covered = (coveredEnd - start) / per
        if (covered < 0.01) return@map null
        val seconds = clock.secondsAt(coveredEnd) - clock.secondsAt(start)
        val pace = seconds / covered
        val target = targetPace(segment, unit)
        val verdict = target?.let {
            when {
                pace < it.fastest -> PaceVerdict.FAST
                pace > it.slowest -> PaceVerdict.SLOW
                else -> PaceVerdict.ON
            }
        }
        val offBy = when (verdict) {
            PaceVerdict.FAST -> target.fastest - pace
            PaceVerdict.SLOW -> pace - target.slowest
            else -> 0.0
        }
        SegmentActual(seconds, pace, target, verdict, offBy, partial = end > clock.totalMeters + 1.0)
    }
}

private val RANGE = Regex("""(\d{1,2}):([0-5]\d)\s*(?:-|–|—|to)\s*(\d{1,2}):([0-5]\d)\s*/\s*(mi|km)\b""", RegexOption.IGNORE_CASE)
private val SINGLE = Regex("""(\d{1,2}):([0-5]\d)\s*/\s*(mi|km)\b""", RegexOption.IGNORE_CASE)

/**
 * The pace the coach wrote into the segment ("9:10-9:20/mi"), else the one its distance and minutes
 * imply, with [TOLERANCE_SECONDS] either side. Null when the segment says neither.
 */
fun targetPace(segment: PlannedStretch, unit: DistanceUnit): PaceRange? {
    RANGE.find(segment.description)?.let { m ->
        val (am, asec, bm, bsec, u) = m.destructured
        val a = toUnit(am.toInt() * 60.0 + asec.toInt(), u, unit)
        val b = toUnit(bm.toInt() * 60.0 + bsec.toInt(), u, unit)
        return PaceRange(minOf(a, b), maxOf(a, b))
    }
    SINGLE.find(segment.description)?.let { m ->
        val (mm, ss, u) = m.destructured
        val p = toUnit(mm.toInt() * 60.0 + ss.toInt(), u, unit)
        return PaceRange(p - TOLERANCE_SECONDS, p + TOLERANCE_SECONDS)
    }
    val distance = segment.distance?.takeIf { it > 0.0 } ?: return null
    val minutes = segment.minutes?.takeIf { it > 0.0 } ?: return null
    val p = minutes * 60.0 / distance
    return PaceRange(p - TOLERANCE_SECONDS, p + TOLERANCE_SECONDS)
}

/** A pace written per [written] unit, as seconds per [unit]. */
private fun toUnit(secondsPer: Double, written: String, unit: DistanceUnit): Double {
    val writtenUnit = if (written.equals("km", ignoreCase = true)) DistanceUnit.KM else DistanceUnit.MI
    return secondsPer * metersPerUnit(unit) / metersPerUnit(writtenUnit)
}

/** `9:28`, from seconds; rounded to the whole second. */
fun formatPace(seconds: Double): String {
    val total = seconds.roundToInt()
    return "%d:%02d".format(total / 60, total % 60)
}

/** `0:12`, the size of a pace miss. */
fun formatPaceDelta(seconds: Double): String = formatPace(abs(seconds))

/**
 * Each record's pace for the route map, seconds per unit, smoothed over [windowSeconds] of running so one
 * jumpy GPS fix doesn't paint its own color. Null where the record has no position.
 */
fun smoothedPaces(track: List<TrackPoint>, unit: DistanceUnit, windowSeconds: Double = 20.0): List<Double?> {
    val per = metersPerUnit(unit)
    val half = (windowSeconds * 500).toLong()
    var lo = 0
    var hi = 0
    var sum = 0.0
    var count = 0
    return track.mapIndexed { i, p ->
        while (hi < track.size && track[hi].at <= p.at + half) {
            track[hi].speed?.let { sum += it; count++ }
            hi++
        }
        while (lo < i && track[lo].at < p.at - half) {
            track[lo].speed?.let { sum -= it; count-- }
            lo++
        }
        val speed = if (count > 0) sum / count else null
        // A standstill is held at a slow walk's pace rather than an infinite one, so it still draws.
        if (p.latitude == null || speed == null) null else per / maxOf(speed, 0.5)
    }
}

/** Where the runner was at [atMeters] along the track, interpolated; null without positions. */
fun positionAt(track: List<TrackPoint>, atMeters: Double): Pair<Double, Double>? {
    var prev: TrackPoint? = null
    for (p in track) {
        val d = p.distanceMeters ?: continue
        if (p.latitude == null || p.longitude == null) continue
        if (d >= atMeters) {
            val a = prev ?: return p.latitude to p.longitude
            val ad = a.distanceMeters!!
            val f = if (d > ad) (atMeters - ad) / (d - ad) else 0.0
            return (a.latitude!! + (p.latitude - a.latitude) * f) to (a.longitude!! + (p.longitude - a.longitude) * f)
        }
        prev = p
    }
    // Past the last record: the run's end.
    return prev?.let { it.latitude!! to it.longitude!! }
}
