package com.mobile.enerjeep.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

object OneShotLocationProvider {
    @SuppressLint("MissingPermission")
    suspend fun currentLocation(context: Context): Location? =
        withTimeoutOrNull(12_000L) {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val fineGranted = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            val coarseGranted = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (!fineGranted && !coarseGranted) return@withTimeoutOrNull null
            val permittedProviders = buildList {
                if (fineGranted) add(LocationManager.GPS_PROVIDER)
                if (fineGranted || coarseGranted) add(LocationManager.NETWORK_PROVIDER)
            }
            val provider = permittedProviders.firstOrNull {
                runCatching { manager.isProviderEnabled(it) }.getOrDefault(false)
            } ?: return@withTimeoutOrNull null

            suspendCancellableCoroutine { continuation ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val cancellation = CancellationSignal()
                    continuation.invokeOnCancellation { cancellation.cancel() }
                    manager.getCurrentLocation(
                        provider,
                        cancellation,
                        context.mainExecutor,
                        java.util.function.Consumer { location ->
                            if (continuation.isActive) continuation.resume(location)
                        }
                    )
                } else {
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (continuation.isActive) {
                                runCatching { manager.removeUpdates(this) }
                                continuation.resume(location)
                            }
                        }
                        @Deprecated("Deprecated in Android")
                        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
                        override fun onProviderEnabled(provider: String) = Unit
                        override fun onProviderDisabled(provider: String) {
                            if (continuation.isActive) {
                                runCatching { manager.removeUpdates(this) }
                                continuation.resume(null)
                            }
                        }
                    }
                    continuation.invokeOnCancellation {
                        runCatching { manager.removeUpdates(listener) }
                    }
                    manager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                }
            }
        }
}
