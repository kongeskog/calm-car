package com.kongeskog.car

import android.media.AudioAttributes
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
            // Marked as a notification so it still buzzes with the screen off, as after a slow wake in a pocket.
            // (The newer form of vibrate that takes VibrationAttributes does not exist on Android 12.)
            val use = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
            @Suppress("DEPRECATION")
            Store.app.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(pattern, -1), use)
        } catch (e: Exception) {
            // A phone that cannot vibrate just stays quiet.
        }
    }

    fun done() = buzz(longArrayOf(0, 40))

    fun failed() = buzz(longArrayOf(0, 40, 120, 40))

    /** Short haptic click for UI long-presses, using the touch channel so Do Not Disturb never mutes it. */
    fun touch() {
        try {
            val use = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()
            @Suppress("DEPRECATION")
            Store.app.getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK), use)
        } catch (e: Exception) {
            // A phone that cannot vibrate just stays quiet.
        }
    }
}
