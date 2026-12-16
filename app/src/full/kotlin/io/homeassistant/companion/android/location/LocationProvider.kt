package io.homeassistant.companion.android.location

import android.Manifest
import android.content.Context
import android.location.Address
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.location.AMapLocationListener
import com.google.android.gms.location.LocationServices
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.common.util.instant
import io.homeassistant.companion.android.sensors.GeocodeSensorManager.Companion.LOCATION_OUTDATED_THRESHOLD
import kotlin.coroutines.resume
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

private const val AMAP_ONESHOT_TIMEOUT_MS = 12_000L
private const val NATIVE_ONESHOT_TIMEOUT_MS = 10_000L

@RequiresPermission(allOf = [Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION])
suspend fun getLastLocation(context: Context): Location? {
    val fusedLocation = try {
        LocationServices.getFusedLocationProviderClient(context).lastLocation.await()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Fused lastLocation unavailable; falling back to AMap and native providers")
        null
    }
    if (fusedLocation != null && isFresh(fusedLocation)) {
        return fusedLocation
    }

    AMapLocationCache.getFreshLocation()?.let { return it }

    getFreshNativeLastKnownLocation(context)?.let { return it }

    requestSingleAMapFix(context)?.let { return it.location }

    return getCurrentNativeLocation(context) ?: fusedLocation
}

fun hasFallbackGeocoder(): Boolean = true

fun getCachedGeocodedAddress(location: Location): Address? =
    AMapLocationCache.getFreshAddressFor(location)

suspend fun getFallbackGeocodedAddress(context: Context, location: Location): Address? {
    AMapLocationCache.getFreshAddressFor(location)?.let { return it }
    return requestSingleAMapFix(context)?.address
}

private fun isFresh(location: Location): Boolean =
    Clock.System.now() - location.instant() <= LOCATION_OUTDATED_THRESHOLD

@Suppress("MissingPermission")
private fun getFreshNativeLastKnownLocation(context: Context): Location? {
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    val providers = buildList {
        if (SdkVersion.isAtLeast(Build.VERSION_CODES.S)) add(LocationManager.FUSED_PROVIDER)
        add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
    }
    return providers
        .mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        }
        .filter(::isFresh)
        .maxByOrNull { it.time }
}

@Suppress("MissingPermission")
private suspend fun getCurrentNativeLocation(context: Context): Location? {
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    val provider = if (SdkVersion.isAtLeast(Build.VERSION_CODES.S)) {
        LocationManager.FUSED_PROVIDER
    } else {
        LocationManager.GPS_PROVIDER
    }
    if (!runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)) return null
    return withTimeoutOrNull(NATIVE_ONESHOT_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            val signal = CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }
            try {
                LocationManagerCompat.getCurrentLocation(
                    manager,
                    provider,
                    signal,
                    ContextCompat.getMainExecutor(context),
                ) { location ->
                    if (cont.isActive) cont.resume(location)
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to request current native location")
                if (cont.isActive) cont.resume(null)
            }
        }
    }
}

private suspend fun requestSingleAMapFix(context: Context): CachedAMapFix? {
    val appContext = context.applicationContext
    return withTimeoutOrNull(AMAP_ONESHOT_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            var client: AMapLocationClient? = null
            val cleanup = {
                client?.let { c ->
                    runCatching {
                        c.stopLocation()
                        c.onDestroy()
                    }
                }
                client = null
            }
            cont.invokeOnCancellation { cleanup() }

            try {
                AMapLocationClient.updatePrivacyShow(appContext, true, true)
                AMapLocationClient.updatePrivacyAgree(appContext, true)
                AMapLocationClientOption.setLocationProtocol(AMapLocationClientOption.AMapLocationProtocol.HTTPS)

                val created = AMapLocationClient(appContext)
                client = created
                created.setLocationListener(
                    AMapLocationListener { result ->
                        val fix = if (result != null && result.errorCode == 0) {
                            val wgsLocation = AMapLocationCache.toWgs84Location(result)
                            AMapLocationCache.update(wgsLocation, result)
                        } else {
                            Timber.w(
                                "AMap geocode/location fix failed: code=${result?.errorCode}, info=${result?.errorInfo}",
                            )
                            null
                        }
                        cleanup()
                        if (cont.isActive) cont.resume(fix)
                    },
                )
                val option = AMapLocationClientOption().apply {
                    setLocationMode(AMapLocationClientOption.AMapLocationMode.Hight_Accuracy)
                    setOnceLocation(true)
                    setOnceLocationLatest(true)
                    setNeedAddress(true)
                }
                created.setLocationOption(option)
                created.startLocation()
            } catch (e: Exception) {
                Timber.w(e, "Unable to request AMap location for geocoding")
                cleanup()
                if (cont.isActive) cont.resume(null)
            }
        }
    }
}
