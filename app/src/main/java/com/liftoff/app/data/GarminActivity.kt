package com.liftoff.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * A Garmin run linked to the run sortie it was imported into (DESIGN.md amendment 2026-12-02). Both unique
 * indices carry the rule: one Garmin activity per sortie, and one sortie per Garmin activity. Garmin's units
 * are kept as sent (meters, seconds, m/s); the sortie's own runDistance / runMinutes hold the owner's units.
 */
@Entity(
    tableName = "garmin_activity",
    foreignKeys = [
        ForeignKey(
            entity = Sortie::class,
            parentColumns = ["id"],
            childColumns = ["sortieId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sortieId"], unique = true),
        Index(value = ["activityId"], unique = true)
    ]
)
data class GarminActivity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "sortieId") val sortieId: Long,
    @ColumnInfo(name = "activityId") val activityId: Long,
    @ColumnInfo(name = "activityName") val activityName: String?,
    @ColumnInfo(name = "activityType") val activityType: String?,
    /** Epoch millis. */
    @ColumnInfo(name = "startedAt") val startedAt: Long,
    @ColumnInfo(name = "distanceMeters") val distanceMeters: Double?,
    @ColumnInfo(name = "durationSeconds") val durationSeconds: Double?,
    @ColumnInfo(name = "movingDurationSeconds") val movingDurationSeconds: Double?,
    @ColumnInfo(name = "elapsedDurationSeconds") val elapsedDurationSeconds: Double?,
    @ColumnInfo(name = "averageHr") val averageHr: Double?,
    @ColumnInfo(name = "maxHr") val maxHr: Double?,
    @ColumnInfo(name = "calories") val calories: Double?,
    @ColumnInfo(name = "elevationGainMeters") val elevationGainMeters: Double?,
    @ColumnInfo(name = "elevationLossMeters") val elevationLossMeters: Double?,
    @ColumnInfo(name = "averageSpeed") val averageSpeed: Double?,
    @ColumnInfo(name = "averageCadence") val averageCadence: Double?,
    @ColumnInfo(name = "startLatitude") val startLatitude: Double?,
    @ColumnInfo(name = "startLongitude") val startLongitude: Double?,
    @ColumnInfo(name = "endLatitude") val endLatitude: Double?,
    @ColumnInfo(name = "endLongitude") val endLongitude: Double?,
    /** The search item exactly as Garmin sent it. */
    @ColumnInfo(name = "summaryJson") val summaryJson: String,
    /** The single-activity reply (splits included), or null when it couldn't be fetched at import. */
    @ColumnInfo(name = "detailJson") val detailJson: String?,
    @ColumnInfo(name = "importedAt") val importedAt: Long,
    /**
     * The run's original FIT file (laps and GPS track), or null when it couldn't be fetched yet. Added in
     * schema v3; the landed run offers to fetch it for a row that has none.
     */
    @ColumnInfo(name = "fitFile", typeAffinity = ColumnInfo.BLOB) val fitFile: FitFile? = null,
)

/** A FIT file's bytes, compared by content so a row read back equals the row written. */
class FitFile(val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is FitFile && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
    override fun toString(): String = "FitFile(${bytes.size} bytes)"
}

@Dao
interface GarminActivityDao {
    @Insert
    suspend fun insert(activity: GarminActivity): Long

    @Insert
    suspend fun insertAll(activities: List<GarminActivity>)

    @Query("SELECT * FROM garmin_activity WHERE sortieId = :sortieId")
    suspend fun getForSortie(sortieId: Long): GarminActivity?

    @Query("SELECT * FROM garmin_activity WHERE sortieId = :sortieId")
    fun observeForSortie(sortieId: Long): Flow<GarminActivity?>

    @Query("SELECT * FROM garmin_activity WHERE activityId = :activityId")
    suspend fun getByActivityId(activityId: Long): GarminActivity?

    @Query("UPDATE garmin_activity SET fitFile = :fitFile WHERE sortieId = :sortieId")
    suspend fun setFitFile(sortieId: Long, fitFile: FitFile)

    @Query("SELECT activityId FROM garmin_activity")
    suspend fun linkedActivityIds(): List<Long>

    @Query("SELECT * FROM garmin_activity ORDER BY id")
    suspend fun getAll(): List<GarminActivity>

    @Query("SELECT COUNT(*) FROM garmin_activity")
    suspend fun countAll(): Long
}
