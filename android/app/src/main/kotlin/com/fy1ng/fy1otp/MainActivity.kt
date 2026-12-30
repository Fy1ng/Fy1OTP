package com.fy1ng.fy1otp

import android.app.ActivityManager
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fy1ng.fy1otp.ui.MainScreen
import com.fy1ng.fy1otp.ui.MainViewModel
import com.fy1ng.fy1otp.ui.theme.Fy1OtpTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val lightBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(
            statusBarStyle = lightBarStyle,
            navigationBarStyle = lightBarStyle,
        )

        val initialExclude = Fy1OtpApp.containerOrNull(this)
            ?.credentialStore
            ?.preferences
            ?.value
            ?.excludeFromRecents == true
        applyExcludeFromRecents(initialExclude)

        setContent {
            Fy1OtpTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                LaunchedEffect(state.preferences.excludeFromRecents) {
                    applyExcludeFromRecents(state.preferences.excludeFromRecents)
                }
                MainScreen(viewModel = viewModel)
            }
        }
    }

    private fun applyExcludeFromRecents(exclude: Boolean) {
        try {
            val am = getSystemService(ActivityManager::class.java) ?: return
            for (task in am.appTasks.orEmpty()) {
                try {
                    task.setExcludeFromRecents(exclude)
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }
}
