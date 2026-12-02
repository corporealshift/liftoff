package com.liftoff.app.garmin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One item of `GET /activitylist-service/activities/search/activities` (`SummarizedActivityDTO` in Garmin's
 * Personal API spec, read 2026-12-02). Only the fields Liftoff reads are named here; the item's full JSON is
 * kept beside it in [GarminRun.rawJson], so nothing Garmin sends is lost.
 */
@Serializable
data class GarminActivitySummary(
    @SerialName("activityId") val activityId: Long,
    @SerialName("activityName") val activityName: String? = null,
    /** `yyyy-MM-dd HH:mm:ss` in UTC, no offset. */
    @SerialName("startTimeGMT") val startTimeGmt: String? = null,
    @SerialName("startTimeLocal") val startTimeLocal: String? = null,
    /** Epoch milliseconds. */
    @SerialName("beginTimestamp") val beginTimestamp: Long? = null,
    @SerialName("activityType") val activityType: GarminActivityType? = null,
    /** Meters. */
    @SerialName("distance") val distance: Double? = null,
    /** Seconds of timer time. */
    @SerialName("duration") val duration: Double? = null,
    @SerialName("movingDuration") val movingDuration: Double? = null,
    @SerialName("elapsedDuration") val elapsedDuration: Double? = null,
    @SerialName("elevationGain") val elevationGain: Double? = null,
    @SerialName("elevationLoss") val elevationLoss: Double? = null,
    /** Meters per second. */
    @SerialName("averageSpeed") val averageSpeed: Double? = null,
    @SerialName("calories") val calories: Double? = null,
    @SerialName("averageHR") val averageHr: Double? = null,
    @SerialName("maxHR") val maxHr: Double? = null,
    @SerialName("averageRunningCadenceInStepsPerMinute") val averageRunningCadence: Double? = null,
    @SerialName("startLatitude") val startLatitude: Double? = null,
    @SerialName("startLongitude") val startLongitude: Double? = null,
    @SerialName("endLatitude") val endLatitude: Double? = null,
    @SerialName("endLongitude") val endLongitude: Double? = null,
)

@Serializable
data class GarminActivityType(
    @SerialName("typeId") val typeId: Long? = null,
    @SerialName("typeKey") val typeKey: String? = null,
    @SerialName("parentTypeId") val parentTypeId: Long? = null,
)

/** A searched activity with the exact JSON Garmin sent for it. */
data class GarminRun(
    val summary: GarminActivitySummary,
    val rawJson: String,
)
