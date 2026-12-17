package dev.fieldsetup.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.TextButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fieldsetup.app.DeviceSession
import dev.fieldsetup.core.connection.ConnectionState
import dev.fieldsetup.core.connection.Recovery

private enum class DeviceTab(val title: String) { STATUS("Status"), SETTINGS("Settings"), WIFI("Wi-Fi"), LOG("Log") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceScreen(session: DeviceSession, onClose: () -> Unit) {
    val connection by session.connectionState.collectAsStateWithLifecycle()
    val busy by session.busy.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(session) {
        session.messages.collect { snackbar.showSnackbar(it) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(session.displayName) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Disconnect")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            ConnectionBanner(connection, isDemo = session.isDemo)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.size(4.dp))
            PrimaryTabRow(selectedTabIndex = tab) {
                DeviceTab.entries.forEachIndexed { i, t ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t.title) })
                }
            }
            val ready = connection is ConnectionState.Ready
            when (DeviceTab.entries[tab]) {
                DeviceTab.STATUS -> StatusTab(session, ready)
                DeviceTab.SETTINGS -> SettingsTab(session, ready && !busy)
                DeviceTab.WIFI -> WifiTab(session, ready && !busy)
                DeviceTab.LOG -> LogTab(session)
            }
        }
    }
}

/** Always visible, so an installer never acts on stale values without knowing it. */
@Composable
private fun ConnectionBanner(state: ConnectionState, isDemo: Boolean) {
    val context = LocalContext.current
    val (text, color) = when (state) {
        ConnectionState.Disconnected -> "Disconnected" to StateColors.idle
        ConnectionState.Connecting -> "Connecting…" to StateColors.discharging
        ConnectionState.Initializing -> "Setting up connection…" to StateColors.discharging
        ConnectionState.Pairing ->
            (if (isDemo) "Pairing (simulated)…" else "Pairing: type the 6-digit code shown on the device") to
                StateColors.discharging
        is ConnectionState.Ready -> "Connected · MTU ${state.mtu}" to StateColors.charging
        is ConnectionState.Reconnecting ->
            "Connection lost. Retrying (attempt ${state.attempt}) in ${state.nextRetryMs / 1000.0}s" to
                MaterialTheme.colorScheme.secondary
        is ConnectionState.Failed -> "Failed: ${state.reason}" to StateColors.fault
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(color.copy(alpha = 0.15f))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state is ConnectionState.Connecting || state is ConnectionState.Initializing ||
            state is ConnectionState.Pairing || state is ConnectionState.Reconnecting
        ) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = color)
        } else {
            Spacer(
                Modifier
                    .size(10.dp)
                    .background(color, CircleShape),
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
        if (state is ConnectionState.Failed && state.recovery == Recovery.OPEN_BLUETOOTH_SETTINGS) {
            TextButton(onClick = { openBluetoothSettings(context) }) { Text("Bluetooth settings") }
        }
    }
}
