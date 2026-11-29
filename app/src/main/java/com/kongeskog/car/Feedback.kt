package com.kongeskog.car

import android.os.VibrationEffect
import android.os.Vibrator

/**
 * A buzz when a command is over, so you can tap Unlock and look away: one short one when the car has done
 * it, two when it has not. E Ink has no animation to carry that, and a glance back costs more than a buzz.
 */
object Feedback {
    private fun buzz(pattern: LongArray) {
        if (!Store.buzz) return
        try {
            // The plain form of vibrate: the one that takes attributes does not exist on Android 12.
            Store.app.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (e: Exception) {
            // A phone that cannot vibrate just stays quiet.
        }
    }

    fun done() = buzz(longArrayOf(0, 40))

    fun failed() = buzz(longArrayOf(0, 40, 120, 40))
}
