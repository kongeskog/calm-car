package com.kongeskog.car

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** What to do after one look at a charging car. */
sealed interface Verdict {
    /** Say this and stop watching. */
    data class Tell(val title: String, val text: String) : Verdict

    /** Look again in this many minutes. */
    data class Later(val minutes: Int) : Verdict

    /** Nothing worth saying; stop watching. */
    data object Quiet : Verdict
}

/**
 * Decides what a reading means for someone waiting on a charge. Kept apart from Android so it can be tested.
 * [ageMinutes] is how old the reading is: Tesla's saved copy can lag, and a stale "charging" proves nothing.
 */
fun judgeCharge(car: CarState, ageMinutes: Long): Verdict {
    val level = car.battery?.let { "$it%" } ?: "an unknown level"
    val full = car.charging == Charging.COMPLETE ||
        (car.pluggedIn && car.battery != null && car.chargeLimit != null && car.battery >= car.chargeLimit && !car.isCharging)
    return when {
        full -> Verdict.Tell("${car.name} is charged", "At $level, ${car.range()}.")
        car.charging == Charging.STOPPED || car.charging == Charging.NO_POWER ->
            Verdict.Tell("${car.name} stopped charging", "At $level, short of the ${car.chargeLimit ?: 100}% limit.")
        // Unplugged is something a person did on purpose.
        car.charging == Charging.DISCONNECTED -> Verdict.Quiet
        ageMinutes > 30 -> Verdict.Later(20)
        car.isCharging -> Verdict.Later((car.minutesToFull ?: 20).coerceIn(ChargeWatch.SOONEST, ChargeWatch.LATEST))
        else -> Verdict.Quiet
    }
}

/**
 * Tells you when a charging Fleet car has finished charging, if you ask it to (More, then Charge notifications).
 *
 * Each vehicle gets its own independent alarm and notification ID so switching cars in the UI never cancels
 * another charging car's watch. Only Tesla's free cached reading is used: nothing in the background is ever billed.
 */
object ChargeWatch {
    const val SOONEST = 10
    const val LATEST = 180
    const val EXTRA_VIN = "vin"
    private const val TRIES = 24
    private const val CHANNEL = "charging"

    private fun alarm(context: Context, vin: String): PendingIntent {
        val intent = Intent(context, ChargeReceiver::class.java)
            .setData(Uri.parse("calmcar://charge/$vin"))
            .putExtra(EXTRA_VIN, vin)
        return PendingIntent.getBroadcast(
            context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Sets, or moves, the alarm for [vin]. Inexact on purpose: a few minutes either way do not matter. */
    fun schedule(context: Context, vin: String, minutes: Int, fresh: Boolean = true) {
        if (vin.isBlank()) return
        if (fresh) Store.setWatchTries(vin, 0)
        val at = System.currentTimeMillis() + minutes.coerceIn(SOONEST, LATEST) * 60_000L
        context.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm(context, vin))
        Log.i("Car", "charge watch [$vin]: next look in $minutes min")
    }

    fun cancel(context: Context, vin: String) {
        if (vin.isBlank()) return
        context.getSystemService(AlarmManager::class.java).cancel(alarm(context, vin))
    }

    fun cancelAll(context: Context) {
        val vins = buildSet {
            Store.savedCars.forEach { add(it.vin) }
            if (Store.vin.isNotBlank()) add(Store.vin)
        }
        vins.forEach { cancel(context, it) }
    }

    /** Called with every reading the app takes, so each Fleet vehicle's alarm follows what it is doing. */
    fun follow(context: Context, car: CarState) {
        if (!Store.chargeNotices || !Store.isFleetCar(car.vin)) return
        if (car.isCharging && !car.inService) schedule(context, car.vin, car.minutesToFull ?: 20) else cancel(context, car.vin)
    }

    fun tell(context: Context, vin: String, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Charging", NotificationManager.IMPORTANCE_DEFAULT))
        val openIntent = Intent(context, MainActivity::class.java)
            .setData(Uri.parse("calmcar://open/$vin"))
            .putExtra(EXTRA_VIN, vin)
        val open = PendingIntent.getActivity(
            context, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val id = if (vin.isBlank()) 1 else 100 + (vin.hashCode() and 0xFFFF)
        manager.notify(
            id,
            android.app.Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_car).setContentTitle(title)
                .setContentText(text).setContentIntent(open).setAutoCancel(true).build(),
        )
    }

    /** One look, from the alarm. Only Tesla's free requests are used here: nothing in the background is ever billed. */
    suspend fun look(context: Context, vin: String) {
        Store.init(context)
        val target = vin.ifBlank { Store.vin }
        if (!Store.chargeNotices || !Store.isFleetCar(target)) return
        val verdict = try {
            val reading = Fleet(BuildConfig.API_BASE, null, timeoutMs = 4_000).saved(target)
            val parsed = parseState(reading.data)
            val savedName = Store.savedCar(target)?.customName?.takeIf { it.isNotBlank() }
            val named = if (savedName != null) parsed.copy(name = savedName) else parsed
            judgeCharge(named, (nowSeconds() - reading.at) / 60)
        } catch (e: Exception) {
            Log.i("Car", "charge watch [$target]: could not look: $e")
            Verdict.Later(15)
        }
        when (verdict) {
            is Verdict.Tell -> tell(context, target, verdict.title, verdict.text)
            is Verdict.Later -> {
                val tries = Store.watchTries(target)
                if (tries < TRIES) {
                    Store.setWatchTries(target, tries + 1)
                    schedule(context, target, verdict.minutes, fresh = false)
                }
            }
            Verdict.Quiet -> {}
        }
    }
}

class ChargeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val vin = intent.getStringExtra(ChargeWatch.EXTRA_VIN).orEmpty()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // A sample, for seeing what the notification looks like. Only root can send it, so in practice an
                // emulator: adb root; adb shell am broadcast -n com.kongeskog.car/.ChargeReceiver --ez sample true
                if (intent.getBooleanExtra("sample", false)) ChargeWatch.tell(context.applicationContext, Demo.VIN_3, "Demo is charged", "At 80%, 238 mi.")
                else withTimeout(8_000) { ChargeWatch.look(context.applicationContext, vin) }
            } catch (e: Exception) {
                Log.i("Car", "charge watch: $e")
            } finally {
                pending.finish()
            }
        }
    }
}
