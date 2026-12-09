package dev.fieldsetup.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fieldsetup.app.DeviceSession
import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceStatus
import dev.fieldsetup.core.model.FaultCode
import dev.fieldsetup.core.model.OperatingState
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatusTab(session: DeviceSession, ready: Boolean) {
    val status by session.status.collectAsStateWithLifecycle()
    val history by session.history.collectAsStateWithLifecycle()
    val info by session.deviceInfo.collectAsStateWithLifecycle()
    val quality by session.linkQuality.collectAsStateWithLifecycle()

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val s = status
        if (s == null) {
            Text("Waiting for first status update…")
            return@Column
        }
        if (s.state == OperatingState.FAULT) FaultCard(s, enabled = ready) {
            session.send(DeviceCommand.ClearFault, "Fault clear requested")
        }

        StateHeadline(s)

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Metric("Voltage", "%.1f V".format(Locale.ROOT, s.voltage))
            Metric("Current", "%.1f A".format(Locale.ROOT, s.current))
            Metric("Power", "%.2f kW".format(Locale.ROOT, s.powerWatts / 1000))
            Metric("Temp", "${s.temperatureC} °C")
            Metric("Uptime", formatUptime(s.uptimeSeconds))
        }

        Text("State of charge (last ${history.size} samples)", style = MaterialTheme.typography.labelLarge)
        LineChart(
            values = history.map { it.socPercent.toFloat() },
            range = 0f..100f,
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp),
        )
        Text("Power (kW)", style = MaterialTheme.typography.labelLarge)
        LineChart(
            values = history.map { (it.powerWatts / 1000).toFloat() },
            range = -22f..22f,
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp),
            zeroLine = true,
        )

        Text(
            "Link: ${quality.received} packets, ${quality.missed} missed " +
                "(%.1f%% loss)".format(Locale.ROOT, quality.lossRate * 100),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        info?.let {
            Text(
                "Model ${it.model} · FW ${it.firmwareVersion} · S/N ${it.serialNumber}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = ready, onClick = { session.send(DeviceCommand.Identify, "Device LED is blinking") }) {
                Text("Identify")
            }
            if (session.isDemo) {
                OutlinedButton(onClick = session::simulateLinkLoss) { Text("Simulate link loss") }
            }
        }
    }
}

@Composable
private fun StateHeadline(s: DeviceStatus) {
    val color = when (s.state) {
        OperatingState.CHARGING -> StateColors.charging
        OperatingState.DISCHARGING -> StateColors.discharging
        OperatingState.IDLE -> StateColors.idle
        OperatingState.FAULT -> StateColors.fault
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("${s.socPercent}%", style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
        Column {
            Text(s.state.name.lowercase().replaceFirstChar { it.uppercase() }, color = color, style = MaterialTheme.typography.titleLarge)
            Text("State of charge", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Metric(label: String, value: String) {
    AssistChip(onClick = {}, label = { Text("$label  $value") })
}

@Composable
private fun FaultCard(s: DeviceStatus, enabled: Boolean, onClear: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = StateColors.fault.copy(alpha = 0.15f))) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val description = s.fault?.description ?: "Unknown fault (newer firmware?)"
            Text("Fault 0x%04X: %s".format(s.errorCode, description), style = MaterialTheme.typography.titleMedium)
            Text(hintFor(s.fault), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(enabled = enabled, onClick = onClear) { Text("Clear fault") }
        }
    }
}

/** Field-oriented next step, not just an error code. */
private fun hintFor(fault: FaultCode?): String = when (fault) {
    FaultCode.OVER_VOLTAGE, FaultCode.UNDER_VOLTAGE -> "Check DC wiring and the battery breaker, then clear."
    FaultCode.OVER_TEMPERATURE -> "Let the unit cool down and check ventilation clearance before clearing."
    FaultCode.GROUND_FAULT -> "Do not clear until insulation has been checked by a qualified electrician."
    FaultCode.COMM_TIMEOUT -> "Check the Wi-Fi tab: the unit may have lost its network."
    else -> "Contact support with the exported CSV log."
}

private fun formatUptime(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    return if (h > 0) "${h}h ${m}m" else "${m}m ${seconds % 60}s"
}
