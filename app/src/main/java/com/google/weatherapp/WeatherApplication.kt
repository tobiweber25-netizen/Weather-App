package com.google.weatherapp

import android.app.Application
import com.google.weatherapp.data.api.ApiClient
import com.google.weatherapp.notification.WeatherNotificationHelper
import com.google.weatherapp.notification.WeatherNotificationScheduler

class WeatherApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ApiClient.init(this)
        WeatherNotificationHelper.createNotificationChannels(this)
        WeatherNotificationScheduler.ensureScheduled(this)
        com.google.weatherapp.data.local.MetarVerificationWorker.schedulePeriodic(this)
    }
}

