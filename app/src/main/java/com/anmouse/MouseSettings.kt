package com.anmouse

import android.content.Context
import android.graphics.Color
import kotlin.math.pow

/**
 * User-tunable touchpad behaviour. Stored in SharedPreferences and passed to the
 * fullscreen touchpad as well as to the live preview on the main screen.
 */
data class MouseSettings(
    /** Cursor counts per density-independent pixel of finger movement. */
    val sensitivity: Float = DEFAULT_SENSITIVITY,
    /** Acceleration strength, 0 = fully linear, 1.5 = very aggressive. */
    val dynamics: Float = DEFAULT_DYNAMICS,
    val haptic: Boolean = true,
    val invertScroll: Boolean = false,
    val rippleEnabled: Boolean = true,
    val rippleScale: Float = DEFAULT_RIPPLE_SCALE,
    val trailEnabled: Boolean = true,
    /** Trail lifetime in seconds. */
    val trailLength: Float = DEFAULT_TRAIL_LENGTH,
    val backgroundColor: Int = DEFAULT_BACKGROUND,
    /** 0 = auto contrast, 1 = white, 2 = dark, 3 = accent lime. */
    val effectColorMode: Int = EFFECT_AUTO
) {
    companion object {
        const val SENSITIVITY_MIN = 0.4f
        const val SENSITIVITY_MAX = 3.0f
        const val DEFAULT_SENSITIVITY = 1.2f

        const val DYNAMICS_MIN = 0f
        const val DYNAMICS_MAX = 1.5f
        const val DEFAULT_DYNAMICS = 0.75f

        const val RIPPLE_SCALE_MIN = 0.6f
        const val RIPPLE_SCALE_MAX = 1.8f
        const val DEFAULT_RIPPLE_SCALE = 1.0f

        const val TRAIL_LENGTH_MIN = 0.10f
        const val TRAIL_LENGTH_MAX = 0.80f
        const val DEFAULT_TRAIL_LENGTH = 0.34f

        const val DEFAULT_BACKGROUND = 0xFF0B0F14.toInt()

        const val EFFECT_AUTO = 0
        const val EFFECT_WHITE = 1
        const val EFFECT_DARK = 2
        const val EFFECT_ACCENT = 3
    }
}

data class BackgroundOption(val name: String, val color: Int)

val BACKGROUND_OPTIONS = listOf(
    BackgroundOption("Графит", 0xFF0B0F14.toInt()),
    BackgroundOption("Чёрный", 0xFF000000.toInt()),
    BackgroundOption("Туман", 0xFF808A94.toInt()),
    BackgroundOption("Бриз", 0xFF0E7490.toInt()),
    BackgroundOption("Океан", 0xFF0F3D5E.toInt()),
    BackgroundOption("Индиго", 0xFF1E1B4B.toInt()),
    BackgroundOption("Изумруд", 0xFF064E3B.toInt()),
    BackgroundOption("Бордо", 0xFF4A1D2F.toInt()),
    BackgroundOption("Кофе", 0xFF2B2118.toInt()),
    BackgroundOption("Бумага", 0xFFF5F0E6.toInt()),
    BackgroundOption("Лёд", 0xFFDCEBFA.toInt()),
    BackgroundOption("Роза", 0xFFFFE4E8.toInt())
)

/** A small, dependency-free relative luminance helper (WCAG formula). */
fun colorLuminance(argb: Int): Double {
    fun channel(value: Int): Double {
        val c = value / 255.0
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * channel(Color.red(argb)) +
        0.7152 * channel(Color.green(argb)) +
        0.0722 * channel(Color.blue(argb))
}

fun MouseSettings.resolvedEffectColor(): Int = when (effectColorMode) {
    MouseSettings.EFFECT_WHITE -> 0xFFF7FAFC.toInt()
    MouseSettings.EFFECT_DARK -> 0xFF0B0F14.toInt()
    MouseSettings.EFFECT_ACCENT -> 0xFFC8FF4D.toInt()
    else -> if (colorLuminance(backgroundColor) > 0.42) 0xFF10161D.toInt() else 0xFFF7FAFC.toInt()
}

fun formatHexColor(argb: Int): String = String.format("#%06X", argb and 0x00FFFFFF)

/** Parses #RRGGBB (the leading # is optional). Returns null for malformed input. */
fun parseHexColor(raw: String): Int? {
    val hex = raw.trim().removePrefix("#")
    if (!Regex("^[0-9a-fA-F]{6}$").matches(hex)) return null
    return try {
        Color.parseColor("#$hex")
    } catch (_: IllegalArgumentException) {
        null
    }
}

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("an_mouse_settings", Context.MODE_PRIVATE)

    fun load(): MouseSettings {
        val defaults = MouseSettings()
        return MouseSettings(
            sensitivity = prefs.getFloat("sensitivity", defaults.sensitivity)
                .coerceIn(MouseSettings.SENSITIVITY_MIN, MouseSettings.SENSITIVITY_MAX),
            dynamics = prefs.getFloat("dynamics", defaults.dynamics)
                .coerceIn(MouseSettings.DYNAMICS_MIN, MouseSettings.DYNAMICS_MAX),
            haptic = prefs.getBoolean("haptic", defaults.haptic),
            invertScroll = prefs.getBoolean("invert_scroll", defaults.invertScroll),
            rippleEnabled = prefs.getBoolean("ripple_enabled", defaults.rippleEnabled),
            rippleScale = prefs.getFloat("ripple_scale", defaults.rippleScale)
                .coerceIn(MouseSettings.RIPPLE_SCALE_MIN, MouseSettings.RIPPLE_SCALE_MAX),
            trailEnabled = prefs.getBoolean("trail_enabled", defaults.trailEnabled),
            trailLength = prefs.getFloat("trail_length", defaults.trailLength)
                .coerceIn(MouseSettings.TRAIL_LENGTH_MIN, MouseSettings.TRAIL_LENGTH_MAX),
            backgroundColor = prefs.getInt("background_color", defaults.backgroundColor) or 0xFF000000.toInt(),
            effectColorMode = prefs.getInt("effect_color_mode", defaults.effectColorMode)
                .coerceIn(MouseSettings.EFFECT_AUTO, MouseSettings.EFFECT_ACCENT)
        )
    }

    fun save(settings: MouseSettings) {
        prefs.edit()
            .putFloat("sensitivity", settings.sensitivity)
            .putFloat("dynamics", settings.dynamics)
            .putBoolean("haptic", settings.haptic)
            .putBoolean("invert_scroll", settings.invertScroll)
            .putBoolean("ripple_enabled", settings.rippleEnabled)
            .putFloat("ripple_scale", settings.rippleScale)
            .putBoolean("trail_enabled", settings.trailEnabled)
            .putFloat("trail_length", settings.trailLength)
            .putInt("background_color", settings.backgroundColor)
            .putInt("effect_color_mode", settings.effectColorMode)
            .apply()
    }
}
