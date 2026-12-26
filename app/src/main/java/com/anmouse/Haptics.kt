package com.anmouse

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Short, low-latency haptic feedback for touchpad actions. */
class Haptics(context: Context) {
    var enabled: Boolean = true

    private val vibrator: Vibrator? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    } catch (_: Throwable) {
        null
    }

    private val available: Boolean by lazy {
        try {
            vibrator?.hasVibrator() == true
        } catch (_: Throwable) {
            false
        }
    }

    fun touchDown() {
        if (!enabled) return
        vibrate(VibrationEffect.createOneShot(7L, 45))
    }

    fun leftClick() {
        if (!enabled) return
        vibrate(VibrationEffect.createOneShot(22L, 130))
    }

    fun rightClick() {
        if (!enabled) return
        val timings = longArrayOf(0L, 12L, 34L, 22L)
        val amplitudes = intArrayOf(0, 105, 0, 175)
        vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
    }

    fun scrollTick() {
        if (!enabled) return
        vibrate(VibrationEffect.createOneShot(5L, 55))
    }

    fun dragStart() {
        if (!enabled) return
        val timings = longArrayOf(0L, 14L, 46L, 22L)
        val amplitudes = intArrayOf(0, 120, 0, 180)
        vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
    }

    fun dragRelease() {
        if (!enabled) return
        vibrate(VibrationEffect.createOneShot(16L, 110))
    }

    private fun vibrate(effect: VibrationEffect) {
        if (!available) return
        try {
            vibrator?.vibrate(effect)
        } catch (_: Throwable) {
            // A device without a vibrator or with restricted haptics must never break input.
        }
    }
}
