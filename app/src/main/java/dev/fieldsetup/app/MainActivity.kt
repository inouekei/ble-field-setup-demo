package dev.fieldsetup.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.fieldsetup.app.ui.DeviceScreen
import dev.fieldsetup.app.ui.FieldSetupTheme
import dev.fieldsetup.app.ui.ScanScreen

class MainActivity : ComponentActivity() {
    private val viewModel: FieldSetupViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            FieldSetupTheme {
                val session by viewModel.session.collectAsStateWithLifecycle()
                val current = session
                if (current == null) {
                    ScanScreen(viewModel)
                } else {
                    BackHandler { viewModel.closeSession() }
                    DeviceScreen(current, onClose = viewModel::closeSession)
                }
            }
        }
    }
}
