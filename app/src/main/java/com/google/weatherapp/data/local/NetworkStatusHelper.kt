package com.google.weatherapp.data.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Lightweight connectivity check using ACCESS_NETWORK_STATE so offline paths
 * avoid unnecessary network timeouts and gracefully use projected cached forecasts.
 */
object NetworkStatusHelper {

    internal var isOnlineOverride: ((Context) -> Boolean)? = null

    internal fun evaluateCapabilities(hasInternet: Boolean, hasValidated: Boolean): Boolean {
        return hasInternet && hasValidated
    }

    fun isOnline(context: Context): Boolean {
        isOnlineOverride?.let { return it(context) }
        return try {
            val appContext = context.applicationContext ?: context
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true // Unit tests / headless contexts without ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val network = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                evaluateCapabilities(
                    hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    hasValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                )
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (_: Throwable) {
            true
        }
    }

    fun observeConnectivity(context: Context): Flow<Boolean> {
        val appContext = context.applicationContext ?: context
        return callbackFlow {
            trySend(isOnline(appContext))
            val cm = try {
                appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            } catch (_: Throwable) {
                null
            }
            if (cm == null) {
                awaitClose { }
                return@callbackFlow
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    trySend(isOnline(appContext))
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    val online = isOnlineOverride?.invoke(appContext) ?: evaluateCapabilities(
                        hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        hasValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    )
                    trySend(online)
                }

                override fun onLost(network: Network) {
                    trySend(isOnline(appContext))
                }

                override fun onUnavailable() {
                    trySend(false)
                }
            }
            val registered = try {
                cm.registerDefaultNetworkCallback(callback)
                true
            } catch (_: Throwable) {
                false
            }
            awaitClose {
                if (registered) {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                }
            }
        }.distinctUntilChanged()
    }
}
