package org.example

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class LocationSensorManager(private val context: Context) : LocationListener {

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val _location = MutableStateFlow<Location?>(null)
    val location: StateFlow<Location?> = _location.asStateFlow()

    /** Timestamp (ms) of the last GPS_PROVIDER fix, used to suppress coarser NETWORK_PROVIDER jumps. */
    private var lastGpsFixMs: Long = 0L

    @SuppressLint("MissingPermission")
    fun start() {
        try {
            val isGpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            val isNetworkEnabled = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)

            // Seed immediately from last known GPS (or network) fix so standing inside a POI selects right away
            if (_location.value == null) {
                val lastGps = if (isGpsEnabled) locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null
                val lastNet = if (isNetworkEnabled) locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) else null
                val seed = lastGps ?: lastNet
                if (seed != null) {
                    _location.value = seed
                }
            }

            if (isNetworkEnabled) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    2000L,
                    0f,
                    this
                )
            }
            if (isGpsEnabled) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    2000L,
                    0f,
                    this
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun stop() {
        locationManager.removeUpdates(this)
    }

    override fun onLocationChanged(loc: Location) {
        val nowMs = System.currentTimeMillis()
        if (loc.provider == LocationManager.GPS_PROVIDER) {
            lastGpsFixMs = nowMs
            _location.value = loc
            return
        }

        // Ignore coarser network-triangulation updates while fresh GPS fixes are arriving,
        // preventing sudden 50-150m jumps outside/inside POI geofences.
        if (lastGpsFixMs > 0L && nowMs - lastGpsFixMs < 15_000L) {
            return
        }
        val prev = _location.value
        if (prev != null && prev.hasAccuracy() && loc.hasAccuracy() && loc.accuracy > prev.accuracy * 2.5f &&
            (loc.time - prev.time) < 30_000L
        ) {
            return
        }
        _location.value = loc
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
