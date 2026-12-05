package com.liftoff.app.ui.control

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.liftoff.app.garmin.GarminException
import com.liftoff.app.settings.SettingsStore
import com.liftoff.app.ui.theme.Ink
import com.liftoff.app.ui.theme.LiftoffType
import com.liftoff.app.ui.theme.Muted
import com.liftoff.app.ui.theme.Red
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The GARMIN card: the key, whether it's shown, the last test, and when the key last worked. */
data class GarminSettingsState(
    val key: String = "",
    val keyVisible: Boolean = false,
    val testing: Boolean = false,
    val testResult: String? = null,
    val testFailed: Boolean = false,
    val lastSuccessAt: Long? = null,
)

/** Plain state holder for the GARMIN card, like ConnectionViewModel. The test is handed in. */
class GarminSettingsViewModel(
    private val store: SettingsStore,
    private val scope: CoroutineScope,
    private val testGarmin: suspend () -> Unit,
) {
    private val _state = MutableStateFlow(GarminSettingsState())
    val state: StateFlow<GarminSettingsState> = _state

    init {
        scope.launch {
            val settings = store.settings.first()
            _state.value = _state.value.copy(key = settings.garminApiKey, lastSuccessAt = settings.garminLastSuccessAt)
        }
    }

    fun setKey(value: String) {
        // A different key has never worked yet, so the old key's time is dropped with it.
        val changed = value.trim() != _state.value.key.trim()
        _state.value = _state.value.copy(
            key = value,
            testResult = null,
            lastSuccessAt = if (changed) null else _state.value.lastSuccessAt,
        )
        scope.launch { store.setGarminApiKey(value.trim()) }
    }

    fun toggleKeyVisibility() {
        _state.value = _state.value.copy(keyVisible = !_state.value.keyVisible)
    }

    fun test() {
        if (_state.value.testing) return
        _state.value = _state.value.copy(testing = true, testResult = "Asking Garmin…", testFailed = false)
        scope.launch {
            val (message, failed) = try {
                testGarmin()
                "Garmin answered. Runs can be filled from Garmin." to false
            } catch (e: CancellationException) {
                throw e
            } catch (e: GarminException) {
                (e.message ?: "Garmin couldn't be reached.") to true
            }
            val lastSuccess = store.settings.first().garminLastSuccessAt
            _state.value = _state.value.copy(
                testing = false,
                testResult = message,
                testFailed = failed,
                lastSuccessAt = lastSuccess,
            )
        }
    }
}

@Composable
internal fun GarminSection(state: GarminSettingsState, vm: GarminSettingsViewModel) {
    LabeledTextFieldWithIcon(
        label = "Personal API key",
        value = state.key,
        onChange = vm::setKey,
        visualTransformation = if (state.keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = vm::toggleKeyVisibility) {
                Icon(
                    imageVector = if (state.keyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = if (state.keyVisible) "Hide key" else "Show key",
                    tint = Ink,
                )
            }
        },
    )
    Text(
        text = "Create one at connect.garmin.com › Account settings › Personal API Key.",
        style = LiftoffType.note(),
        color = Muted,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    )
    BackupTextButton(
        text = "Test Garmin",
        onClick = vm::test,
        enabled = !state.testing && state.key.isNotBlank(),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
    state.testResult?.let {
        Text(
            text = it,
            style = LiftoffType.note(),
            color = if (state.testFailed) Red else Ink,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        )
    }
    Text(
        text = state.lastSuccessAt?.let { "Last worked ${LAST_SUCCESS.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()))}" }
            ?: "Not used yet",
        style = LiftoffType.note(),
        color = Muted,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    )
}

private val LAST_SUCCESS: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.getDefault())
