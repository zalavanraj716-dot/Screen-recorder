package com.example.screenrecorder

import android.content.Context

object RecorderPrefs {
    private const val PREFS_NAME = "screen_recorder_prefs"
    private const val KEY_QUALITY = "quality"
    private const val KEY_FPS = "fps"
    private const val KEY_CODEC = "codec"
    private const val KEY_AUDIO = "audio"

    val qualityOptions = listOf("1080p", "720p")
    val fpsOptions = listOf(25, 30, 60, 90)
    val codecOptions = listOf("H.264", "HEVC")

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getQuality(context: Context): String =
        prefs(context).getString(KEY_QUALITY, "1080p") ?: "1080p"

    fun setQuality(context: Context, quality: String) {
        prefs(context).edit().putString(KEY_QUALITY, quality).apply()
    }

    fun getFps(context: Context): Int =
        prefs(context).getInt(KEY_FPS, 30)

    fun setFps(context: Context, fps: Int) {
        prefs(context).edit().putInt(KEY_FPS, fps).apply()
    }

    fun getCodec(context: Context): String =
        prefs(context).getString(KEY_CODEC, "H.264") ?: "H.264"

    fun setCodec(context: Context, codec: String) {
        prefs(context).edit().putString(KEY_CODEC, codec).apply()
    }

    fun isAudioEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUDIO, true)

    fun setAudioEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUDIO, enabled).apply()
    }
}
