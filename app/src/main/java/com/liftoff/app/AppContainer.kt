package com.liftoff.app

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import androidx.work.WorkManager
import com.liftoff.app.data.ALL_MIGRATIONS
import com.liftoff.app.garmin.GarminClient
import com.liftoff.app.garmin.GarminRuns
import com.liftoff.app.data.LiftoffDatabase
import com.liftoff.app.rho.DaemonConnectionCheck
import com.liftoff.app.rho.net.DaemonClient
import com.liftoff.app.settings.Settings
import com.liftoff.app.settings.SettingsStore
import com.liftoff.app.work.GenerationCanceller
import com.liftoff.app.work.GenerationEnqueuer
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsStore: SettingsStore by lazy {
        SettingsStore(PreferenceDataStoreFactory.create {
            appContext.preferencesDataStoreFile("settings")
        })
    }

    val database: LiftoffDatabase by lazy {
        Room.databaseBuilder(appContext, LiftoffDatabase::class.java, "liftoff.db")
            .addMigrations(*ALL_MIGRATIONS)
            .build()
    }

    val missionManager: com.liftoff.app.data.MissionManager by lazy {
        com.liftoff.app.data.MissionManager(database, settingsStore)
    }

    /**
     * One Garmin client for the app's life, so its 24-hour token is reused across screens. The key is read per
     * call, so a key changed in Mission Control applies to the next request.
     */
    private val garminClient: GarminClient by lazy {
        GarminClient(
            http = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build(),
            apiKey = { settingsStore.settings.first().garminApiKey },
        )
    }

    val garminRuns: GarminRuns by lazy {
        GarminRuns(
            client = garminClient,
            settingsStore = settingsStore,
            linkedActivityIds = { missionManager.linkedGarminActivityIds() },
        )
    }

    /**
     * The helper that schedules a GenerationWorker run for a Generation row the caller already made.
     * WorkManager is asked for per call rather than held, so building a container touches nothing
     * WorkManager-related — which is what AppContainerTest and the screen tests count on.
     */
    fun generationEnqueuer(): GenerationEnqueuer =
        GenerationEnqueuer(WorkManager.getInstance(appContext))

    /**
     * The helper that cancels one generation — its work, its row, and the session the row was on. Built per
     * call like the enqueuer, and the daemon client is asked for at stop time because [daemonClient] is suspend.
     */
    fun generationCanceller(): GenerationCanceller =
        GenerationCanceller(
            workManager = WorkManager.getInstance(appContext),
            database = database,
            openClient = { daemonClient() },
        )

    /**
     * The daemon's settings, host and token trimmed, read at the moment a caller asks so a settings
     * change takes effect next time. Trimmed here rather than per caller, so the check and the
     * client cannot end up aiming at different daemons.
     */
    private suspend fun daemonSettings(): Settings {
        val settings = settingsStore.settings.first()
        return settings.copy(
            daemonHost = settings.daemonHost.trim(),
            daemonToken = settings.daemonToken.trim(),
        )
    }

    /** "Is the coach there, and does it speak our protocol?" Built fresh, and nothing is left connected. */
    suspend fun daemonConnectionCheck(): DaemonConnectionCheck {
        val settings = daemonSettings()
        return DaemonConnectionCheck(
            daemonHost = settings.daemonHost,
            port = settings.daemonPort,
            daemonToken = settings.daemonToken,
        )
    }

    /**
     * An unconnected copy of rho's client, in rho's URL form, for the generation worker to connect
     * and drive. The container holds no connection, so whoever opens one owns closing it.
     */
    suspend fun daemonClient(): DaemonClient {
        val settings = daemonSettings()
        return DaemonClient(
            baseUrl = "http://${settings.daemonHost}:${settings.daemonPort}/",
            token = settings.daemonToken,
            clientName = DaemonConnectionCheck.CLIENT_NAME,
        )
    }
}
