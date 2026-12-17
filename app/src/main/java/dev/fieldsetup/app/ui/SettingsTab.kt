package dev.fieldsetup.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fieldsetup.app.DeviceSession
import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.FaultCode
import dev.fieldsetup.core.model.OperatingMode
import dev.fieldsetup.core.protocol.ConfigValidator

/**
 * Installer settings form. Inputs are kept as text so partially typed values don't jump around,
 * and validated with the same rules the encoder enforces before anything is written.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsTab(session: DeviceSession, enabled: Boolean) {
    val deviceConfig by session.config.collectAsStateWithLifecycle()
    val deviceInfo by session.deviceInfo.collectAsStateWithLifecycle()
    val current = deviceConfig
    if (current == null) {
        Text("Reading settings from device…", Modifier.padding(16.dp))
        return
    }

    // Reset the form whenever the device confirms a new config.
    var mode by remember(current) { mutableStateOf(current.mode) }
    var maxPower by remember(current) { mutableStateOf(current.maxPowerWatts.toString()) }
    var socMin by remember(current) { mutableStateOf(current.socMinPercent.toString()) }
    var socMax by remember(current) { mutableStateOf(current.socMaxPercent.toString()) }
    var interval by remember(current) { mutableStateOf(current.reportIntervalMs.toString()) }

    val draft = DeviceConfig(
        mode = mode,
        maxPowerWatts = maxPower.toIntOrNull() ?: -1,
        socMinPercent = socMin.toIntOrNull() ?: -1,
        socMaxPercent = socMax.toIntOrNull() ?: -1,
        reportIntervalMs = interval.toIntOrNull() ?: -1,
    )
    val errors = ConfigValidator.validate(draft).associate { it.field to it.message }
    val dirty = draft != current

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Operating mode", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OperatingMode.entries.forEach { m ->
                FilterChip(
                    selected = mode == m,
                    onClick = { mode = m },
                    label = { Text(m.name.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }) },
                )
            }
        }

        NumberField("Max power (W)", maxPower, { maxPower = it }, errors["maxPowerWatts"])
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField("Min SOC (%)", socMin, { socMin = it }, errors["socMinPercent"], Modifier.weight(1f))
            NumberField("Max SOC (%)", socMax, { socMax = it }, errors["socMaxPercent"], Modifier.weight(1f))
        }
        NumberField("Report interval (ms)", interval, { interval = it }, errors["reportIntervalMs"])

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = enabled && dirty && errors.isEmpty(),
                onClick = { session.applyConfig(draft) },
            ) { Text("Write to device") }
            OutlinedButton(enabled = dirty, onClick = {
                mode = current.mode
                maxPower = current.maxPowerWatts.toString()
                socMin = current.socMinPercent.toString()
                socMax = current.socMaxPercent.toString()
                interval = current.reportIntervalMs.toString()
            }) { Text("Revert") }
        }
        Text(
            "Values are read back after writing to confirm the device stored them.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text("Maintenance", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = enabled, onClick = { session.send(DeviceCommand.Reboot, "Reboot requested") }) {
                Text("Reboot")
            }
            // Production firmware ignores this command; only the simulator and "-demo" builds accept it.
            if (session.isDemo || deviceInfo?.firmwareVersion?.endsWith("-demo") == true) {
                OutlinedButton(
                    enabled = enabled,
                    onClick = {
                        session.send(DeviceCommand.SimulateFault(FaultCode.OVER_TEMPERATURE), "Demo fault injected")
                    },
                ) { Text("Inject demo fault") }
            }
        }

        if (!session.isDemo) {
            val context = LocalContext.current
            Text("Security", style = MaterialTheme.typography.labelLarge)
            OutlinedButton(onClick = { openBluetoothSettings(context) }) { Text("Forget this device on this phone") }
            Text(
                "Opens Bluetooth settings: choose the device, then Forget. To pair again, press the BOOT button " +
                    "on the device first. Holding BOOT for 5 seconds makes the device forget every phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun NumberField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    error: String?,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onChange(v.filter(Char::isDigit).take(6)) },
        label = { Text(label) },
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}
