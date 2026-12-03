package com.liftoff.app.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** v1 → v2: the garmin_activity table (DESIGN.md amendment 2026-12-02). No existing row changes. */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // Copied from schemas/…/2.json, so the migrated table is the one Room validates against.
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `garmin_activity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`sortieId` INTEGER NOT NULL, `activityId` INTEGER NOT NULL, `activityName` TEXT, " +
                "`activityType` TEXT, `startedAt` INTEGER NOT NULL, `distanceMeters` REAL, " +
                "`durationSeconds` REAL, `movingDurationSeconds` REAL, `elapsedDurationSeconds` REAL, " +
                "`averageHr` REAL, `maxHr` REAL, `calories` REAL, `elevationGainMeters` REAL, " +
                "`elevationLossMeters` REAL, `averageSpeed` REAL, `averageCadence` REAL, `startLatitude` REAL, " +
                "`startLongitude` REAL, `endLatitude` REAL, `endLongitude` REAL, `summaryJson` TEXT NOT NULL, " +
                "`detailJson` TEXT, `importedAt` INTEGER NOT NULL, FOREIGN KEY(`sortieId`) REFERENCES " +
                "`sortie`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_garmin_activity_sortieId` ON `garmin_activity` (`sortieId`)"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_garmin_activity_activityId` ON `garmin_activity` (`activityId`)"
        )
    }
}

/** v2 → v3: a linked run keeps its FIT file (DESIGN.md amendment 2026-12-03). Existing rows read as not fetched. */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `garmin_activity` ADD COLUMN `fitFile` BLOB")
    }
}

/** Every migration, oldest first; the app's builder and the migration test both use this list. */
val ALL_MIGRATIONS = arrayOf(MIGRATION_1_2, MIGRATION_2_3)
