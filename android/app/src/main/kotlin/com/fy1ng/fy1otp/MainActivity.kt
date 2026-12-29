package com.fy1ng.fy1otp

import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fy1ng.fy1otp.ui.MainScreen
import com.fy1ng.fy1otp.ui.MainViewModel
import com.fy1ng.fy1otp.ui.theme.Fy1OtpTheme
import com.fy1ng.fy1otp.ui.theme.resolveIsDarkTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Prevent Android Recents task snapshots on disk from capturing pairing tokens or server configs.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()

        setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val isDark = resolveIsDarkTheme(state.preferences.themeMode)

            SideEffect {
                val barStyle = if (isDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle,
                )
            }

            Fy1OtpTheme(themeMode = state.preferences.themeMode) {
                MainScreen(viewModel = viewModel)
            }
        }
    }
}
