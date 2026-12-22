package com.google.weatherapp.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import com.google.weatherapp.MainActivity
import com.google.weatherapp.R
import com.google.weatherapp.data.local.NetworkStatusHelper
import com.google.weatherapp.data.local.WeatherLocalDataSource
import com.google.weatherapp.data.model.WeatherDashboardData
import com.google.weatherapp.data.repository.WeatherRepository
import com.google.weatherapp.location.LocationClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object WeatherWidgetUpdater {

    private val providerMap: List<Pair<Class<out BaseWeatherWidgetProvider>, WidgetKind>> = listOf(
        LockScreenWidgetReceiver::class.java to WidgetKind.LOCK_SCREEN,
        TodayCompactWidgetReceiver::class.java to WidgetKind.TODAY_COMPACT,
        TodayHybridWidgetReceiver::class.java to WidgetKind.TODAY_HYBRID,
        HourlyForecastWidgetReceiver::class.java to WidgetKind.HOURLY_FORECAST,
        DailyForecastWidgetReceiver::class.java to WidgetKind.DAILY_FORECAST
    )

    fun resolveWidgetKind(context: Context, appWidgetId: Int): WidgetKind {
        val manager = AppWidgetManager.getInstance(context) ?: return WidgetKind.TODAY_COMPACT
        val providerClass = manager.getAppWidgetInfo(appWidgetId)?.provider?.className
        return providerMap.firstOrNull { it.first.name == providerClass }?.second
            ?: WidgetKind.TODAY_COMPACT
    }

    fun hasActiveWidgets(context: Context): Boolean {
        val appContext = context.applicationContext
        return try {
            val manager = AppWidgetManager.getInstance(appContext) ?: return false
            providerMap.any { (cls, _) ->
                manager.getAppWidgetIds(ComponentName(appContext, cls)).isNotEmpty()
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun updateAllWidgets(context: Context, preloadedData: WeatherDashboardData? = null) {
        val appContext = context.applicationContext
        if (!hasActiveWidgets(appContext)) return
        val manager = AppWidgetManager.getInstance(appContext) ?: return
        val data = preloadedData ?: WeatherLocalDataSource(appContext).getLatestCachedWeatherForActiveLocation()

        providerMap.forEach { (cls, kind) ->
            val ids = manager.getAppWidgetIds(ComponentName(appContext, cls))
            ids.forEach { id ->
                updateSingleWidget(
                    context = appContext,
                    appWidgetManager = manager,
                    appWidgetId = id,
                    kind = kind,
                    preloadedData = data
                )
            }
        }
    }

    fun updateSingleWidget(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        kind: WidgetKind,
        options: Bundle? = null,
        preloadedData: WeatherDashboardData? = null
    ) {
        val appContext = context.applicationContext
        val opts = options ?: appWidgetManager.getAppWidgetOptions(appWidgetId)
        val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
            .takeIf { it > 0 } ?: kind.defaultWidthDp
        val maxH = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
            .takeIf { it > 0 }
            ?: opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0).takeIf { it > 0 }
            ?: kind.defaultHeightDp

        val style = WidgetPreferences(appContext).getBackgroundStyle(
            appWidgetId = appWidgetId,
            defaultStyle = kind.defaultBackgroundStyle
        )
        val data = preloadedData ?: WeatherLocalDataSource(appContext).getLatestCachedWeatherForActiveLocation()

        val bitmap = WeatherWidgetRenderer.renderWidgetBitmap(
            context = appContext,
            kind = kind,
            style = style,
            data = data,
            widthDp = minW,
            heightDp = maxH
        )

        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            appWidgetId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val layoutRes = if (kind == WidgetKind.LOCK_SCREEN) {
            R.layout.weather_widget_lockscreen
        } else {
            R.layout.weather_widget_canvas
        }
        val views = RemoteViews(appContext.packageName, layoutRes).apply {
            setImageViewBitmap(R.id.widget_canvas_image, bitmap)
            setOnClickPendingIntent(R.id.widget_root_container, pendingIntent)
        }

        appWidgetManager.updateAppWidget(appWidgetId, views)
    }

    internal fun lookupFreshCachedWeatherForWidget(
        localSource: WeatherLocalDataSource,
        cachedGpsCoords: com.google.weatherapp.location.Coordinates?
    ): WeatherDashboardData? {
        val customLoc = localSource.getSelectedCustomLocation()
        return if (customLoc != null && !customLoc.isCurrentGps) {
            localSource.getCachedWeatherForLocation(location = customLoc)
        } else {
            localSource.getCachedWeatherForLocation(
                location = null,
                gpsLatitude = cachedGpsCoords?.latitude,
                gpsLongitude = cachedGpsCoords?.longitude
            ) ?: localSource.getDeviceWeather(maxAgeMs = 30 * 60 * 1000L)
                ?.let { localSource.validateFreshForLocalDate(it) }
                ?: localSource.getCachedWeather()
        }
    }

    suspend fun fetchFreshWeatherIfNeeded(context: Context): WeatherDashboardData? {
        val appContext = context.applicationContext
        val localSource = WeatherLocalDataSource(appContext)
        val locationClient = LocationClient(appContext)
        val freshCached = lookupFreshCachedWeatherForWidget(
            localSource = localSource,
            cachedGpsCoords = locationClient.getCachedCoordinates()
        )
        val customLoc = localSource.getSelectedCustomLocation()
        if (freshCached != null) {
            localSource.updateActiveCacheSlot(data = freshCached, targetLocation = customLoc)
            return freshCached
        }

        if (!NetworkStatusHelper.isOnline(appContext)) {
            val cachedCoords = locationClient.getCachedCoordinates()
            return localSource.getOfflineWeatherForLocation(
                location = customLoc,
                gpsLatitude = cachedCoords?.latitude,
                gpsLongitude = cachedCoords?.longitude
            ) ?: localSource.getLatestCachedWeatherForActiveLocation()
        }

        val repo = WeatherRepository(localDataSource = localSource)
        return try {
            if (customLoc != null && !customLoc.isCurrentGps) {
                repo.getWeatherData(
                    latitude = customLoc.latitude,
                    longitude = customLoc.longitude,
                    resolvedLocationName = customLoc.name,
                    fallbackTimezone = customLoc.timezone,
                    targetLocation = customLoc
                )
            } else {
                val coords = locationClient.fetchLocation(forceFresh = false)
                if (coords != null) {
                    repo.getWeatherData(
                        latitude = coords.latitude,
                        longitude = coords.longitude,
                        resolvedLocationName = coords.locationName,
                        altitude = coords.altitude,
                        targetLocation = null
                    )
                } else {
                    // Never substitute a different saved city when GPS is unavailable.
                    localSource.getDeviceWeather()?.also {
                        localSource.updateActiveCacheSlot(data = it, targetLocation = null)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            localSource.getLatestCachedWeatherForActiveLocation()
        }
    }
}

abstract class BaseWeatherWidgetProvider(
    private val kind: WidgetKind
) : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val cached = WeatherLocalDataSource(context).getLatestCachedWeatherForActiveLocation()
        appWidgetIds.forEach { id ->
            WeatherWidgetUpdater.updateSingleWidget(
                context = context,
                appWidgetManager = appWidgetManager,
                appWidgetId = id,
                kind = kind,
                preloadedData = cached
            )
        }

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val updated = WeatherWidgetUpdater.fetchFreshWeatherIfNeeded(context)
                if (updated != null) {
                    appWidgetIds.forEach { id ->
                        WeatherWidgetUpdater.updateSingleWidget(
                            context = context,
                            appWidgetManager = appWidgetManager,
                            appWidgetId = id,
                            kind = kind,
                            preloadedData = updated
                        )
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        WeatherWidgetUpdater.updateSingleWidget(
            context = context,
            appWidgetManager = appWidgetManager,
            appWidgetId = appWidgetId,
            kind = kind,
            options = newOptions
        )
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val prefs = WidgetPreferences(context)
        appWidgetIds.forEach { prefs.clearWidget(it) }
    }
}

/** 0. Lock Screen Minimal (2x1 / 1x1) */
class LockScreenWidgetReceiver : BaseWeatherWidgetProvider(WidgetKind.LOCK_SCREEN)

/** 1. Today Weather Compact (2x2) */
class TodayCompactWidgetReceiver : BaseWeatherWidgetProvider(WidgetKind.TODAY_COMPACT)

/** 2. Today + Next Hours Hybrid (4x2) */
class TodayHybridWidgetReceiver : BaseWeatherWidgetProvider(WidgetKind.TODAY_HYBRID)

/** 3. Hourly Forecast Strip (4x2) */
class HourlyForecastWidgetReceiver : BaseWeatherWidgetProvider(WidgetKind.HOURLY_FORECAST)

/** 4. 5-Day Forecast Card (4x3) */
class DailyForecastWidgetReceiver : BaseWeatherWidgetProvider(WidgetKind.DAILY_FORECAST)
