package com.liftoff.app.data

import androidx.room.withTransaction
import com.liftoff.app.coach.CoachLiftPlan
import com.liftoff.app.coach.CoachOutline
import com.liftoff.app.coach.CoachReplyResult
import com.liftoff.app.coach.CoachRunPlan
import com.liftoff.app.domain.MissionLifecycle
import com.liftoff.app.domain.allSortiesDone
import com.liftoff.app.domain.chooseReflySource
import com.liftoff.app.domain.coachIsConfigured
import com.liftoff.app.domain.confirmWithoutOutline
import com.liftoff.app.domain.currentSortie
import com.liftoff.app.domain.effectiveWeekStart
import com.liftoff.app.domain.launch
import com.liftoff.app.domain.land
import com.liftoff.app.domain.markPlanned
import com.liftoff.app.domain.MAX_PATTERN_LENGTH
import com.liftoff.app.domain.newDraft
import com.liftoff.app.domain.overridePattern
import com.liftoff.app.domain.Preparation
import com.liftoff.app.domain.prepareCurrent
import com.liftoff.app.domain.requireNoneInFlight
import com.liftoff.app.domain.scrub
import com.liftoff.app.domain.rollover
import com.liftoff.app.domain.unlaunch
import com.liftoff.app.domain.weekHasEnded
import com.liftoff.app.domain.weekStartOf
import com.liftoff.app.settings.DistanceUnit
import com.liftoff.app.settings.Settings
import com.liftoff.app.settings.SettingsStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

/**
 * What a store operation did with the coach result it was handed. A result that arrived after the week moved
 * on is an ordinary outcome of a background job, so it comes back as a value the worker branches on rather
 * than an exception.
 */
sealed interface StoreOutcome {
    data object Stored : StoreOutcome
    data class Refused(val reason: String) : StoreOutcome
}

/**
 * What Confirm did with the week. Asking for an outline is not starting the week, so the outcome names the ask:
 * [Queued] carries the row to schedule, and [CoachNotConfigured] is the caller being told Mission Control isn't
 * set up.
 */
sealed interface ConfirmOutcome {
    data class Queued(val generationId: Long) : ConfirmOutcome
    data object CoachNotConfigured : ConfirmOutcome
}

class MissionManager(
    private val db: LiftoffDatabase,
    private val settingsStore: SettingsStore,
    private val clock: Clock = Clock.systemUTC(),
    private val zone: () -> ZoneId = { ZoneId.systemDefault() }
) {

    val currentWeekStart = MutableStateFlow<LocalDate?>(null)

    /** Whether Mission Control has a host and token, for a draft to derive its coach status from. */
    val coachConfigured: Flow<Boolean> = settingsStore.settings
        .map { coachIsConfigured(it.daemonHost, it.daemonToken) }
        .distinctUntilChanged()

    /** Whether 'Generate run plans' is on. [regenerateFlightPlan] enforces it; this is the same check live. */
    val generateRunPlans: Flow<Boolean> = settingsStore.settings
        .map { it.generateRunPlans }
        .distinctUntilChanged()

    /** The configured distance unit, which a run plan's numbers are written in (DESIGN.md §7.4). */
    val distanceUnit: Flow<DistanceUnit> = settingsStore.settings
        .map { it.distanceUnit }
        .distinctUntilChanged()

    suspend fun onAppOpen(): Mission {
        val settings = settingsStore.settings.first()
        val calendarWeek = calendarWeekStart()
        val mission = db.withTransaction {
            // Rollover goes by the calendar: a week started early has not begun, let alone ended.
            for (pastMission in db.missionDao().getUnclosedBefore(calendarWeek)) {
                val sorties = db.sortieDao().getForMission(pastMission.id)
                val result = rollover(pastMission, sorties, calendarWeek)
                if (result != null) {
                    db.missionDao().update(result.mission)
                    for (s in result.scrubbed) {
                        db.sortieDao().update(s)
                    }
                }
            }
            val weekStart = currentWeekOf()
            var mission = db.missionDao().getByWeekStart(weekStart)
            if (mission == null) {
                val draft = newDraft(weekStart, settings.defaultPattern)
                mission = draft.copy(id = db.missionDao().insert(draft))
            }
            mission
        }
        currentWeekStart.value = mission.weekStart
        return mission
    }

    /**
     * Start next week's Mission now, as a DRAFT with the default pattern (DESIGN.md §4.2, amended 2026-11-08).
     * Only once this calendar week's Mission is CLOSED, and never more than one week ahead. Next week's row
     * existing is what makes it the current week, so nothing else is stored; a second call returns that row.
     */
    suspend fun startNextWeek(): Mission {
        val settings = settingsStore.settings.first()
        val mission = db.withTransaction {
            val calendarWeek = calendarWeekStart()
            val nextWeek = calendarWeek.plusWeeks(1)
            db.missionDao().getByWeekStart(nextWeek)?.let { return@withTransaction it }
            check(db.missionDao().getByWeekStart(calendarWeek)?.status == MissionStatus.CLOSED) {
                "Can only start next week once this week is closed"
            }
            val draft = newDraft(nextWeek, settings.defaultPattern)
            draft.copy(id = db.missionDao().insert(draft))
        }
        currentWeekStart.value = mission.weekStart
        return mission
    }

    /**
     * Edit the week's pattern. An outline generation the coach is still working on freezes it: the outline is
     * being written against the pattern the draft holds right now.
     */
    suspend fun setPattern(missionId: Long, pattern: String) {
        db.withTransaction {
            val mission = db.missionDao().get(missionId)!!
            check(db.generationDao().getOpenOutlineForMission(missionId).isEmpty()) {
                "Pattern can't be changed while Mission Control is planning this week's outline"
            }
            val updated = overridePattern(mission, pattern)
            db.missionDao().update(updated)
        }
    }

    /**
     * Ask Mission Control for the week's outline (DESIGN.md §4.2): insert one QUEUED OUTLINE [Generation] row for
     * the current draft and return its id, which is what the caller hands to the enqueuer once the transaction
     * has committed. Nothing is activated and no sortie is inserted — the outline the worker stores back is what
     * turns the draft into a week. The open row is the freeze on the pattern; a second Confirm on the same draft
     * reuses its id, because the same draft asked for twice is the same request.
     *
     * With no host or token set nothing is queued and the caller is told, so the owner chooses 'continue without
     * outline' rather than having a week started without an outline.
     */
    suspend fun confirm(missionId: Long): ConfirmOutcome {
        val settings = settingsStore.settings.first()
        if (!coachIsConfigured(settings.daemonHost, settings.daemonToken)) {
            return ConfirmOutcome.CoachNotConfigured
        }
        return db.withTransaction {
            val weekStart = currentWeekOf()
            val mission = db.missionDao().get(missionId)!!
            check(mission.status == MissionStatus.DRAFT && mission.weekStart == weekStart) {
                "Can only confirm the current week's draft"
            }
            val open = db.generationDao().getOpenOutlineForMission(missionId)
            if (open.isNotEmpty()) return@withTransaction ConfirmOutcome.Queued(open.first().id)
            val generationId = db.generationDao().insert(
                Generation(
                    kind = GenerationKind.OUTLINE,
                    missionId = missionId,
                    status = GenerationStatus.QUEUED,
                    createdAt = clock.millis(),
                )
            )
            ConfirmOutcome.Queued(generationId)
        }
    }

    /**
     * Ask Mission Control for the week's outline again after the newest one FAILED (DESIGN.md §4.2: the Mission
     * stays a draft with an error and a retry). Same configured check and same QUEUED OUTLINE row as [confirm],
     * and the same refusal shape: anything else — a week that isn't the current draft, or an outline that was
     * never asked for, is still open, or already succeeded — is an [IllegalStateException]. The new row is now
     * the mission's newest non-cancelled outline, so a second Retry refuses until this one finishes.
     */
    suspend fun retryOutline(missionId: Long): ConfirmOutcome {
        val settings = settingsStore.settings.first()
        if (!coachIsConfigured(settings.daemonHost, settings.daemonToken)) {
            return ConfirmOutcome.CoachNotConfigured
        }
        return db.withTransaction {
            val weekStart = currentWeekOf()
            val mission = db.missionDao().get(missionId)!!
            check(mission.status == MissionStatus.DRAFT && mission.weekStart == weekStart) {
                "Can only retry the outline for the current week's draft"
            }
            val newest = db.generationDao().getNewestNonCancelledOutlineForMission(missionId)
            check(newest != null && newest.status == GenerationStatus.FAILED) {
                "The outline can only be retried after the newest one has failed"
            }
            val generationId = db.generationDao().insert(
                Generation(
                    kind = GenerationKind.OUTLINE,
                    missionId = missionId,
                    status = GenerationStatus.QUEUED,
                    createdAt = clock.millis(),
                )
            )
            ConfirmOutcome.Queued(generationId)
        }
    }

    /**
     * Activate the current week's draft with no outline — the escape hatch DESIGN.md §4.2 draws out of DRAFT, and
     * what [confirm] did until the coach was asked for an outline. Returns the ids of the mission's outline
     * generations that were still open, read in this transaction, for the caller to cancel. The Flight Plan id
     * [advance] queued is not one of them — it is handed to [onQueued] after this transaction commits.
     */
    suspend fun continueWithoutOutline(missionId: Long, onQueued: (Long) -> Unit = {}): List<Long> {
        val settings = settingsStore.settings.first()
        var queued: Long? = null
        val openOutlineIds = db.withTransaction {
            val weekStart = currentWeekOf()
            val mission = db.missionDao().get(missionId)!!
            check(mission.status == MissionStatus.DRAFT && mission.weekStart == weekStart) {
                "Can only continue with the current week's draft"
            }
            val toCancel = db.generationDao().getOpenOutlineForMission(missionId).map { it.id }
            val (activeMission, rawSorties) = confirmWithoutOutline(mission)
            val sorties = rawSorties.map { it.copy(missionId = missionId) }
            db.missionDao().update(activeMission)
            db.sortieDao().insertAll(sorties)
            queued = advance(missionId, settings)
            toCancel
        }
        queued?.let(onQueued)
        return openOutlineIds
    }

    /**
     * Store a validated coach outline on a DRAFT Mission: activate it with its notes and with one sortie per
     * pattern letter, in the pattern's own order, each carrying the focus and rationale of the outline entry at
     * the same position; then advance, which is what makes sortie 1 current and prepares it (DESIGN.md §4.2).
     *
     * The three refusals — not a DRAFT, the week has ended, the outline no longer matches the pattern — change
     * nothing, because an outline can arrive after the week moved on. A reply that is not an outline is a
     * caller bug, so it throws rather than refusing. [onQueued] gets the Flight Plan id [advance] queued for the
     * sortie it just made current, after this transaction commits.
     */
    suspend fun storeOutline(
        missionId: Long,
        valid: CoachReplyResult.Valid,
        onQueued: (Long) -> Unit = {}
    ): StoreOutcome {
        val settings = settingsStore.settings.first()
        var queued: Long? = null
        val outcome = db.withTransaction {
            val mission = db.missionDao().get(missionId)
                ?: return@withTransaction StoreOutcome.Refused("mission $missionId no longer exists")
            val outline = when (val plan = valid.plan) {
                is CoachOutline -> plan
                else -> throw IllegalArgumentException("${plan::class.simpleName} is not an outline")
            }
            if (mission.status != MissionStatus.DRAFT) {
                return@withTransaction StoreOutcome.Refused("mission is ${mission.status}, not a DRAFT")
            }
            if (weekHasEnded(mission.weekStart, clock.instant().atZone(zone()).toLocalDate())) {
                return@withTransaction StoreOutcome.Refused("the week of ${mission.weekStart} has ended")
            }
            if (!outlineMatchesPattern(outline, mission.pattern)) {
                return@withTransaction StoreOutcome.Refused(
                    "the outline no longer matches the mission's pattern ${mission.pattern}"
                )
            }
            val (active, sorties) = activateWithOutline(mission, outline)
            db.missionDao().update(active)
            db.sortieDao().insertAll(sorties)
            queued = advance(missionId, settings)
            StoreOutcome.Stored
        }
        queued?.let(onQueued)
        return outcome
    }

    /**
     * Scrub the current sortie. Returns the ids of this sortie's Flight Plan generations still open, for the
     * caller to cancel: the coach turn a scrubbed sortie had queued or running is superseded by the scrub, which
     * is DESIGN.md §7.3's supersede rule. [onQueued] gets the id [advance] queued for the sortie scrub made
     * current — or nothing, when it queued none — and only after this transaction commits.
     */
    suspend fun scrub(sortieId: Long, reason: String? = null, onQueued: (Long) -> Unit = {}): List<Long> {
        val settings = settingsStore.settings.first()
        var queued: Long? = null
        val supersededIds = db.withTransaction {
            val sortie = db.sortieDao().get(sortieId)!!
            val mission = db.missionDao().get(sortie.missionId)!!
            check(mission.status == MissionStatus.ACTIVE) { "Mission must be ACTIVE" }
            val sorties = db.sortieDao().getForMission(mission.id)
            val current = currentSortie(sorties)
            check(current != null && current.id == sortieId) { "Sortie must be current" }
            // Read the open rows before the write, as regenerateFlightPlan does: advance keys its own lookup by
            // the sortie that becomes current, so none of these rows is one this transaction just queued.
            val toCancel = db.generationDao().getOpenFlightPlanForSortie(sortieId).map { it.id }
            val scrubbed = scrub(sortie, reason)
            db.sortieDao().update(scrubbed)
            queued = advance(mission.id, settings)
            toCancel
        }
        queued?.let(onQueued)
        return supersededIds
    }

    /**
     * Take the current PLANNED sortie in flight. Returns the ids of this sortie's Flight Plan generations still
     * open, for the caller to cancel: the plan the sortie already holds is the one it is now flying, so pressing
     * Launch supersedes a Regenerate still queued or running on it (DESIGN.md §7.3's supersede rule).
     */
    suspend fun launch(sortieId: Long): List<Long> = db.withTransaction {
        val sortie = db.sortieDao().get(sortieId)!!
        val mission = db.missionDao().get(sortie.missionId)!!
        check(mission.status == MissionStatus.ACTIVE) { "Mission must be ACTIVE" }
        val sorties = db.sortieDao().getForMission(mission.id)
        val current = currentSortie(sorties)
        check(current != null && current.id == sortieId) { "Sortie must be current" }
        requireNoneInFlight(db.sortieDao().getInFlight())
        // Read the open rows before the write, as regenerateFlightPlan does: these are the rows the launch
        // supersedes, and nothing this transaction writes belongs among them.
        val superseded = db.generationDao().getOpenFlightPlanForSortie(sortieId).map { it.id }
        val launched = launch(sortie, clock.millis())
        db.sortieDao().update(launched)
        superseded
    }

    /**
     * Put an in-flight sortie back to PLANNED with its launch time cleared, so the Launchpad's existing
     * Launch / Regenerate / Scrub are offered again on the same sortie. Refused once anything on the plan has
     * been recorded — a set checked off, edited or skipped — because that is training data a re-plan would
     * strand. Queues nothing, and the sortie stays the current one.
     */
    suspend fun unlaunch(sortieId: Long) {
        db.withTransaction {
            val sortie = db.sortieDao().get(sortieId)!!
            val mission = db.missionDao().get(sortie.missionId)!!
            check(mission.status == MissionStatus.ACTIVE) { "Mission must be ACTIVE" }
            val sorties = db.sortieDao().getForMission(mission.id)
            val current = currentSortie(sorties)
            check(current != null && current.id == sortieId) { "Sortie must be current" }
            check(sortie.state == SortieState.IN_FLIGHT) { "Sortie must be IN_FLIGHT" }
            // launch's requireNoneInFlight is deliberately not here: this sortie is itself the one in flight.
            // getPlan carries every set of every exercise, a skipped exercise's included, so a set recorded
            // past the card In-Flight is showing still refuses. An added set is OPEN with no actuals, so it
            // does not refuse either.
            val sets = db.flightPlanDao().getPlan(sortieId)?.exercises.orEmpty().flatMap { it.sets }
            check(sets.none {
                it.status != SetStatus.OPEN || it.actualReps != null || it.actualSeconds != null || it.actualWeight != null
            }) { "Sortie has recorded sets" }
            db.sortieDao().update(unlaunch(sortie))
        }
    }

    /**
     * Returns the Flight Plan id [advance] queued for the sortie that becomes current, or null if it queued none.
     * [garmin] is the Garmin run the owner filled the entry from, linked in the same transaction; its sortieId is
     * set here.
     */
    suspend fun land(
        sortieId: Long,
        runDistance: Double? = null,
        runMinutes: Double? = null,
        garmin: GarminActivity? = null,
    ): Long? {
        val settings = settingsStore.settings.first()
        return db.withTransaction {
            val sortie = db.sortieDao().get(sortieId)!!
            check(sortie.state == SortieState.IN_FLIGHT) { "Sortie must be IN_FLIGHT" }
            // The run's actuals travel with the state change, so a landed run is never half-written.
            val landed = land(sortie, clock.millis())
                .copy(runDistance = runDistance, runMinutes = runMinutes)
            db.sortieDao().update(landed)
            garmin?.let { linkGarmin(sortie, it) }
            db.flightPlanDao().markOpenSetsNotDone(sortieId)
            advance(sortie.missionId, settings)
        }
    }

    /** What [landFromGarmin] did: the plan [advance] queued, and the generations it superseded. */
    data class GarminLanding(val queuedPlanId: Long?, val supersededIds: List<Long>)

    /**
     * Land the current PLANNED run sortie with a Garmin run the owner did without pressing Launch. It launches
     * at the run's start and lands at its end, so the sortie's times are the run's; otherwise it is Launch and
     * Land in one transaction, with Launch's supersede rule for the plan generations still open on it.
     */
    suspend fun landFromGarmin(
        sortieId: Long,
        runDistance: Double?,
        runMinutes: Double?,
        garmin: GarminActivity,
    ): GarminLanding {
        val settings = settingsStore.settings.first()
        return db.withTransaction {
            val sortie = db.sortieDao().get(sortieId)!!
            val mission = db.missionDao().get(sortie.missionId)!!
            check(mission.status == MissionStatus.ACTIVE) { "Mission must be ACTIVE" }
            val current = currentSortie(db.sortieDao().getForMission(mission.id))
            check(current != null && current.id == sortieId) { "Sortie must be current" }
            check(sortie.type == SortieType.RUN) { "Only a run sortie lands from Garmin" }
            requireNoneInFlight(db.sortieDao().getInFlight())
            val superseded = db.generationDao().getOpenFlightPlanForSortie(sortieId).map { it.id }
            val now = clock.millis()
            val launchedAt = garmin.startedAt.coerceAtMost(now)
            val runMillis = ((garmin.elapsedDurationSeconds ?: garmin.durationSeconds ?: 0.0) * 1000).toLong()
            val landedAt = (launchedAt + runMillis).coerceAtMost(now)
            val landed = land(launch(sortie, launchedAt), landedAt)
                .copy(runDistance = runDistance, runMinutes = runMinutes)
            db.sortieDao().update(landed)
            linkGarmin(sortie, garmin)
            db.flightPlanDao().markOpenSetsNotDone(sortieId)
            GarminLanding(advance(sortie.missionId, settings), superseded)
        }
    }

    /** The Garmin activity ids already on a sortie, so a picker never offers one twice. */
    suspend fun linkedGarminActivityIds(): Set<Long> = db.garminActivityDao().linkedActivityIds().toSet()

    private suspend fun linkGarmin(sortie: Sortie, garmin: GarminActivity) {
        check(sortie.type == SortieType.RUN) { "Only a run sortie takes a Garmin run" }
        // The unique index would refuse this too; checking first gives a message rather than an SQLException.
        check(db.garminActivityDao().getByActivityId(garmin.activityId) == null) {
            "That Garmin run is already on another sortie"
        }
        db.garminActivityDao().insert(garmin.copy(id = 0, sortieId = sortie.id))
    }

    /**
     * Copy the most recent landed Flight Plan of this sortie's type onto the current PENDING sortie, and
     * move it to PLANNED. No generation is queued, so it works with the coach unreachable. Returns the ids of
     * this sortie's Flight Plan generations still open, for the caller to cancel: the copy is now that sortie's
     * plan.
     */
    suspend fun refly(sortieId: Long): List<Long> = db.withTransaction {
        val sortie = db.sortieDao().get(sortieId)!!
        val mission = db.missionDao().get(sortie.missionId)!!
        check(mission.status == MissionStatus.ACTIVE) { "Mission must be ACTIVE" }
        val sorties = db.sortieDao().getForMission(mission.id)
        val current = currentSortie(sorties)
        check(current != null && current.id == sortieId) { "Sortie must be current" }
        check(sortie.state == SortieState.PENDING) { "Sortie must be PENDING" }

        val source = chooseReflySource(sortie, reflyCandidates(db.sortieDao(), db.flightPlanDao(), sortie))
        check(source != null) { "No landed Flight Plan to re-fly" }

        val sourcePlan = db.flightPlanDao().getPlan(source.sortie.id)!!
        db.flightPlanDao().writePlan(sortieId, reflyDraft(sourcePlan))
        // markPlanned, not advance: the copy is what prepares this sortie, and advance would prepare the next one.
        db.sortieDao().update(markPlanned(sortie))
        db.generationDao().getOpenFlightPlanForSortie(sortieId).map { it.id }
    }

    /**
     * Ask Mission Control for a fresh Flight Plan for [sortieId] (DESIGN.md §7.2's "Regenerate" trigger): insert
     * one new QUEUED FLIGHT_PLAN [Generation] row and hand back this sortie's other open Flight Plan ids for the
     * caller to cancel, which is §7.3's supersede rule — the new request is now the sortie's current generation
     * and the older one's result will be dropped. The plan the sortie already holds is untouched, so a PLANNED
     * sortie stays PLANNED and launchable until the new result replaces it. [onQueued] gets the new id only after
     * this transaction commits.
     *
     * Every refusal is an [IllegalStateException] and writes nothing. Being unconfigured is one of them here,
     * unlike [confirm] and [retryOutline], which report it as [ConfirmOutcome.CoachNotConfigured]: a regenerate
     * has no outcome to branch on, and its caller treats every refusal the same way.
     *
     * LaunchpadState's `regenerateAvailable` mirrors the two settings checks below through [coachConfigured] and
     * [generateRunPlans]; this function stays the authority.
     */
    suspend fun regenerateFlightPlan(sortieId: Long, onQueued: (Long) -> Unit = {}): List<Long> {
        val settings = settingsStore.settings.first()
        check(coachIsConfigured(settings.daemonHost, settings.daemonToken)) {
            "Can't ask Mission Control for a Flight Plan with no host and token"
        }
        var queued: Long? = null
        val supersededIds = db.withTransaction {
            val sortie = db.sortieDao().get(sortieId)!!
            val mission = db.missionDao().get(sortie.missionId)!!
            check(mission.status == MissionStatus.ACTIVE) { "Mission must be ACTIVE" }
            check(mission.weekStart == currentWeekOf()) {
                "Can only regenerate a sortie of the current week"
            }
            val current = currentSortie(db.sortieDao().getForMission(mission.id))
            check(current != null && current.id == sortieId) { "Sortie must be current" }
            check(sortie.state == SortieState.PENDING || sortie.state == SortieState.PLANNED) {
                "Sortie must be PENDING or PLANNED"
            }
            // DESIGN.md §7.2: a run sortie with run generation off is never sent to the coach, and this is the
            // only place that can enforce it — the worker never reads the toggle.
            check(sortie.type != SortieType.RUN || settings.generateRunPlans) {
                "Run sorties aren't sent to Mission Control while 'Generate run plans' is off"
            }
            // Read the open rows before the insert: getOpenFlightPlanForSortie is newest first, so reading them
            // afterwards would hand the row this operation just queued back to the caller to cancel.
            val toCancel = db.generationDao().getOpenFlightPlanForSortie(sortieId).map { it.id }
            queued = db.generationDao().insert(
                Generation(
                    kind = GenerationKind.FLIGHT_PLAN,
                    missionId = mission.id,
                    sortieId = sortieId,
                    status = GenerationStatus.QUEUED,
                    createdAt = clock.millis(),
                )
            )
            toCancel
        }
        queued?.let(onQueued)
        return supersededIds
    }

    /**
     * Swap the current sortie's type mid-week (DESIGN.md §4.1, §5.1, §9, amended 2026-11-23): a run day becomes
     * a lift day, or a lift day a run day. The Mission keeps its id, its length and every other letter — only the
     * letter at the swapped sortie's own index moves, so the week is still the same week.
     *
     * The gates are [regenerateFlightPlan]'s, plus a state gate: a swap needs a sortie that has not flown, because
     * IN_FLIGHT, LANDED and SCRUBBED already have a history row saying what actually happened. `PLANNED → PENDING`
     * is legal for the swap alone (Sorties.kt:12); no other action takes a planned sortie back to pending.
     *
     * The plan the sortie held is deleted, not rewritten: a lift plan's exercises and a run plan's segments are not
     * the same shape, and the coach's rawJson describes the type it was asked for. After the flip the sortie is
     * prepared the way [advance] prepares a current PENDING sortie — the simple "Run" draft when run generation is
     * off, otherwise a FLIGHT_PLAN generation, but only when the coach is configured. A swap that needs a coach
     * that is not configured still swaps and leaves the sortie PENDING, exactly as activation leaves it.
     *
     * Returns the FLIGHT_PLAN generations that were open for this sortie before the swap, for the caller to cancel
     * after this commits (GenerationCanceller.kt:70). They are read before anything is written because [advance]
     * hands back an already-open row instead of queueing a second one, and none is marked CANCELLED here:
     * GenerationCanceller skips a row that is not QUEUED or RUNNING.
     */
    suspend fun swapSortieType(sortieId: Long, onQueued: (Long) -> Unit = {}): List<Long> {
        val settings = settingsStore.settings.first()
        var queued: Long? = null
        val supersededIds = db.withTransaction {
            val sortie = db.sortieDao().get(sortieId)!!
            val mission = db.missionDao().get(sortie.missionId)!!
            check(mission.status == MissionStatus.ACTIVE) { "Mission must be ACTIVE" }
            check(mission.weekStart == currentWeekOf()) {
                "Can only swap a sortie of the current week"
            }
            val current = currentSortie(db.sortieDao().getForMission(mission.id))
            check(current != null && current.id == sortieId) { "Sortie must be current" }
            check(sortie.state == SortieState.PENDING || sortie.state == SortieState.PLANNED) {
                "Sortie must be PENDING or PLANNED"
            }

            val openIds = db.generationDao().getOpenFlightPlanForSortie(sortieId).map { it.id }

            db.flightPlanDao().deleteForSortie(sortieId)

            val (swappedMission, swappedSortie) =
                com.liftoff.app.domain.swapSortieType(mission, sortie)
            db.missionDao().update(swappedMission)
            db.sortieDao().update(swappedSortie)

            when (val preparation = prepareCurrent(swappedSortie, settings.generateRunPlans)) {
                is Preparation.SimplePlan -> {
                    db.flightPlanDao().writePlan(sortieId, preparation.draft)
                    db.sortieDao().update(markPlanned(swappedSortie))
                }
                is Preparation.AwaitGeneration -> {
                    if (coachIsConfigured(settings.daemonHost, settings.daemonToken)) {
                        queued = db.generationDao().insert(
                            Generation(
                                kind = GenerationKind.FLIGHT_PLAN,
                                missionId = mission.id,
                                sortieId = sortieId,
                                status = GenerationStatus.QUEUED,
                                createdAt = clock.instant().toEpochMilli()
                            )
                        )
                    }
                }
            }
            openIds
        }
        queued?.let(onQueued)
        return supersededIds
    }

    /**
     * Add a sortie the week didn't plan (DESIGN.md §4.1, §4.2, §9, amended 2026-11-26): the type's letter goes on
     * the end of [Mission.pattern] and a PENDING sortie takes the index that letter is at, so every earlier sortie
     * keeps its index, its Flight Plan and its history row. Only the current week, and only once it has been
     * confirmed — a DRAFT's pattern is edited and confirmed as a whole — and a week whose planned days are all
     * done reopens to take it (§4.2).
     *
     * [advance] then prepares the sortie that is current, which is the new one when the week reopened or every
     * earlier sortie has landed: the simple "Run" draft when run generation is off, otherwise a FLIGHT_PLAN
     * generation, and only when the coach is configured. A week that still has a sortie waiting takes the add and
     * nothing else.
     *
     * Nothing is deleted here, so no open generation goes stale and the caller has nothing to cancel; the one
     * generation this can queue is handed to [onQueued] after the transaction commits.
     */
    suspend fun addSortie(missionId: Long, type: SortieType, onQueued: (Long) -> Unit = {}) {
        val settings = settingsStore.settings.first()
        var queued: Long? = null
        db.withTransaction {
            val mission = db.missionDao().get(missionId)!!
            check(mission.weekStart == currentWeekOf()) { "Can only add a sortie to the current week" }
            check(mission.status == MissionStatus.ACTIVE || mission.status == MissionStatus.CLOSED) {
                "Mission must be confirmed"
            }
            check(mission.pattern.length < MAX_PATTERN_LENGTH) {
                "This week already holds $MAX_PATTERN_LENGTH sorties"
            }

            val (updatedMission, newSortie) = com.liftoff.app.domain.addSortie(mission, type)
            db.missionDao().update(updatedMission)
            db.sortieDao().insert(newSortie)

            queued = advance(missionId, settings)
        }
        queued?.let(onQueued)
    }

    /**
     * Start the current week over (DESIGN.md amendment 2026-10-31): delete its Mission, and with it every sortie,
     * Flight Plan and recorded set, then put a new DRAFT in its place with the same pattern, ready to edit and
     * Confirm. Landed and scrubbed sorties go too, so they leave history and the coach's prompts.
     *
     * Returns the ids of the week's generations still open, read before the delete, for the caller to cancel; a
     * worker that finishes first finds its Mission or sortie gone and refuses to store. Only the current week, and
     * only once it has been confirmed: a DRAFT has nothing to reset.
     */
    suspend fun resetWeek(missionId: Long): List<Long> = db.withTransaction {
        val mission = db.missionDao().get(missionId)!!
        check(mission.weekStart == currentWeekOf()) { "Can only reset the current week" }
        check(mission.status == MissionStatus.ACTIVE || mission.status == MissionStatus.CLOSED) {
            "Only a confirmed week can be reset"
        }
        val toCancel = db.generationDao().getOpenForMission(missionId).map { it.id }
        db.missionDao().deleteWeek(missionId)
        db.missionDao().insert(newDraft(mission.weekStart, mission.pattern))
        toCancel
    }

    /**
     * Store a validated coach plan on [sortieId]. `writePlan` replaces whatever plan that sortie already
     * holds — a repair round or a retry is the normal reason a second plan arrives — and the sortie moves to
     * PLANNED only when it was PENDING, so a plan that lands on a PLANNED sortie leaves it PLANNED.
     *
     * A plan for a sortie that is no longer current, or that the owner has already launched, landed or
     * scrubbed, changes nothing and says why: a generation can outlive the moment it was asked for. A plan of
     * the wrong type for the sortie is a caller bug — the validator already rejected that mismatch — so it
     * throws rather than refusing.
     */
    suspend fun storePlan(sortieId: Long, valid: CoachReplyResult.Valid): StoreOutcome =
        db.withTransaction {
            val sortie = db.sortieDao().get(sortieId)
                ?: return@withTransaction StoreOutcome.Refused("sortie $sortieId no longer exists")
            val mission = db.missionDao().get(sortie.missionId)
                ?: return@withTransaction StoreOutcome.Refused("sortie $sortieId has no mission")

            val draft = when (val plan = valid.plan) {
                is CoachLiftPlan -> {
                    require(sortie.type == SortieType.LIFT) {
                        "a lift plan cannot be stored on the ${sortie.type} sortie $sortieId"
                    }
                    coachLiftDraft(plan, valid.json)
                }
                is CoachRunPlan -> {
                    require(sortie.type == SortieType.RUN) {
                        "a run plan cannot be stored on the ${sortie.type} sortie $sortieId"
                    }
                    coachRunDraft(plan, valid.json)
                }
                else -> throw IllegalArgumentException(
                    "${plan::class.simpleName} is not a flight plan"
                )
            }

            if (mission.status != MissionStatus.ACTIVE) {
                return@withTransaction StoreOutcome.Refused("mission is ${mission.status}")
            }
            if (sortie.state != SortieState.PENDING && sortie.state != SortieState.PLANNED) {
                return@withTransaction StoreOutcome.Refused("sortie is ${sortie.state}")
            }
            val current = currentSortie(db.sortieDao().getForMission(mission.id))
            if (current == null || current.id != sortieId) {
                return@withTransaction StoreOutcome.Refused("sortie $sortieId is not the current sortie")
            }

            db.flightPlanDao().writePlan(sortieId, draft)
            if (sortie.state == SortieState.PENDING) db.sortieDao().update(markPlanned(sortie))
            StoreOutcome.Stored
        }

    /**
     * Move the week on after a sortie changed: close it when every sortie is done, otherwise prepare the sortie
     * that is now current. Returns the id of the FLIGHT_PLAN generation queued for that sortie — the row just
     * inserted, or the open row found instead of a second one — or null when the sortie needs no generation. The
     * caller schedules it once its own transaction has committed.
     */
    private suspend fun advance(missionId: Long, settings: Settings): Long? {
        val mission = db.missionDao().get(missionId)!!
        check(mission.status == MissionStatus.ACTIVE) { "Mission must be ACTIVE" }
        val sorties = db.sortieDao().getForMission(missionId)

        if (allSortiesDone(sorties)) {
            MissionLifecycle.requireTransition(mission.status, MissionStatus.CLOSED)
            db.missionDao().update(mission.copy(status = MissionStatus.CLOSED))
            return null
        }

        val current = currentSortie(sorties) ?: return null

        if (current.state == SortieState.PENDING) {
            val prep = prepareCurrent(current, settings.generateRunPlans)
            when (prep) {
                is com.liftoff.app.domain.Preparation.SimplePlan -> {
                    db.flightPlanDao().writePlan(current.id, prep.draft)
                    db.sortieDao().update(markPlanned(current))
                }
                is com.liftoff.app.domain.Preparation.AwaitGeneration -> {
                    if (!coachIsConfigured(settings.daemonHost, settings.daemonToken)) return null
                    val open = db.generationDao().getOpenFlightPlanForSortie(current.id)
                    if (open.isNotEmpty()) return open.first().id
                    return db.generationDao().insert(
                        Generation(
                            kind = GenerationKind.FLIGHT_PLAN,
                            missionId = missionId,
                            sortieId = current.id,
                            status = GenerationStatus.QUEUED,
                            createdAt = clock.millis(),
                        )
                    )
                }
            }
        }
        return null
    }

    /** The Monday of today's calendar week, which a week started early runs ahead of. */
    fun calendarWeekStart(): LocalDate = weekStartOf(clock.instant().atZone(zone()).toLocalDate())

    /** The week the app works in (§4.2): the calendar week, or the next one once it has been started early. */
    private suspend fun currentWeekOf(): LocalDate {
        val calendarWeek = calendarWeekStart()
        val started = db.missionDao().getByWeekStart(calendarWeek.plusWeeks(1)) != null
        return effectiveWeekStart(calendarWeek, started)
    }
}
