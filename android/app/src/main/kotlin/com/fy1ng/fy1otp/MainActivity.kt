package com.fy1ng.fy1otp

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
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

        setContent {
            Fy1OtpTheme {
                MainScreen(viewModel = viewModel)
            }
        }
    }
}
