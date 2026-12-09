package dev.fieldsetup.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke

/** Minimal dependency-free line chart for live telemetry. */
@Composable
fun LineChart(
    values: List<Float>,
    range: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    zeroLine: Boolean = false,
) {
    val lineColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        fun y(v: Float): Float {
            val t = (v.coerceIn(range.start, range.endInclusive) - range.start) / (range.endInclusive - range.start)
            return size.height * (1 - t)
        }
        // frame
        drawLine(gridColor, Offset(0f, 0f), Offset(size.width, 0f))
        drawLine(gridColor, Offset(0f, size.height), Offset(size.width, size.height))
        if (zeroLine) {
            drawLine(
                gridColor,
                Offset(0f, y(0f)),
                Offset(size.width, y(0f)),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f)),
            )
        }
        if (values.size < 2) return@Canvas
        val step = size.width / (values.size - 1)
        val path = Path().apply {
            moveTo(0f, y(values[0]))
            values.drop(1).forEachIndexed { i, v -> lineTo((i + 1) * step, y(v)) }
        }
        drawPath(path, lineColor, style = Stroke(width = 4f))
    }
}
