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

    /** Up to this old, a fix is taken as where the phone is. */
    private const val FRESH_MS = 10 * 60_000L

    /**
     * Up to this old, a fix is still used, and the distance is called approximate. The Kompakt finds its place
     * by satellite alone, which does not work indoors, so the last fix is often from the walk to the door.
     */
    private const val USABLE_MS = 24 * 60 * 60_000L

    private fun age(l: Location) = (android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000

    private fun allowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun take(found: Location?) {
        if (found != null && (here?.let { found.elapsedRealtimeNanos >= it.elapsedRealtimeNanos } != false)) here = found
    }

    private var pending: android.os.CancellationSignal? = null

    @SuppressLint("MissingPermission")
    fun look(context: Context) {
        if (!allowed(context)) return
        val locations = context.getSystemService(LocationManager::class.java) ?: return
        stop()
        val signal = android.os.CancellationSignal().also { pending = it }
        runCatching {
            locations.getProviders(true).forEach { take(locations.getLastKnownLocation(it)) }
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (locations.isProviderEnabled(provider)) locations.getCurrentLocation(provider, signal, context.mainExecutor, ::take)
            }
        }
    }

    fun stop() {
        pending?.cancel()
        pending = null
    }

    /** True when the phone's own position is old enough that a distance from it is only roughly right. */
    val rough get() = here?.let { age(it) > FRESH_MS } == true

    /** Metres from the phone to [p] and the compass bearing towards it, or null without a usable fix. */
    fun to(p: Position): Pair<Float, Float>? {
        // Never for the made-up car: its place is a public landmark, so a distance from it, in a screenshot,
        // would say roughly where this phone is.
        if (Repo.demo) return null
        val from = here?.takeIf { age(it) < USABLE_MS } ?: return null
        val out = FloatArray(2)
        Location.distanceBetween(from.latitude, from.longitude, p.latitude, p.longitude, out)
        return out[0] to out[1]
    }
}

/** "85 ft away" or "1.2 mi away", in the units in force. Short distances are rounded: a fix is not that exact. */
fun CarState.away(metres: Float): String = (if (Whereabouts.rough) "about " else "") + if (miles) {
    val feet = metres * 3.28084f
    if (feet < 1000) "${(feet / 5).roundToInt() * 5} ft away" else "%.1f mi away".format(metres / 1609.344f)
} else {
    if (metres < 1000) "${(metres / 5).roundToInt() * 5} m away" else "%.1f km away".format(metres / 1000f)
}

/** A bearing in degrees as one of eight compass words. */
fun compass(bearing: Float): String =
    listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")[(((bearing % 360 + 360) % 360 + 22.5f) / 45f).toInt() % 8]
