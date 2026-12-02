package com.liftoff.app.settings

enum class WeightUnit { LB, KG }
enum class DistanceUnit { MI, KM }

data class Settings(
    val daemonHost: String = "",
    val daemonPort: Int = 8737,
    val daemonToken: String = "",
    val coachWorkspacePath: String = "",
    val defaultPattern: String = "RLRLR",
    val sortieLengthMinutes: Int = 60,
    val weightUnit: WeightUnit = WeightUnit.LB,
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
    val historyWindowDays: Int = 28,
    val generateRunPlans: Boolean = false,
    val objectives: String = "",
    val constraints: String = "",
    /** Garmin Connect Personal API key; app-private like the daemon token (DESIGN.md decision 13). */
    val garminApiKey: String = "",
    /** Epoch millis of the last Garmin call that succeeded with the current key, or null. */
    val garminLastSuccessAt: Long? = null
) {
    // A data class would print both secrets in any log or error message that includes it.
    override fun toString(): String =
        "Settings(daemonHost=$daemonHost, daemonPort=$daemonPort, daemonToken=<redacted>, " +
            "coachWorkspacePath=$coachWorkspacePath, defaultPattern=$defaultPattern, " +
            "sortieLengthMinutes=$sortieLengthMinutes, weightUnit=$weightUnit, distanceUnit=$distanceUnit, " +
            "historyWindowDays=$historyWindowDays, generateRunPlans=$generateRunPlans, " +
            "garminApiKey=<redacted>, garminLastSuccessAt=$garminLastSuccessAt)"
}
