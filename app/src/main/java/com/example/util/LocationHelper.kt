package com.example.util

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.model.City
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

object LocationHelper {

    const val AUTO_LOCATION_THRESHOLD_KM = 15.0
    const val FIRST_AUTO_LOCATION_THRESHOLD_KM = 1.0
    private const val EARTH_RADIUS_KM = 6371.0
    private const val LOCATION_FETCH_TIMEOUT_MS = 8500L
    private const val GEOCODER_TIMEOUT_MS = 3500L

    fun hasLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Computes great-circle distance in kilometers using the Haversine formula.
     */
    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2.0).pow(2) +
            cos(rLat1) * cos(rLat2) * sin(dLon / 2.0).pow(2)
        val c = 2.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
        return EARTH_RADIUS_KM * c
    }

    /**
     * Determines whether an observed coordinate/timezone represents a meaningful change
     * that should trigger automatic prayer location switching.
     */
    fun shouldAutoUpdateLocation(
        currentCity: City,
        newLat: Double,
        newLon: Double,
        newTimeZoneId: String,
        hasEverAutoLocated: Boolean,
        force: Boolean = false
    ): Boolean {
        if (force) return true

        val movedKm = distanceKm(currentCity.latitude, currentCity.longitude, newLat, newLon)
        if (!hasEverAutoLocated && movedKm >= FIRST_AUTO_LOCATION_THRESHOLD_KM) {
            return true
        }
        if (movedKm >= AUTO_LOCATION_THRESHOLD_KM) {
            return true
        }

        if (currentCity.timeZoneId.isNotBlank() &&
            newTimeZoneId.isNotBlank() &&
            !currentCity.timeZoneId.equals(newTimeZoneId, ignoreCase = true)
        ) {
            return true
        }

        return false
    }

    /**
     * Actively fetches a fresh, balanced-power location fix (falling back to cached/passive
     * location if Play Services cannot acquire an active fix within the timeout).
     */
    @SuppressLint("MissingPermission")
    suspend fun getCurrentLocation(context: Context): Location? {
        if (!hasLocationPermission(context)) return null

        val activeFix = withTimeoutOrNull(LOCATION_FETCH_TIMEOUT_MS) {
            try {
                val fusedClient = LocationServices.getFusedLocationProviderClient(context)
                val cts = CancellationTokenSource()
                val request = CurrentLocationRequest.Builder()
                    .setPriority(Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                    .setMaxUpdateAgeMillis(5 * 60 * 1000L)
                    .setDurationMillis(7000L)
                    .build()

                suspendCancellableCoroutine<Location?> { continuation ->
                    continuation.invokeOnCancellation { cts.cancel() }
                    fusedClient.getCurrentLocation(request, cts.token)
                        .addOnSuccessListener { loc ->
                            if (continuation.isActive) continuation.resume(loc)
                        }
                        .addOnFailureListener {
                            if (continuation.isActive) continuation.resume(null)
                        }
                        .addOnCanceledListener {
                            if (continuation.isActive) continuation.resume(null)
                        }
                }
            } catch (_: Exception) {
                null
            }
        }

        return activeFix ?: getLastKnownLocationOnly(context)
    }

    /**
     * Reads only already-cached/passive locations without waking location radios.
     * Safe to call from background receivers such as BootReceiver on TIMEZONE_CHANGED.
     */
    @SuppressLint("MissingPermission")
    suspend fun getLastKnownLocationOnly(context: Context): Location? {
        if (!hasLocationPermission(context)) return null

        val fusedLast = withTimeoutOrNull(2500L) {
            try {
                val fusedClient = LocationServices.getFusedLocationProviderClient(context)
                suspendCancellableCoroutine<Location?> { continuation ->
                    fusedClient.lastLocation
                        .addOnSuccessListener { loc ->
                            if (continuation.isActive) continuation.resume(loc)
                        }
                        .addOnFailureListener {
                            if (continuation.isActive) continuation.resume(null)
                        }
                        .addOnCanceledListener {
                            if (continuation.isActive) continuation.resume(null)
                        }
                }
            } catch (_: Exception) {
                null
            }
        }
        if (fusedLast != null) return fusedLast

        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
            val candidates = listOfNotNull(
                runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull(),
                runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull(),
                runCatching { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull()
            )
            candidates.maxByOrNull { it.time }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves a human-readable City (using Android Geocoder when online, or nearest
     * known city/GPS coordinates when offline) while preserving exact coordinates.
     */
    suspend fun resolveCityFromCoordinates(
        context: Context,
        latitude: Double,
        longitude: Double,
        elevation: Double = 0.0
    ): City {
        val isAlberta = (latitude in 48.99..60.01 && longitude in -120.01..-109.99)
        val tzId = if (isAlberta) "America/Edmonton" else TimeZone.getDefault().id
        val tzHours = if (isAlberta) -6.0 else TimeZone.getDefault().rawOffset / (1000.0 * 60.0 * 60.0)

        var closestPreset: City? = null
        var closestPresetKm = Double.MAX_VALUE
        for (city in City.CITIES) {
            val km = distanceKm(latitude, longitude, city.latitude, city.longitude)
            if (km < closestPresetKm) {
                closestPresetKm = km
                closestPreset = city
            }
        }

        val resolvedElevation = if (elevation > 0.0) {
            elevation
        } else if (closestPreset != null && closestPresetKm <= 25.0) {
            closestPreset.elevation
        } else {
            0.0
        }

        val geocoded = geocodeAddress(context, latitude, longitude)
        if (geocoded != null) {
            val locality = extractReadableLocality(geocoded)
            val regionCountry = listOfNotNull(
                geocoded.adminArea?.takeIf { it.isNotBlank() && !it.equals(locality, ignoreCase = true) },
                geocoded.countryName?.takeIf { it.isNotBlank() }
            ).joinToString(", ")

            if (!locality.isNullOrBlank()) {
                return City(
                    name = locality,
                    country = regionCountry.ifBlank {
                        if (isAlberta) "Alberta, Canada" else "Detected Location"
                    },
                    latitude = latitude,
                    longitude = longitude,
                    timezone = tzHours,
                    elevation = resolvedElevation,
                    timeZoneId = tzId
                )
            }
        }

        // Offline fallback: borrow name/region from a nearby preset city (< 35 km) while keeping exact coordinates
        if (closestPreset != null && closestPresetKm <= 35.0) {
            return City(
                name = closestPreset.name,
                country = closestPreset.country,
                latitude = latitude,
                longitude = longitude,
                timezone = tzHours,
                elevation = resolvedElevation,
                timeZoneId = if (closestPreset.timeZoneId.isNotBlank()) closestPreset.timeZoneId else tzId
            )
        }

        return City(
            name = String.format(Locale.US, "GPS (%.2f°, %.2f°)", latitude, longitude),
            country = if (isAlberta) "Alberta, Canada" else "Custom",
            latitude = latitude,
            longitude = longitude,
            timezone = tzHours,
            elevation = resolvedElevation,
            timeZoneId = tzId
        )
    }

    internal fun extractReadableLocality(address: Address): String? {
        val rawCandidates = listOf(address.locality, address.subAdminArea, address.adminArea)
        return rawCandidates.firstOrNull { candidate ->
            !candidate.isNullOrBlank() &&
                !candidate.contains('+') && // Skip Google Plus Codes
                candidate.any { it.isLetter() }
        }?.trim()
    }

    private suspend fun geocodeAddress(
        context: Context,
        latitude: Double,
        longitude: Double
    ): Address? {
        if (!Geocoder.isPresent()) return null

        return withTimeoutOrNull(GEOCODER_TIMEOUT_MS) {
            try {
                val geocoder = Geocoder(context, Locale.getDefault())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    suspendCancellableCoroutine<Address?> { continuation ->
                        geocoder.getFromLocation(
                            latitude,
                            longitude,
                            1,
                            object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: MutableList<Address>) {
                                    if (continuation.isActive) {
                                        continuation.resume(addresses.firstOrNull())
                                    }
                                }

                                override fun onError(errorMessage: String?) {
                                    if (continuation.isActive) {
                                        continuation.resume(null)
                                    }
                                }
                            }
                        )
                    }
                } else {
                    withContext(Dispatchers.IO) {
                        @Suppress("DEPRECATION")
                        geocoder.getFromLocation(latitude, longitude, 1)?.firstOrNull()
                    }
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    fun findClosestCity(latitude: Double, longitude: Double): City {
        var closest = City.CITIES.first()
        var minDistance = Double.MAX_VALUE

        for (city in City.CITIES) {
            val d = hypot(city.latitude - latitude, city.longitude - longitude)
            if (d < minDistance) {
                minDistance = d
                closest = city
            }
        }

        // If reasonably close to a known city (< 0.8 degrees ~ 80km), return named city,
        // otherwise return a custom GPS location with device's local timezone.
        val isAlberta = (latitude in 48.99..60.01 && longitude in -120.01..-109.99)
        val tzHours = if (isAlberta) -6.0 else TimeZone.getDefault().rawOffset / (1000.0 * 60.0 * 60.0)
        return if (minDistance < 0.8) {
            closest
        } else {
            City(
                name = "Current Location",
                country = if (isAlberta) "Alberta, Canada" else "GPS (%.2f°, %.2f°)".format(latitude, longitude),
                latitude = latitude,
                longitude = longitude,
                timezone = tzHours,
                timeZoneId = if (isAlberta) "America/Edmonton" else TimeZone.getDefault().id
            )
        }
    }
}
