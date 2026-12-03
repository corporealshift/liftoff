package com.liftoff.app.garmin

import com.garmin.fit.DateTime
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.RecordMesg
import java.io.File
import java.time.Instant

/** Synthetic runs for tests, so no real route is ever committed. */
object FitFixtures {
    const val MILE = 1609.344
    val START: Instant = Instant.parse("2026-12-02T15:00:00Z")

    /** One record every 2 s, at [paces] seconds per mile for each whole mile in turn, heading north. */
    fun track(vararg paces: Int, pauseAfterMeters: Double? = null, pauseSeconds: Long = 0): List<TrackPoint> {
        val out = mutableListOf<TrackPoint>()
        var t = 0L
        var d = 0.0
        var paused = false
        for (pace in paces) {
            val speed = MILE / pace
            val end = d + MILE
            while (d < end - 1e-6) {
                out += point(t, d, speed)
                if (!paused && pauseAfterMeters != null && d >= pauseAfterMeters) {
                    t += pauseSeconds
                    paused = true
                }
                d += minOf(speed * 2, end - d)
                t += 2
            }
        }
        out += point(t, d, MILE / paces.last())
        return out
    }

    private fun point(t: Long, d: Double, speed: Double) =
        TrackPoint(START.toEpochMilli() + t * 1000, 35.0 + d / 111_000, -82.0, d, speed, 150)

    /** [points] as a FIT activity file's records, written by Garmin's own encoder. */
    fun encode(points: List<TrackPoint>, file: File, extra: (FileEncoder) -> Unit = {}): ByteArray {
        FileEncoder(file, Fit.ProtocolVersion.V2_0).apply {
            write(FileIdMesg().apply { type = com.garmin.fit.File.ACTIVITY; timeCreated = DateTime(START) })
            points.forEach { p ->
                write(RecordMesg().apply {
                    timestamp = DateTime(Instant.ofEpochMilli(p.at))
                    positionLat = (p.latitude!! * 2147483648.0 / 180.0).toInt()
                    positionLong = (p.longitude!! * 2147483648.0 / 180.0).toInt()
                    distance = p.distanceMeters!!.toFloat()
                    enhancedSpeed = p.speed!!.toFloat()
                    heartRate = p.heartRate!!.toShort()
                })
            }
            extra(this)
            close()
        }
        return file.readBytes()
    }
}
