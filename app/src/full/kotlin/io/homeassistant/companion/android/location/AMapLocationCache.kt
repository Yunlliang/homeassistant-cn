package io.homeassistant.companion.android.location

import android.location.Address
import android.location.Location
import com.amap.api.location.AMapLocation
import io.homeassistant.companion.android.common.util.instant
import io.homeassistant.companion.android.sensors.AMapCoordinateConverter
import io.homeassistant.companion.android.sensors.GeocodeSensorManager.Companion.LOCATION_OUTDATED_THRESHOLD
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock

private const val MAX_ADDRESS_DISTANCE_METERS = 250f

internal data class CachedAMapFix(
    val location: Location,
    val address: Address?,
)

/**
 * In-memory cache of the most recent AMap location fix (converted to WGS-84) and its
 * reverse-geocoded Android [Address], shared between LocationSensorManager and GeocodeSensorManager.
 */
internal object AMapLocationCache {

    private val latestFix = AtomicReference<CachedAMapFix?>(null)

    fun update(wgsLocation: Location, amapResult: AMapLocation): CachedAMapFix {
        val fix = CachedAMapFix(
            location = wgsLocation,
            address = toAndroidAddress(amapResult, wgsLocation),
        )
        latestFix.set(fix)
        return fix
    }

    fun toWgs84Location(amapResult: AMapLocation): Location {
        val coordinates = if (amapResult.coordType == AMapLocation.COORD_TYPE_GCJ02) {
            AMapCoordinateConverter.toWgs84(amapResult.latitude, amapResult.longitude)
        } else {
            amapResult.latitude to amapResult.longitude
        }
        return Location(amapResult).apply {
            latitude = coordinates.first
            longitude = coordinates.second
            if (time <= 0L) {
                time = Clock.System.now().toEpochMilliseconds()
            }
        }
    }

    fun getFreshLocation(): Location? {
        val fix = latestFix.get() ?: return null
        return if (Clock.System.now() - fix.location.instant() <= LOCATION_OUTDATED_THRESHOLD) {
            fix.location
        } else {
            null
        }
    }

    fun getFreshAddressFor(location: Location): Address? {
        val fix = latestFix.get() ?: return null
        val address = fix.address ?: return null
        val isFresh = Clock.System.now() - fix.location.instant() <= LOCATION_OUTDATED_THRESHOLD
        val isNearby = fix.location.distanceTo(location) <= MAX_ADDRESS_DISTANCE_METERS
        return if (isFresh && isNearby) address else null
    }

    private fun toAndroidAddress(result: AMapLocation, wgsLocation: Location): Address? {
        val formattedAddress = result.address?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(
                result.province?.takeIf { it.isNotBlank() },
                result.city?.takeIf { it.isNotBlank() && it != result.province },
                result.district?.takeIf { it.isNotBlank() },
                result.street?.takeIf { it.isNotBlank() },
                result.streetNum?.takeIf { it.isNotBlank() },
            ).joinToString("").takeIf { it.isNotBlank() }
            ?: return null

        return Address(Locale.getDefault()).apply {
            setAddressLine(0, formattedAddress)
            adminArea = result.province?.takeIf { it.isNotBlank() }
            countryName = result.country?.takeIf { it.isNotBlank() }
            countryCode = if (result.country == "中国") "CN" else null
            locality = result.city?.takeIf { it.isNotBlank() }
            subLocality = result.district?.takeIf { it.isNotBlank() }
            thoroughfare = result.street?.takeIf { it.isNotBlank() }
            subThoroughfare = result.streetNum?.takeIf { it.isNotBlank() }
            featureName = result.aoiName?.takeIf { it.isNotBlank() }
                ?: result.poiName?.takeIf { it.isNotBlank() }
            postalCode = result.adCode?.takeIf { it.isNotBlank() }
            latitude = wgsLocation.latitude
            longitude = wgsLocation.longitude
        }
    }
}
