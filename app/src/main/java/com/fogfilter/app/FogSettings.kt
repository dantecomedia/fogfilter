package com.fogfilter.app

import android.content.SharedPreferences
import kotlin.math.pow

enum class ColorMode(val label: String) { NATURAL("Natural"), AMBER("Amber"), MONO("Hi-Contrast B&W") }

/** User-facing filter settings, every slider in 0..1. */
data class FogSettings(
    var dehaze: Float = 0.75f,
    var detail: Float = 0.45f,
    var sharpen: Float = 0.3f,
    var brightness: Float = 0.5f,
    var shadows: Float = 0.3f,
    var edges: Float = 0f,
    var mode: ColorMode = ColorMode.NATURAL,
    var autoExposure: Boolean = true,
    var preset: String = "Medium fog",
) {
    fun toParams(split: Float, fit: Boolean) = RenderParams(
        omega = 0.95f * dehaze,
        t0 = 0.4f - 0.3f * dehaze,
        detail = 2.5f * detail,
        sharpen = 1.2f * sharpen,
        brightness = 2f.pow((brightness - 0.5f) * 2f),
        gamma = 1f - 0.45f * shadows,
        saturation = 1.15f,
        edge = edges,
        mode = mode.ordinal,
        split = split,
        autoExposure = autoExposure,
        fit = fit,
    )

    fun save(prefs: SharedPreferences) {
        prefs.edit()
            .putFloat("dehaze", dehaze)
            .putFloat("detail", detail)
            .putFloat("sharpen", sharpen)
            .putFloat("brightness", brightness)
            .putFloat("shadows", shadows)
            .putFloat("edges", edges)
            .putInt("mode", mode.ordinal)
            .putBoolean("autoExposure", autoExposure)
            .putString("preset", preset)
            .apply()
    }

    companion object {
        fun load(prefs: SharedPreferences): FogSettings {
            val d = FogSettings()
            return FogSettings(
                dehaze = prefs.getFloat("dehaze", d.dehaze),
                detail = prefs.getFloat("detail", d.detail),
                sharpen = prefs.getFloat("sharpen", d.sharpen),
                brightness = prefs.getFloat("brightness", d.brightness),
                shadows = prefs.getFloat("shadows", d.shadows),
                edges = prefs.getFloat("edges", d.edges),
                mode = ColorMode.entries.getOrElse(prefs.getInt("mode", 0)) { ColorMode.NATURAL },
                autoExposure = prefs.getBoolean("autoExposure", true),
                preset = prefs.getString("preset", d.preset) ?: d.preset,
            )
        }

        val PRESETS: List<FogSettings> = listOf(
            FogSettings(0.55f, 0.35f, 0.25f, 0.5f, 0.2f, 0f, ColorMode.NATURAL, true, "Light fog"),
            FogSettings(0.75f, 0.45f, 0.3f, 0.5f, 0.3f, 0f, ColorMode.NATURAL, true, "Medium fog"),
            FogSettings(0.92f, 0.65f, 0.4f, 0.55f, 0.4f, 0.3f, ColorMode.NATURAL, true, "Dense fog"),
            FogSettings(0.7f, 0.45f, 0.15f, 0.65f, 0.7f, 0.3f, ColorMode.AMBER, true, "Night fog"),
            FogSettings(0.9f, 0.8f, 0.45f, 0.5f, 0.45f, 0.6f, ColorMode.MONO, true, "Max contrast"),
        )
    }
}
