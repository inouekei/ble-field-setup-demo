package dev.fieldsetup.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fieldsetup.app.DeviceSession
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiSecurity
import dev.fieldsetup.core.model.WifiState
import dev.fieldsetup.core.protocol.WifiValidator

@Composable
fun WifiTab(session: DeviceSession, enabled: Boolean) {
    val wifi by session.wifiStatus.collectAsStateWithLifecycle()
    var ssid by rememberSaveable { mutableStateOf("") }
    // Deliberately not rememberSaveable: don't persist the passphrase in saved instance state.
    var passphrase by androidx.compose.runtime.remember { mutableStateOf("") }
    var security by rememberSaveable { mutableStateOf(WifiSecurity.WPA2_PSK) }
    var showPass by rememberSaveable { mutableStateOf(false) }

    val creds = WifiCredentials(ssid, if (security == WifiSecurity.OPEN) "" else passphrase, security)
    val errors = WifiValidator.validate(creds).associate { it.field to it.message }

    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(Modifier.fillMaxWidth()) {
            val w = wifi
            val text = when (w?.state) {
                null -> "Unknown"
                WifiState.NOT_CONFIGURED -> "Not configured"
                WifiState.CONNECTING -> "Joining network…"
                WifiState.CONNECTED -> "Connected" + (w.rssi?.let { " · $it dBm" } ?: "")
                WifiState.FAILED -> "Failed to join. Check the passphrase and that the network is 2.4 GHz."
            }
            Text("Device Wi-Fi: $text", Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
        }

        Text(
            "Send the site's Wi-Fi credentials to the device over BLE, so it can report to the cloud.",
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = ssid,
            onValueChange = { ssid = it },
            label = { Text("SSID") },
            isError = ssid.isNotEmpty() && errors["ssid"] != null,
            supportingText = errors["ssid"]?.takeIf { ssid.isNotEmpty() }?.let { { Text(it) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WifiSecurity.entries.forEach { s ->
                FilterChip(selected = security == s, onClick = { security = s }, label = { Text(s.name.replace('_', ' ')) })
            }
        }
        if (security != WifiSecurity.OPEN) {
            OutlinedTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = { Text("Passphrase") },
                isError = passphrase.isNotEmpty() && errors["passphrase"] != null,
                supportingText = errors["passphrase"]?.takeIf { passphrase.isNotEmpty() }?.let { { Text(it) } },
                singleLine = true,
                visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { showPass = !showPass }) {
                        Icon(
                            if (showPass) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (showPass) "Hide passphrase" else "Show passphrase",
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Button(enabled = enabled && errors.isEmpty(), onClick = { session.provisionWifi(creds) }) {
            Text("Send to device")
        }
        if (session.isDemo) {
            Text(
                "Demo tip: the passphrase \"wrongpassword\" makes the simulated device fail to join.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
