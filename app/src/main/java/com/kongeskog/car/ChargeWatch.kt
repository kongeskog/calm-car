package com.kongeskog.car

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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
 * Tells you when the car has finished charging, if you ask it to (More, then Charge notifications).
 *
 * This is the app's only background work, and it is kept small: no service and no polling loop, just one
 * alarm set for when the car expects to be full. When it goes off the app reads Tesla's saved copy of the
 * car, which is free and never wakes it, and either tells you or sets one more alarm. It gives up after
 * [TRIES] looks. A phone restart forgets the alarm until the app is next opened on a charging car.
 */
object ChargeWatch {
    const val SOONEST = 10
    const val LATEST = 180
    private const val TRIES = 24
    private const val CHANNEL = "charging"

    private fun alarm(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, ChargeReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Sets, or moves, the one alarm. Inexact on purpose: a few minutes either way do not matter, and it needs no permission. */
    fun schedule(context: Context, minutes: Int, fresh: Boolean = true) {
        if (fresh) Store.watchTries = 0
        val at = System.currentTimeMillis() + minutes.coerceIn(SOONEST, LATEST) * 60_000L
        context.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm(context))
        Log.i("Car", "charge watch: next look in $minutes min")
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(alarm(context))
    }

    /** Called with every reading the app takes, so the alarm follows what the car is doing. */
    fun follow(context: Context, car: CarState) {
        if (!Store.chargeNotices) return
        if (car.isCharging) schedule(context, car.minutesToFull ?: 20) else cancel(context)
    }

    fun tell(context: Context, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Charging", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            1,
            android.app.Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_stat_car).setContentTitle(title)
                .setContentText(text).setContentIntent(open).setAutoCancel(true).build(),
        )
    }

    /** One look, from the alarm. Only Tesla's free requests are used here: nothing in the background is ever billed. */
    suspend fun look(context: Context) {
        Store.init(context)
        if (!Store.chargeNotices || Store.clientId.isBlank() || Store.vin.isBlank()) return
        val verdict = try {
            val reading = Fleet(BuildConfig.API_BASE, null, timeoutMs = 4_000).saved(Store.vin)
            judgeCharge(parseState(reading.data), (nowSeconds() - reading.at) / 60)
        } catch (e: Exception) {
            Log.i("Car", "charge watch: could not look: $e")
            Verdict.Later(15)
        }
        when (verdict) {
            is Verdict.Tell -> tell(context, verdict.title, verdict.text)
            is Verdict.Later -> if (Store.watchTries < TRIES) {
                Store.watchTries += 1
                schedule(context, verdict.minutes, fresh = false)
            }
            Verdict.Quiet -> {}
        }
    }
}

class ChargeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // A sample, for seeing what the notification looks like. Only root can send it, so in practice an
                // emulator: adb root; adb shell am broadcast -n com.kongeskog.car/.ChargeReceiver --ez sample true
                if (intent.getBooleanExtra("sample", false)) ChargeWatch.tell(context.applicationContext, "Demo is charged", "At 80%, 238 mi.")
                else withTimeout(8_000) { ChargeWatch.look(context.applicationContext) }
            } catch (e: Exception) {
                Log.i("Car", "charge watch: $e")
            } finally {
                pending.finish()
            }
        }
    }
}
