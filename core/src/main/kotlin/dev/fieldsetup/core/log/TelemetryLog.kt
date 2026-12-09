package dev.fieldsetup.core.log

import dev.fieldsetup.core.model.DeviceStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class TelemetrySample(val timestamp: Instant, val status: DeviceStatus)

/**
 * Bounded in-memory buffer of telemetry, exportable as CSV so the installer can attach it
 * to a commissioning report or send it to support.
 */
class TelemetryLog(private val capacity: Int = 10_000) {
    private val samples = ArrayDeque<TelemetrySample>()

    val size: Int get() = synchronized(samples) { samples.size }

    fun add(sample: TelemetrySample) = synchronized(samples) {
        if (samples.size == capacity) samples.removeFirst()
        samples.addLast(sample)
    }

    fun snapshot(): List<TelemetrySample> = synchronized(samples) { samples.toList() }

    fun clear() = synchronized(samples) { samples.clear() }
}

object CsvExporter {
    const val HEADER =
        "timestamp,state,voltage_v,current_a,power_w,soc_pct,temperature_c,error_code,uptime_s,sequence"

    private val formatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    fun export(samples: List<TelemetrySample>, zone: ZoneId = ZoneId.systemDefault()): String =
        buildString {
            appendLine(HEADER)
            samples.forEach { appendLine(row(it, zone)) }
        }

    fun row(sample: TelemetrySample, zone: ZoneId = ZoneId.systemDefault()): String {
        val s = sample.status
        return listOf(
            formatter.format(sample.timestamp.atZone(zone)),
            s.state.name,
            "%.1f".format(java.util.Locale.ROOT, s.voltage),
            "%.1f".format(java.util.Locale.ROOT, s.current),
            "%.0f".format(java.util.Locale.ROOT, s.powerWatts),
            s.socPercent,
            s.temperatureC,
            "0x%04X".format(s.errorCode),
            s.uptimeSeconds,
            s.sequence,
        ).joinToString(",")
    }
}
