package com.google.weatherapp.notification

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.weatherapp.data.local.NetworkStatusHelper
import com.google.weatherapp.widget.WeatherWidgetUpdater
import java.time.LocalTime
import java.time.ZoneId

class WeatherNotificationWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val prefs = NotificationPreferences(applicationContext)
        if (!prefs.isWeatherNotificationsEnabled) {
            return Result.success()
        }

        val type = inputData.getString(KEY_NOTIFICATION_TYPE) ?: TYPE_PERIODIC_CHECK

        // Notifications always follow where the device is; when offline, project the saved
        // 10-day forecast forward to today so briefings & forecast alerts keep working on trips.
        val deviceData = WeatherNotificationScheduler.fetchDeviceWeather(applicationContext)
        val isOnline = NetworkStatusHelper.isOnline(applicationContext)
        val freshTodayData = deviceData?.takeIf { WeatherNotificationScheduler.isForToday(it) }
        val briefingData = freshTodayData
            ?: if (prefs.isOfflineForecastAlertsEnabled && (!isOnline || runAttemptCount >= 2 || type == TYPE_PERIODIC_CHECK)) {
                WeatherNotificationScheduler.resolveBriefingDataForNow(deviceData)
            } else {
                null
            }

        when (type) {
            TYPE_MORNING -> {
                WeatherNotificationScheduler.scheduleMorning(applicationContext)
                if (prefs.canPostMorningNotification()) {
                    if (briefingData != null) {
                        val posted = WeatherNotificationHelper.showMorningBriefingNotification(applicationContext, briefingData)
                        if (posted) {
                            prefs.recordMorningNotificationPosted()
                        }
                        if (briefingData.isOfflineData) {
                            WeatherNotificationScheduler.enqueueBackgroundSync(applicationContext)
                        }
                    } else if (isOnline && runAttemptCount < 3) {
                        return Result.retry()
                    }
                }
            }
            TYPE_EVENING -> {
                WeatherNotificationScheduler.scheduleEvening(applicationContext)
                if (prefs.canPostEveningNotification()) {
                    if (briefingData != null) {
                        val posted = WeatherNotificationHelper.showTomorrowWeatherNotification(applicationContext, briefingData)
                        if (posted) {
                            prefs.recordEveningNotificationPosted()
                        }
                        if (briefingData.isOfflineData) {
                            WeatherNotificationScheduler.enqueueBackgroundSync(applicationContext)
                        }
                    } else if (isOnline && runAttemptCount < 3) {
                        return Result.retry()
                    }
                }
            }
            TYPE_PERIODIC_CHECK, TYPE_BACKGROUND_SYNC -> {
                // 1. Update widgets with freshest data (or projected offline forecast when off-grid)
                val fresh = WeatherWidgetUpdater.fetchFreshWeatherIfNeeded(applicationContext)
                val widgetData = if (fresh != null && fresh.dailyList.isNotEmpty()) fresh else briefingData ?: deviceData
                if (widgetData != null) {
                    try {
                        WeatherWidgetUpdater.updateAllWidgets(applicationContext, widgetData)
                    } catch (_: Exception) {
                        // Non-critical
                    }
                }

                // 2. Event alerts only when the device location is known: never alert about another place.
                if (deviceData != null) {
                    WeatherNotificationScheduler.checkAndDispatchEventAlerts(applicationContext, deviceData)
                }

                // 3. Intelligent Catch-Up Delivery if scheduled time was missed (e.g. phone was off during alarm).
                // Alarms are scheduled on the device clock, so catch-up must use the device zone too,
                // even when the cached forecast belongs to a location in another timezone.
                val zoneId = ZoneId.systemDefault()
                val nowTime = LocalTime.now(zoneId)

                // Morning catchup (only AFTER morning time up to 11:30 AM)
                if (briefingData != null && WeatherNotificationScheduler.isWithinMorningCatchupWindow(
                        nowHour = nowTime.hour,
                        nowMinute = nowTime.minute,
                        morningHour = prefs.morningHour,
                        morningMinute = prefs.morningMinute
                    )
                ) {
                    if (prefs.canPostMorningNotification(zoneId = zoneId)) {
                        val posted = WeatherNotificationHelper.showMorningBriefingNotification(applicationContext, briefingData)
                        if (posted) {
                            prefs.recordMorningNotificationPosted(zoneId = zoneId)
                        }
                    }
                }

                // Evening catchup (only AFTER evening time up to 23:59)
                if (briefingData != null && WeatherNotificationScheduler.isWithinEveningCatchupWindow(
                        nowHour = nowTime.hour,
                        nowMinute = nowTime.minute,
                        eveningHour = prefs.eveningHour,
                        eveningMinute = prefs.eveningMinute
                    )
                ) {
                    if (prefs.canPostEveningNotification(zoneId = zoneId)) {
                        val posted = WeatherNotificationHelper.showTomorrowWeatherNotification(applicationContext, briefingData)
                        if (posted) {
                            prefs.recordEveningNotificationPosted(zoneId = zoneId)
                        }
                    }
                }

                // 4. Watchdog: ensure daily morning and evening alarms remain actively scheduled
                WeatherNotificationScheduler.ensureAlarmsScheduled(applicationContext)
            }
        }

        return Result.success()
    }

    companion object {
        const val KEY_NOTIFICATION_TYPE = "key_notification_type"
        const val TYPE_MORNING = "TYPE_MORNING"
        const val TYPE_EVENING = "TYPE_EVENING"
        const val TYPE_PERIODIC_CHECK = "TYPE_PERIODIC_CHECK"
        const val TYPE_BACKGROUND_SYNC = "TYPE_BACKGROUND_SYNC"
    }
}
