package com.hicar.explorer

import android.content.Context
import android.os.Build

/** Persisted video & display configuration for tuning performance on target head units. */
object HiCarPrefs {
    private const val PREFS_NAME = "hicar_prefs"
    private const val KEY_WIDTH = "video_width"
    private const val KEY_HEIGHT = "video_height"
    private const val KEY_FPS = "video_fps"
    private const val KEY_BITRATE_BPS = "video_bitrate_bps"
    private const val KEY_DPI = "video_dpi"
    private const val KEY_USE_CAR_MIC = "use_car_mic"

    data class VideoConfig(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateBps: Int,
        val dpi: Int,
        val useCarMic: Boolean = true
    ) {
        val label: String get() = "${height}P ${fps}FPS"
    }

    fun defaults(): VideoConfig {
        val legacy = Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP
        return VideoConfig(
            width = 1920,
            height = 1080,
            fps = if (legacy) 30 else 60,
            bitrateBps = if (legacy) 5_000_000 else 10_000_000,
            dpi = 160,
            useCarMic = !legacy
        )
    }

    fun load(context: Context): VideoConfig {
        val d = defaults()
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return VideoConfig(
            width = sp.getInt(KEY_WIDTH, d.width),
            height = sp.getInt(KEY_HEIGHT, d.height),
            fps = sp.getInt(KEY_FPS, d.fps),
            bitrateBps = sp.getInt(KEY_BITRATE_BPS, d.bitrateBps),
            dpi = sp.getInt(KEY_DPI, d.dpi),
            useCarMic = sp.getBoolean(KEY_USE_CAR_MIC, d.useCarMic)
        )
    }

    fun save(context: Context, config: VideoConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_WIDTH, config.width)
            .putInt(KEY_HEIGHT, config.height)
            .putInt(KEY_FPS, config.fps)
            .putInt(KEY_BITRATE_BPS, config.bitrateBps)
            .putInt(KEY_DPI, config.dpi)
            .putBoolean(KEY_USE_CAR_MIC, config.useCarMic)
            .apply()
    }
}
