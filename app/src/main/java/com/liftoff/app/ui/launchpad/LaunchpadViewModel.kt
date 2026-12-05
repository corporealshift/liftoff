package com.liftoff.app.ui.launchpad

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.liftoff.app.data.ConfirmOutcome
import com.liftoff.app.data.FlightPlanSource
import com.liftoff.app.data.MissionManager
import com.liftoff.app.data.SortieType
import com.liftoff.app.garmin.GarminRuns
import com.liftoff.app.ui.garmin.GarminChoice
import com.liftoff.app.ui.garmin.GarminFill
import com.liftoff.app.ui.garmin.GarminFillController
import com.liftoff.app.ui.inflight.RunEntry
import com.liftoff.app.ui.inflight.parseRunEntry
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** What Confirm and Retry report when Mission Control has no host and token to ask. The draft draws the
 * same sentence as its not-configured status line. */
internal const val NOT_CONFIGURED_MESSAGE =
    "Mission Control isn't set up. Add the host and token in Mission Control."

/** Plain state holder for the Launchpad screen. */
class LaunchpadViewModel(
    private val db: com.liftoff.app.data.LiftoffDatabase,
    private val manager: MissionManager,
    private val scope: CoroutineScope,
    /** Hands one generation id to the enqueue helper. Asked for at action time, never at construction. */
    private val queueGeneration: (Long) -> Unit,
    /** Hands one generation id to the cancel helper: its work, its row, and its session. */
    private val cancelGeneration: suspend (Long) -> Unit,
    /**
     * Where the superseded generations are cancelled. The shell's scope, not this screen's: Launch opens In-Flight
     * the moment the sortie is in flight, and that must not stop the cancels half-way and leave the coach turn the
     * owner just superseded running.
     */
    private val actionScope: CoroutineScope = scope,
    /** Null leaves "Land from Garmin" out entirely, as in the tests that predate it. */
    garminRuns: GarminRuns? = null,
    garminKeySet: Flow<Boolean> = flowOf(false),
) {
    // ── Land from Garmin ─────────────────────────────────────────────
    // A run done without pressing Launch lands the current run sortie straight from Garmin.

    val garmin: GarminFillController? = garminRuns?.let { GarminFillController(it, scope) }

    val garminKeySet: StateFlow<Boolean> = garminKeySet.stateIn(scope, SharingStarted.Lazily, false)

    var landingFromGarmin by mutableStateOf(false)
        private set

    var garminLandErrors by mutableStateOf<RunEntry.Invalid?>(null)
        private set

    /** Runs since the start of this sortie's week, newest first. */
    fun openLandFromGarmin() {
        val s = state.value as? LaunchpadState.Planned ?: return
        val g = garmin ?: return
        if (s.sortieType != SortieType.RUN) return
        landingFromGarmin = true
        garminLandErrors = null
        scope.launch {
            val sortie = db.sortieDao().get(s.sortieId) ?: return@launch
            val weekStart = db.missionDao().get(sortie.missionId)?.weekStart ?: return@launch
            val from = weekStart.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            g.find(from, System.currentTimeMillis(), s.distanceUnit)
        }
    }

    fun pickGarmin(choice: GarminChoice) {
        val s = state.value as? LaunchpadState.Planned ?: return
        garmin?.pick(choice, s.distanceUnit)
    }

    fun clearGarmin() { garmin?.clear() }

    fun cancelLandFromGarmin() {
        landingFromGarmin = false
        garminLandErrors = null
        garmin?.clear()
    }

    /** Parsed like any run entry; nothing lands without a linked run, because the sortie was never launched. */
    fun landFromGarmin(distanceText: String?, minutesText: String?, secondsText: String?) {
        val s = state.value as? LaunchpadState.Planned ?: return
        val g = garmin ?: return
        val linked = g.linked ?: return
        when (val entry = parseRunEntry(distanceText, minutesText, secondsText)) {
            is RunEntry.Invalid -> garminLandErrors = entry
            is RunEntry.Valid -> {
                garminLandErrors = null
                scope.launch {
                    try {
                        val landing = manager.landFromGarmin(s.sortieId, entry.distance, entry.minutes, linked)
                        landing.queuedPlanId?.let { runCatching { queueGeneration(it) } }
                        for (generationId in landing.supersededIds) {
                            actionScope.launch { cancelGeneration(generationId) }
                        }
                        landingFromGarmin = false
                        g.clear()
                    } catch (e: IllegalStateException) {
                        g.state.value = GarminFill.Failed(e.message ?: "Couldn't land this sortie.")
                    }
                }
            }
        }
    }

    /** Scrub confirmation dialog state. The reason lives in the dialog, not here. */
    var scrubbing by mutableStateOf(false)
        private set

    /** Swap confirmation dialog state. Only [swapSortieType] opens it, and only over a generated plan. */
    var swapping by mutableStateOf(false)
        private set

    /** Set by a Confirm or Retry that found Mission Control unconfigured, cleared by the next attempt. */
    var notConfiguredMessage by mutableStateOf<String?>(null)
        private set

    val state: StateFlow<LaunchpadState> = LaunchpadStates(
        db,
        manager,
    ).observe()
        .stateIn(scope, SharingStarted.Lazily, LaunchpadState.Loading)

    // ── Pattern editing (Draft state) ────────────────────────────────

    fun toggleChip(index: Int) {
        val s = state.value
        if (s !is LaunchpadState.Draft) return
        scope.launch {
            try {
                val pattern = s.pattern.mapIndexed { i, ch ->
                    if (i == index) if (ch == 'R') 'L' else 'R' else ch
                }.joinToString("")
                manager.setPattern(s.missionId, pattern)
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    fun addChip() {
        val s = state.value
        if (s !is LaunchpadState.Draft || s.pattern.length >= 7) return
        scope.launch {
            try {
                val pattern = s.pattern + 'R' // append R
                manager.setPattern(s.missionId, pattern)
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    fun removeChip() {
        val s = state.value
        if (s !is LaunchpadState.Draft || s.pattern.length <= 1) return
        scope.launch {
            try {
                val pattern = s.pattern.dropLast(1)
                manager.setPattern(s.missionId, pattern)
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    /**
     * Ask Mission Control for the week's outline. The id reaches the enqueuer only after manager.confirm
     * has returned, so the work names a row that has already committed.
     */
    fun confirm(): Job? {
        val s = state.value
        if (s !is LaunchpadState.Draft) return null
        return scope.launch {
            notConfiguredMessage = null
            try {
                queueOrReport(manager.confirm(s.missionId))
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    /**
     * Start the week from the pattern the draft holds rather than wait on an outline. Every outline row the
     * manager found still open is cancelled, so a queued generation cannot land on a week already started. The
     * Flight Plan id the manager queued is not one of them: it goes to the enqueuer, and the manager hands it
     * only once its transaction has committed.
     */
    fun continueWithoutOutline(): Job? {
        val s = state.value
        if (s !is LaunchpadState.Draft) return null
        return scope.launch {
            try {
                val openOutlineIds = manager.continueWithoutOutline(s.missionId, queueGeneration)
                for (generationId in openOutlineIds) {
                    cancelGeneration(generationId)
                }
                notConfiguredMessage = null
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    /** Ask Mission Control for the outline again, after the newest one failed. */
    fun retry(): Job? {
        val s = state.value
        if (s !is LaunchpadState.Draft) return null
        return scope.launch {
            notConfiguredMessage = null
            try {
                queueOrReport(manager.retryOutline(s.missionId))
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    /** Start next week's Mission early. The manager moves the current week, so the screen follows to its draft. */
    fun startNextWeek(): Job? {
        val s = state.value
        if (s !is LaunchpadState.Closed || !s.canStartNextWeek) return null
        return scope.launch {
            try {
                manager.startNextWeek()
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    /** Queued names the row to schedule; CoachNotConfigured is the draft being told nothing was queued. */
    private fun queueOrReport(outcome: ConfirmOutcome) {
        when (outcome) {
            is ConfirmOutcome.Queued -> queueGeneration(outcome.generationId)
            is ConfirmOutcome.CoachNotConfigured -> notConfiguredMessage = NOT_CONFIGURED_MESSAGE
        }
    }

    // ── Launch ───────────────────────────────────────────────────────

    /**
     * Take the current sortie in flight. The Flight Plan generations the manager found still open on it are the
     * Regenerate this Launch supersedes, so each is cancelled on its own after the launch has committed — on its
     * own, and without waiting: stopping a session can mean a daemon round trip, and the plan the sortie already
     * holds is the one it is now flying either way.
     */
    fun launch(onLaunched: (Long) -> Unit) {
        val s = state.value
        val sortieId = when (s) {
            is LaunchpadState.Planned -> s.sortieId
            is LaunchpadState.InFlight -> s.sortieId
            else -> return
        }
        scope.launch {
            try {
                if (s is LaunchpadState.InFlight) {
                    onLaunched(sortieId)
                } else {
                    val supersededIds = manager.launch(sortieId)
                    for (generationId in supersededIds) {
                        actionScope.launch { cancelGeneration(generationId) }
                    }
                    onLaunched(sortieId)
                }
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    // ── Scrub ────────────────────────────────────────────────────────

    fun requestScrub() {
        scrubbing = true
    }

    /**
     * The reason arrives from the dialog's Confirm; blank or whitespace-only stores null. The Flight Plan id scrub
     * queued for the sortie it made current is enqueued only after scrub has returned. The Flight Plan generations
     * scrub found still open on the sortie being scrubbed are the coach turn that scrub supersedes, so each is
     * cancelled after the scrub has committed — each on its own, on the action scope, so a cancel that fails there
     * cannot turn a scrub already written into a failure.
     */
    fun confirmScrub(reason: String) {
        val s = state.value
        val sortieId = when (s) {
            is LaunchpadState.Planned -> s.sortieId
            is LaunchpadState.Pending -> s.sortieId
            is LaunchpadState.InFlight -> s.sortieId
            else -> return
        }
        scope.launch {
            try {
                val supersededIds = manager.scrub(
                    sortieId,
                    reason.trim().takeIf { it.isNotEmpty() },
                    queueGeneration,
                )
                for (generationId in supersededIds) {
                    actionScope.launch { cancelGeneration(generationId) }
                }
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            } finally {
                scrubbing = false
            }
        }
    }

    fun cancelScrub() {
        scrubbing = false
    }

    // ── Re-fly ─────────────────────────────────────────────────────────

    /**
     * One tap, no confirmation: the source plan stays in history and this sortie had no plan of its own,
     * so there is nothing to ask about. manager.refly refuses anything but the current PENDING sortie, and hands
     * back that sortie's still-open Flight Plan generations: the copy is its plan now, so they are cancelled.
     */
    fun refly() {
        val s = state.value
        if (s !is LaunchpadState.Pending) return
        scope.launch {
            try {
                for (generationId in manager.refly(s.sortieId)) {
                    cancelGeneration(generationId)
                }
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    // ── Regenerate ─────────────────────────────────────────────────────

    /**
     * Ask Mission Control for a fresh Flight Plan for the current sortie, offered on the Pending and Planned
     * cards. It is also the Retry after a Flight Plan failed, because the manager queues a brand-new row rather
     * than resuming the failed one. The plan the sortie already holds is left alone until the new result lands.
     */
    fun regenerate(): Job? {
        val s = state.value
        val sortieId = when (s) {
            is LaunchpadState.Pending -> s.sortieId
            is LaunchpadState.Planned -> s.sortieId
            else -> return null
        }
        return scope.launch {
            try {
                val supersededIds = manager.regenerateFlightPlan(sortieId, queueGeneration)
                for (generationId in supersededIds) {
                    cancelGeneration(generationId)
                }
            } catch (_: IllegalStateException) {
                runCatching { manager.onAppOpen() }
            }
        }
    }

    // ── Swap the current sortie's type ───────────────────────────────────

    /**
     * Swap the current sortie's type (DESIGN.md §9), offered on the Pending and Planned cards and on no other.
     * Returns null when this card offers no swap. A Planned card whose plan the coach generated opens the
     * confirmation and writes nothing until [confirmSwap]; every other card runs the swap in the returned Job,
     * which hands each superseded open generation to [cancelGeneration] in the same shape [regenerate] uses.
     */
    fun swapSortieType(): Job? {
        val target = swapTarget() ?: return null
        if (target.needsConfirmation) {
            swapping = true
            return null
        }
        return runSwap(target.sortieId)
    }

    /** The confirmation's yes. Closes the dialog and runs the swap it was opened for. */
    fun confirmSwap(): Job? {
        if (!swapping) return null
        swapping = false
        val target = swapTarget() ?: return null
        return runSwap(target.sortieId)
    }

    /** The confirmation's no. Closes the dialog and writes nothing. */
    fun cancelSwap() {
        swapping = false
    }

    /** The card the swap acts on, and whether the plan it holds is one the swap would have to delete. */
    private fun swapTarget(): SwapTarget? =
        when (val s = state.value) {
            is LaunchpadState.Pending -> SwapTarget(s.sortieId, needsConfirmation = false)
            is LaunchpadState.Planned -> SwapTarget(s.sortieId, s.plan.plan.source == FlightPlanSource.GENERATED)
            else -> null
        }

    private fun runSwap(sortieId: Long): Job = scope.launch {
        try {
            val supersededIds = manager.swapSortieType(sortieId) { queueGeneration(it) }
            for (generationId in supersededIds) {
                cancelGeneration(generationId)
            }
        } catch (_: IllegalStateException) {
            runCatching { manager.onAppOpen() }
        }
    }

    private class SwapTarget(val sortieId: Long, val needsConfirmation: Boolean)
}
