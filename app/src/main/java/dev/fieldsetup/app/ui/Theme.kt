package dev.fieldsetup.app.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val Green = Color(0xFF0B6E4F)
private val Amber = Color(0xFFF2A541)

private val Light = lightColorScheme(primary = Green, secondary = Amber)
private val Dark = darkColorScheme(primary = Color(0xFF6FD6A8), secondary = Amber)

/** Semantic colours for device states, consistent across light and dark themes. */
object StateColors {
    val charging = Color(0xFF2E9E5B)
    val discharging = Color(0xFF2F7FD1)
    val idle = Color(0xFF8A8F98)
    val fault = Color(0xFFD64545)
}

@Composable
fun FieldSetupTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = when {
        // Field tools benefit from a consistent brand look, but respect Material You where present.
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(LocalContext.current) else dynamicLightColorScheme(LocalContext.current)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
