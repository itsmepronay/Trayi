package com.onlinesimpletools

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.theme.TrayiTheme

class MainActivity : ComponentActivity() {

    private val appContainer by lazy { TrayiContainer.forAndroid(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val viewModel: TrayiViewModel = viewModel(
                factory = TrayiViewModel.factory(appContainer),
            )
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            TrayiTheme(themePreference = uiState.themePreference) {
                TrayiApp(viewModel = viewModel)
            }
        }
    }
}
