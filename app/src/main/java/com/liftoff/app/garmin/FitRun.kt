package com.liftoff.app.garmin

import com.garmin.fit.Decode
import com.garmin.fit.FitRuntimeException
import com.garmin.fit.LapMesgListener
import com.garmin.fit.MesgBroadcaster
import com.garmin.fit.RecordMesgListener
import java.io.ByteArrayInputStream

/** One lap as the watch closed it: an auto-lap every mile or km, plus the remainder at the end. */
data class FitLap(
    /** Epoch millis. */
    val startedAt: Long,
    val distanceMeters: Double,
    val timerSeconds: Double,
    val averageHr: Int?,
)

/** One record of the track. Position is null for the records a watch writes before it has a fix. */
data class TrackPoint(
    /** Epoch millis. */
    val at: Long,
    val latitude: Double?,
    val longitude: Double?,
    val distanceMeters: Double?,
    /** Meters per second. */
    val speed: Double?,
    val heartRate: Int?,
)

/** What Liftoff reads from a run's FIT file: its laps and its track, oldest first. */
data class FitRun(val laps: List<FitLap>, val track: List<TrackPoint>) {
    companion object {
        private const val SEMICIRCLES_TO_DEGREES = 180.0 / 2147483648.0

        /** Null when the bytes aren't a FIT file the decoder can read through. */
        fun parse(bytes: ByteArray): FitRun? {
            val laps = mutableListOf<FitLap>()
            val track = mutableListOf<TrackPoint>()
            val decode = Decode()
            val broadcaster = MesgBroadcaster(decode)
            broadcaster.addListener(LapMesgListener { lap ->
                val start = lap.startTime?.date?.time ?: return@LapMesgListener
                laps += FitLap(
                    startedAt = start,
                    distanceMeters = lap.totalDistance?.toDouble() ?: 0.0,
                    timerSeconds = (lap.totalTimerTime ?: lap.totalElapsedTime)?.toDouble() ?: 0.0,
                    averageHr = lap.avgHeartRate?.toInt(),
                )
            })
            broadcaster.addListener(RecordMesgListener { r ->
                val at = r.timestamp?.date?.time ?: return@RecordMesgListener
                val lat = r.positionLat
                val lon = r.positionLong
                track += TrackPoint(
                    at = at,
                    latitude = if (lat != null && lon != null) lat * SEMICIRCLES_TO_DEGREES else null,
                    longitude = if (lat != null && lon != null) lon * SEMICIRCLES_TO_DEGREES else null,
                    distanceMeters = r.distance?.toDouble(),
                    speed = (r.enhancedSpeed ?: r.speed)?.toDouble(),
                    heartRate = r.heartRate?.toInt(),
                )
            })
            return try {
                if (!decode.read(ByteArrayInputStream(bytes), broadcaster, broadcaster)) return null
                FitRun(laps.sortedBy { it.startedAt }, track.sortedBy { it.at })
            } catch (e: FitRuntimeException) {
                null
            }
        }
    }
}
