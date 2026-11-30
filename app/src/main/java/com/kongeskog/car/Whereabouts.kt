package com.kongeskog.car

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt

/**
 * Where this phone is, for one purpose: saying how far away the car is. It is asked once when the app comes
 * to the front, never in the background, and never leaves the phone. Only if location is already allowed,
 * which setting up Bluetooth asks for.
 */
object Whereabouts {
    var here by mutableStateOf<Location?>(null)
        private set

    /** A fix older than this says nothing useful about how far the car is now. */
    private const val FRESH_MS = 10 * 60_000L

    private fun allowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun take(found: Location?) {
        if (found != null && (here?.let { found.time >= it.time } != false)) here = found
    }

    @SuppressLint("MissingPermission")
    fun look(context: Context) {
        if (!allowed(context)) return
        val locations = context.getSystemService(LocationManager::class.java) ?: return
        runCatching {
            locations.getProviders(true).forEach { take(locations.getLastKnownLocation(it)) }
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (locations.isProviderEnabled(provider)) locations.getCurrentLocation(provider, null, context.mainExecutor, ::take)
            }
        }
    }

    /** Metres from the phone to [p] and the compass bearing towards it, or null without a recent fix. */
    fun to(p: Position): Pair<Float, Float>? {
        // Never for the made-up car: its place is a public landmark, so a distance from it, in a screenshot,
        // would say roughly where this phone is.
        if (Repo.demo) return null
        val from = here?.takeIf { System.currentTimeMillis() - it.time < FRESH_MS } ?: return null
        val out = FloatArray(2)
        Location.distanceBetween(from.latitude, from.longitude, p.latitude, p.longitude, out)
        return out[0] to out[1]
    }
}

/** "85 ft away" or "1.2 mi away", in the units in force. Short distances are rounded: a fix is not that exact. */
fun CarState.away(metres: Float): String = if (miles) {
    val feet = metres * 3.28084f
    if (feet < 1000) "${(feet / 5).roundToInt() * 5} ft away" else "%.1f mi away".format(metres / 1609.344f)
} else {
    if (metres < 1000) "${(metres / 5).roundToInt() * 5} m away" else "%.1f km away".format(metres / 1000f)
}

/** A bearing in degrees as one of eight compass words. */
fun compass(bearing: Float): String =
    listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")[(((bearing % 360 + 360) % 360 + 22.5f) / 45f).toInt() % 8]
