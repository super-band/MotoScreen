package com.jiche.carwith.screen

import android.content.Context

/** Persisted experimental video-mode choice. */
object VideoModeStore {
    private const val PREFS = "moto_video_mode"
    private const val KEY_FORCE_DIRECT = "force_direct"

    fun isForceDirect(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_FORCE_DIRECT, false)

    fun setForceDirect(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_FORCE_DIRECT, enabled)
            .apply()
    }
}
