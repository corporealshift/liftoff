package com.liftoff.app.ui.inflight

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.liftoff.app.settings.DistanceUnit
import com.liftoff.app.ui.garmin.GarminChoice
import com.liftoff.app.ui.garmin.GarminFill
import com.liftoff.app.ui.control.LabeledTextField
import com.liftoff.app.ui.theme.CardShape
import com.liftoff.app.ui.theme.Ink
import com.liftoff.app.ui.theme.Muted
import com.liftoff.app.ui.theme.Red
import com.liftoff.app.ui.theme.LiftoffType
import com.liftoff.app.ui.theme.Paper
import com.liftoff.app.ui.theme.PrimaryButton
import com.liftoff.app.ui.theme.UnderlinedTextButton

/**
 * Landing a run, with the distance and duration the owner chose to record. Same Paper-card shell as
 * LandConfirmDialog / ScrubDialogContent; the fields live in [RunLandDialogContent] so they can be
 * tested outside a Dialog, and the card reports what was typed rather than landing anything itself.
 */
@Composable
internal fun RunLandDialog(
    sortieNumber: Int,
    distanceUnit: DistanceUnit,
    errors: RunEntry.Invalid?,
    onLand: (distance: String, minutes: String, seconds: String) -> Unit,
    onDismiss: () -> Unit,
    garmin: GarminFill? = null,
    onFillFromGarmin: () -> Unit = {},
    onPickGarmin: (GarminChoice) -> Unit = {},
    onClearGarmin: () -> Unit = {},
    fromGarminOnly: Boolean = false,
) {
    Dialog(onDismissRequest = onDismiss) {
        RunLandDialogContent(
            sortieNumber = sortieNumber,
            distanceUnit = distanceUnit,
            errors = errors,
            onLand = onLand,
            onDismiss = onDismiss,
            garmin = garmin,
            onFillFromGarmin = onFillFromGarmin,
            onPickGarmin = onPickGarmin,
            onClearGarmin = onClearGarmin,
            fromGarminOnly = fromGarminOnly,
        )
    }
}

/**
 * Each field is remembered blank, so all three start empty every time the card enters composition. [garmin] is
 * null when no Garmin key is set, and the Garmin row is then absent. [fromGarminOnly] is the Launchpad's
 * "Land from Garmin": the sortie was never launched, so it lands only with a Garmin run linked.
 */
@Composable
internal fun RunLandDialogContent(
    sortieNumber: Int,
    distanceUnit: DistanceUnit,
    errors: RunEntry.Invalid?,
    onLand: (distance: String, minutes: String, seconds: String) -> Unit,
    onDismiss: () -> Unit,
    garmin: GarminFill? = null,
    onFillFromGarmin: () -> Unit = {},
    onPickGarmin: (GarminChoice) -> Unit = {},
    onClearGarmin: () -> Unit = {},
    fromGarminOnly: Boolean = false,
) {
    var distance by remember { mutableStateOf("") }
    var minutes by remember { mutableStateOf("") }
    var seconds by remember { mutableStateOf("") }

    // A newly linked run fills the fields once; the owner can still edit or clear them afterwards.
    val linked = garmin as? GarminFill.Linked
    LaunchedEffect(linked?.activity?.activityId) {
        if (linked != null) {
            distance = linked.prefill.distance
            minutes = linked.prefill.minutes
            seconds = linked.prefill.seconds
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Paper, CardShape)
            .border(BorderStroke(2.dp, Ink), CardShape)
            .padding(16.dp),
    ) {
        Text(
            text = if (fromGarminOnly) "Land sortie $sortieNumber from Garmin?" else "Land sortie $sortieNumber?",
            style = LiftoffType.cardTitle(),
            color = Ink,
            modifier = Modifier.padding(bottom = 16.dp),
        )
        if (garmin != null) {
            GarminRow(garmin, onFillFromGarmin, onPickGarmin, onClearGarmin)
            Spacer(Modifier.height(12.dp))
        }
        LabeledTextField(
            label = "Distance (${distanceUnitWord(distanceUnit)})",
            value = distance,
            onChange = { distance = it },
            keyboardType = KeyboardType.Decimal,
            error = errors?.distanceError,
        )
        // Minutes and seconds are one duration, so they share a row and read as a single value.
        // LabeledTextField fills its own width and takes no Modifier, so each half needs a box.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                LabeledTextField(
                    label = "Duration (min)",
                    value = minutes,
                    onChange = { minutes = it },
                    keyboardType = KeyboardType.Decimal,
                    error = errors?.minutesError,
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                LabeledTextField(
                    label = "Seconds",
                    value = seconds,
                    onChange = { seconds = it },
                    keyboardType = KeyboardType.Number,
                    error = errors?.secondsError,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Both buttons fillMaxWidth() after the caller's modifier, so each needs a weight.
            // Land is always enabled: all three fields are optional, so blank lands with both null.
            PrimaryButton(
                text = "Land",
                height = 48.dp,
                // From the Launchpad there is nothing to land without a linked run.
                onClick = { if (!fromGarminOnly || linked != null) onLand(distance, minutes, seconds) },
                modifier = Modifier.weight(1f),
            )
            UnderlinedTextButton(
                text = "Cancel",
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** Fill from Garmin, its progress, the runs to pick from, or the run that is linked. */
@Composable
private fun GarminRow(
    garmin: GarminFill,
    onFill: () -> Unit,
    onPick: (GarminChoice) -> Unit,
    onClear: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (garmin) {
            GarminFill.Idle -> UnderlinedTextButton(text = "Fill from Garmin", onClick = onFill)
            GarminFill.Loading -> Text("Asking Garmin…", style = LiftoffType.note(), color = Muted)
            is GarminFill.Choose -> {
                Text("Which run?", style = LiftoffType.note(), color = Ink)
                garmin.choices.forEach { choice ->
                    UnderlinedTextButton(text = choice.label, onClick = { onPick(choice) })
                }
            }
            is GarminFill.Linked -> {
                Text("From Garmin: ${garmin.label}", style = LiftoffType.note(), color = Ink)
                UnderlinedTextButton(text = "Unlink", onClick = onClear)
            }
            is GarminFill.Failed -> {
                Text(garmin.message, style = LiftoffType.note(), color = Red)
                UnderlinedTextButton(text = "Try again", onClick = onFill)
            }
        }
    }
}

/** The lowercase unit word the rest of the screen prints (`5 mi`), not the enum's `MI`. */
private fun distanceUnitWord(unit: DistanceUnit): String = when (unit) {
    DistanceUnit.MI -> "mi"
    DistanceUnit.KM -> "km"
}
