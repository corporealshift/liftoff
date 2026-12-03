package com.liftoff.app.ui.landed

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.liftoff.app.data.LiftoffDatabase
import com.liftoff.app.garmin.GarminException
import com.liftoff.app.garmin.GarminRuns
import com.liftoff.app.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Plain state holder for the Landed tab. */
class LandedViewModel(
    db: LiftoffDatabase,
    settingsStore: SettingsStore,
    private val scope: CoroutineScope,
    /** Null leaves the FIT fetch out, as in the tests that predate it. */
    private val garminRuns: GarminRuns? = null,
) {
    private val states = LandedStates(db, settingsStore)

    val history: StateFlow<LandedHistoryState> = states
        .observeHistory()
        .stateIn(scope, SharingStarted.Lazily, LandedHistoryState.Loading)

    /** Observe the detail of one finished sortie. */
    fun observeDetail(sortieId: Long): StateFlow<LandedDetail> =
        states.observeDetail(sortieId)
            .stateIn(scope, SharingStarted.Lazily, LandedDetail.Loading)

    /** Whether a FIT fetch is running, and the last one's error worded for the owner. */
    var fetchingFit by mutableStateOf(false)
        private set
    var fitError by mutableStateOf<String?>(null)
        private set

    fun fetchFit(sortieId: Long) {
        val runs = garminRuns ?: return
        if (fetchingFit) return
        fetchingFit = true
        fitError = null
        scope.launch {
            try {
                states.fetchFit(sortieId, runs)
            } catch (e: GarminException) {
                fitError = e.message
            } finally {
                fetchingFit = false
            }
        }
    }

    fun saveNote(sortieId: Long, text: String) {
        scope.launch { states.saveNote(sortieId, text) }
    }
}
