package com.liftoff.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The first schema change. A v1 database holding training data is built from the exported v1 schema, then
 * opened by Room at v2 through the app's own migration list. Room validates every table against the v2 schema
 * as it opens, so a migration that built the wrong table fails here.
 *
 * MigrationTestHelper would do the v1 build, but it reads the schema from instrumentation assets, which
 * Robolectric unit tests don't see; the schema file is read from the project instead, as SchemaExportTest does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationTest {

    private val dbName = "migration-test.db"
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    @Test
    fun migrate1To2KeepsRowsAndAddsGarminTable() {
        createVersion1WithARun()

        val room = Room.databaseBuilder(context, LiftoffDatabase::class.java, dbName)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                // Opening is the validation: Room throws if garmin_activity doesn't match the v2 schema.
                val run = room.sortieDao().get(1)!!
                assertEquals(SortieState.LANDED, run.state)
                assertEquals(3.1, run.runDistance!!, 0.0)
                assertEquals(30.5, run.runMinutes!!, 0.0)
                assertEquals("felt good", run.notes)
                assertEquals(1, room.missionDao().getAll().size)
                assertEquals(0L, room.garminActivityDao().countAll())
                assertEquals(2, room.openHelper.readableDatabase.version)
            }

            val db = room.openHelper.writableDatabase
            db.insert("garmin_activity", SQLiteDatabase.CONFLICT_ABORT, garminRow(sortieId = 1, activityId = 99))
            // The unique activityId index is what stops one Garmin run landing two sorties.
            try {
                db.insert("garmin_activity", SQLiteDatabase.CONFLICT_ABORT, garminRow(sortieId = 1, activityId = 99))
                fail("a second row with the same activityId was accepted")
            } catch (expected: SQLiteConstraintException) {
                // Expected.
            }
            runBlocking { assertEquals(99L, room.garminActivityDao().getForSortie(1)!!.activityId) }
        } finally {
            room.close()
        }
    }

    /** The v1 tables exactly as Room created them, at user_version 1, with one landed run in them. */
    private fun createVersion1WithARun() {
        val schema = Json.parseToJsonElement(schemaFile(1).readText()).jsonObject["database"]!!.jsonObject
        val db = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(dbName).apply { parentFile?.mkdirs() }, null)
        try {
            for (entity in schema["entities"]!!.jsonArray) {
                val e = entity.jsonObject
                val table = e["tableName"]!!.jsonPrimitive.content
                db.execSQL(e["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                e["indices"]?.jsonArray?.forEach { index ->
                    db.execSQL(index.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
            schema["setupQueries"]!!.jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            db.execSQL("INSERT INTO mission (id, weekStart, pattern, status, outlineNotes) VALUES (1, 20465, 'R', 'ACTIVE', NULL)")
            db.execSQL(
                "INSERT INTO sortie (id, missionId, `index`, type, focus, focusRationale, state, launchedAt, landedAt, " +
                    "scrubReason, notes, runDistance, runMinutes) VALUES (1, 1, 0, 'RUN', 'easy', NULL, 'LANDED', 10, 20, " +
                    "NULL, 'felt good', 3.1, 30.5)"
            )
            db.version = 1
        } finally {
            db.close()
        }
    }

    private fun schemaFile(version: Int): File {
        val relative = "schemas/com.liftoff.app.data.LiftoffDatabase/$version.json"
        val candidates = listOf(File(relative), File("app/$relative"))
        val found = candidates.firstOrNull { it.exists() }
        assertTrue("schema $version.json not found from ${File(".").absolutePath}", found != null)
        return found!!
    }

    private fun garminRow(sortieId: Long, activityId: Long) = ContentValues().apply {
        put("sortieId", sortieId)
        put("activityId", activityId)
        put("startedAt", 0L)
        put("summaryJson", "{}")
        put("importedAt", 0L)
    }
}
