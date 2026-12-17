package com.google.weatherapp

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.weatherapp.notification.WeatherNotificationHelper
import com.google.weatherapp.theme.WeatherAppTheme
import com.google.weatherapp.ui.WeatherScreen
import com.google.weatherapp.ui.WeatherViewModel

data class NotificationDeepLink(
    val action: String,
    val mapLayerName: String? = null,
    val seq: Long = System.nanoTime()
)

class MainActivity : ComponentActivity() {

    private val viewModel: WeatherViewModel by viewModels()
    private var pendingDeepLink by mutableStateOf<NotificationDeepLink?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleNotificationIntent(intent)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        setContent {
            WeatherAppTheme {
                WeatherScreen(
                    viewModel = viewModel,
                    pendingDeepLink = pendingDeepLink,
                    onConsumeDeepLink = { pendingDeepLink = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val action = intent?.getStringExtra(WeatherNotificationHelper.EXTRA_DEEP_LINK_ACTION) ?: return
        val layer = intent.getStringExtra(WeatherNotificationHelper.EXTRA_MAP_LAYER)
        pendingDeepLink = NotificationDeepLink(action = action, mapLayerName = layer)
    }
}
