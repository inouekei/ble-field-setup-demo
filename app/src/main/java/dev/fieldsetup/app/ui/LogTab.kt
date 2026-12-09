package dev.fieldsetup.app.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fieldsetup.app.DeviceSession
import dev.fieldsetup.core.ProtocolEvent
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

@Composable
fun LogTab(session: DeviceSession) {
    val context = LocalContext.current
    val events by session.events.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    LaunchedEffect(events.size) {
        if (events.isNotEmpty()) listState.animateScrollToItem(events.lastIndex)
    }

    Column(Modifier.padding(16.dp).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row {
            Button(onClick = {
                val file = session.exportCsv(context.cacheDir)
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/csv")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, file.name)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(Intent.createChooser(send, "Export telemetry CSV"))
            }) {
                Icon(Icons.Default.Share, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Export CSV (${session.telemetryCount} rows)")
            }
        }
        Text("Protocol trace", style = MaterialTheme.typography.labelLarge)
        LazyColumn(state = listState) {
            items(events) { e ->
                val color = when (e.kind) {
                    ProtocolEvent.Kind.TX -> StateColors.discharging
                    ProtocolEvent.Kind.RX -> StateColors.charging
                    ProtocolEvent.Kind.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
                    ProtocolEvent.Kind.ERROR -> StateColors.fault
                }
                Text(
                    "${timeFormat.format(e.timestamp)} ${e.kind.name.padEnd(5)} ${e.message}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = color,
                )
            }
        }
    }
}
