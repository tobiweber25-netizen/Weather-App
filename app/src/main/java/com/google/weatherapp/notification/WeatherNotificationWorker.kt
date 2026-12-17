package com.google.weatherapp.notification

import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.google.weatherapp.R
import com.google.weatherapp.data.local.NetworkStatusHelper
import com.google.weatherapp.data.local.WeatherLocalDataSource
import com.google.weatherapp.widget.WeatherWidgetUpdater
import java.time.LocalTime
import java.time.ZoneId

class WeatherNotificationWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return createForegroundInfo(applicationContext)
    }

    override suspend fun doWork(): Result {
        val prefs = NotificationPreferences(applicationContext)
        if (!prefs.isWeatherNotificationsEnabled) {
            return Result.success()
        }

        val type = inputData.getString(KEY_NOTIFICATION_TYPE) ?: TYPE_PERIODIC_CHECK

        if (type == TYPE_PERIODIC_CHECK) {
            val zoneId = ZoneId.systemDefault()
            val nowMs = System.currentTimeMillis()
            val nowTime = LocalTime.now(zoneId)
            val needsMorningCatchup = prefs.canPostMorningNotification(nowMs, zoneId) &&
                WeatherNotificationScheduler.isWithinMorningCatchupWindow(
                    nowHour = nowTime.hour,
                    nowMinute = nowTime.minute,
                    morningHour = prefs.morningHour,
                    morningMinute = prefs.morningMinute
                )
            val needsEveningCatchup = prefs.canPostEveningNotification(nowMs, zoneId) &&
                WeatherNotificationScheduler.isWithinEveningCatchupWindow(
                    nowHour = nowTime.hour,
                    nowMinute = nowTime.minute,
                    eveningHour = prefs.eveningHour,
                    eveningMinute = prefs.eveningMinute
                )
            if (WeatherNotificationScheduler.isQuietHours(
                    nowEpochMs = nowMs,
                    zoneId = zoneId,
                    startHour = prefs.quietHoursStartHour,
                    startMinute = prefs.quietHoursStartMinute,
                    endHour = prefs.quietHoursEndHour,
                    endMinute = prefs.quietHoursEndMinute,
                    enabled = prefs.isQuietHoursEnabled
                ) &&
                !needsMorningCatchup &&
                !needsEveningCatchup &&
                WeatherLocalDataSource(applicationContext).getDeviceWeather(maxAgeMs = OVERNIGHT_QUIET_CACHE_MAX_AGE_MS, now = nowMs) != null
            ) {
                WeatherNotificationScheduler.ensureAlarmsScheduled(applicationContext)
                return Result.success()
            }
        }

        // Notifications always follow where the device is; when offline, project the saved
        // 10-day forecast forward to today so briefings & forecast alerts keep working on trips.
        val cacheAgeLimitMs = if (type == TYPE_MORNING || type == TYPE_EVENING) {
            15 * 60 * 1000L
        } else {
            30 * 60 * 1000L
        }
        val deviceData = WeatherNotificationScheduler.fetchDeviceWeather(applicationContext, maxCacheAgeMs = cacheAgeLimitMs)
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
                // 1. Update widgets only when at least one widget is actually placed on the home/lock screen
                if (WeatherWidgetUpdater.hasActiveWidgets(applicationContext)) {
                    val fresh = WeatherWidgetUpdater.fetchFreshWeatherIfNeeded(applicationContext)
                    val widgetData = if (fresh != null && fresh.dailyList.isNotEmpty()) fresh else briefingData ?: deviceData
                    if (widgetData != null) {
                        try {
                            WeatherWidgetUpdater.updateAllWidgets(applicationContext, widgetData)
                        } catch (_: Exception) {
                            // Non-critical
                        }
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
        const val FOREGROUND_NOTIFICATION_ID = 4099
        private const val OVERNIGHT_QUIET_CACHE_MAX_AGE_MS = 90 * 60 * 1000L
        const val KEY_NOTIFICATION_TYPE = "key_notification_type"
        const val TYPE_MORNING = "TYPE_MORNING"
        const val TYPE_EVENING = "TYPE_EVENING"
        const val TYPE_PERIODIC_CHECK = "TYPE_PERIODIC_CHECK"
        const val TYPE_BACKGROUND_SYNC = "TYPE_BACKGROUND_SYNC"

        internal fun createForegroundInfo(
            context: Context,
            notificationFactory: (Context) -> android.app.Notification = ::buildForegroundNotification
        ): ForegroundInfo {
            runCatching { WeatherNotificationHelper.createNotificationChannels(context) }
            return ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notificationFactory(context))
        }

        private fun buildForegroundNotification(context: Context): android.app.Notification {
            return NotificationCompat.Builder(context, WeatherNotificationHelper.CHANNEL_FORECASTS)
                .setSmallIcon(R.drawable.ic_notification_weather)
                .setContentTitle("Almanac")
                .setContentText("Updating weather forecast…")
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
        }
    }
}
