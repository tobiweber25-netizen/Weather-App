package com.google.weatherapp.data.api

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

object ApiClient {
    private const val GOOGLE_BASE_URL = "https://weather.googleapis.com/v1/"
    private const val OPEN_METEO_FORECAST_URL = "https://api.open-meteo.com/"
    private const val OPEN_METEO_ENSEMBLE_URL = "https://ensemble-api.open-meteo.com/"
    private const val OPEN_METEO_AQI_URL = "https://air-quality-api.open-meteo.com/"
    private const val OPEN_METEO_GEO_URL = "https://geocoding-api.open-meteo.com/"
    private const val PHOTON_GEO_URL = "https://photon.komoot.io/"
    private const val HTTP_CACHE_SIZE_BYTES = 20L * 1024L * 1024L

    @Volatile
    private var httpCacheDir: File? = null

    fun init(context: Context) {
        val appContext = context.applicationContext ?: context
        runCatching {
            val dir = File(appContext.cacheDir, "http_cache")
            if (!dir.exists()) dir.mkdirs()
            httpCacheDir = dir
        }
    }

    private val loggingInterceptor = HttpLoggingInterceptor().apply {
        level = HttpLoggingInterceptor.Level.BASIC
    }

    internal val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().apply {
            httpCacheDir?.let { dir ->
                cache(Cache(dir, HTTP_CACHE_SIZE_BYTES))
            }
            dispatcher(
                Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 16
                }
            )
            addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .header("User-Agent", "AlmanacWeatherApp/1.0 (Android)")
                    .build()
                chain.proceed(request)
            }
            if (com.google.weatherapp.BuildConfig.DEBUG) {
                addInterceptor(loggingInterceptor)
            }
        }
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    val weatherService: GoogleWeatherApiService by lazy {
        Retrofit.Builder()
            .baseUrl(GOOGLE_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(GoogleWeatherApiService::class.java)
    }

    val openMeteoForecastService: OpenMeteoForecastService by lazy {
        Retrofit.Builder()
            .baseUrl(OPEN_METEO_FORECAST_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(OpenMeteoForecastService::class.java)
    }

    val openMeteoEnsembleService: OpenMeteoEnsembleService by lazy {
        Retrofit.Builder()
            .baseUrl(OPEN_METEO_ENSEMBLE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(OpenMeteoEnsembleService::class.java)
    }

    val openMeteoAirQualityService: OpenMeteoAirQualityService by lazy {
        Retrofit.Builder()
            .baseUrl(OPEN_METEO_AQI_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(OpenMeteoAirQualityService::class.java)
    }

    val openMeteoGeocodingService: OpenMeteoGeocodingService by lazy {
        Retrofit.Builder()
            .baseUrl(OPEN_METEO_GEO_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(OpenMeteoGeocodingService::class.java)
    }

    val photonGeocodingService: PhotonGeocodingService by lazy {
        Retrofit.Builder()
            .baseUrl(PHOTON_GEO_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(PhotonGeocodingService::class.java)
    }

    val sawsAlertClient: SawsAlertClient by lazy { SawsAlertClient(okHttpClient) }

    val globalOfficialAlertClient: GlobalOfficialAlertClient by lazy { GlobalOfficialAlertClient(okHttpClient) }

    val eumetsatLiveStormClient: EumetsatLiveStormClient by lazy { EumetsatLiveStormClient(okHttpClient) }

    val radarNowcastClient: RadarNowcastClient by lazy { RadarNowcastClient(okHttpClient) }
}

internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        runCatching { cancel() }
    }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isCancelled) return
            cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (!cont.isActive) {
                runCatching { response.close() }
                return
            }
            cont.resume(response) { _, value, _ ->
                runCatching { value.close() }
            }
        }
    })
}
