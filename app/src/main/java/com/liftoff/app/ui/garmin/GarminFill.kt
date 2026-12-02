package com.liftoff.app.ui.garmin

import com.liftoff.app.data.GarminActivity
import com.liftoff.app.garmin.GarminException
import com.liftoff.app.garmin.GarminRun
import com.liftoff.app.garmin.GarminRuns
import com.liftoff.app.garmin.RunPrefill
import com.liftoff.app.garmin.metersToDistance
import com.liftoff.app.garmin.prefillFor
import com.liftoff.app.garmin.runSeconds
import com.liftoff.app.garmin.startedAt
import com.liftoff.app.settings.DistanceUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

/** Where "Fill from Garmin" is. Only [Linked] carries a run that Land will attach. */
sealed interface GarminFill {
    data object Idle : GarminFill
    data object Loading : GarminFill
    data class Choose(val choices: List<GarminChoice>) : GarminFill
    data class Linked(val activity: GarminActivity, val label: String, val prefill: RunPrefill) : GarminFill
    data class Failed(val message: String) : GarminFill
}

data class GarminChoice(val run: GarminRun, val label: String)

/**
 * The fetch-and-pick behind "Fill from Garmin", shared by the in-flight Land dialog and the Launchpad's
 * "Land from Garmin". Nothing here lands anything: the screen reads [linked] when the owner presses Land.
 */
class GarminFillController(
    private val runs: GarminRuns,
    private val scope: CoroutineScope,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    val state = MutableStateFlow<GarminFill>(GarminFill.Idle)
    val view: StateFlow<GarminFill> get() = state

    val linked: GarminActivity? get() = (state.value as? GarminFill.Linked)?.activity

    /** Runs since [fromMillis]; one match is taken straight away, several are offered. */
    fun find(fromMillis: Long, anchorMillis: Long, unit: DistanceUnit) {
        if (state.value == GarminFill.Loading) return
        state.value = GarminFill.Loading
        scope.launch {
            state.value = try {
                val found = runs.candidates(fromMillis, anchorMillis)
                when (found.size) {
                    0 -> GarminFill.Failed("No unlinked Garmin run found for this sortie.")
                    1 -> link(found.single(), unit)
                    else -> GarminFill.Choose(found.map { GarminChoice(it, label(it, unit)) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GarminException) {
                GarminFill.Failed(e.message ?: "Couldn't reach Garmin.")
            }
        }
    }

    fun pick(choice: GarminChoice, unit: DistanceUnit) {
        state.value = GarminFill.Loading
        scope.launch {
            state.value = try {
                link(choice.run, unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GarminException) {
                GarminFill.Failed(e.message ?: "Couldn't reach Garmin.")
            }
        }
    }

    /** Drops the link; whatever is in the fields stays, as typed values. */
    fun clear() {
        state.value = GarminFill.Idle
    }

    private suspend fun link(run: GarminRun, unit: DistanceUnit): GarminFill.Linked =
        GarminFill.Linked(runs.toActivity(run), label(run, unit), prefillFor(run.summary, unit))

    private fun label(run: GarminRun, unit: DistanceUnit): String {
        val s = run.summary
        val start = startedAt(s)?.let { LABEL_TIME.format(Instant.ofEpochMilli(it).atZone(zone)) }
        val distance = s.distance?.let { "%.2f %s".format(Locale.ROOT, metersToDistance(it, unit), unit.name.lowercase()) }
        val time = runSeconds(s)?.roundToLong()?.let { "%d:%02d".format(Locale.ROOT, it / 60, it % 60) }
        return listOfNotNull(start, distance, time).joinToString(" · ").ifEmpty { s.activityName ?: "Garmin run" }
    }

    private companion object {
        val LABEL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.getDefault())
    }
}
