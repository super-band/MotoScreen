package com.jiche.carwith.screen

import android.content.Context

/** Whether the immersive control page shows its on-screen handlebar buttons. */
object VirtualControlsStore {
    private const val PREFS = "moto_control_ui"
    private const val KEY_ENABLED = "show_virtual_controls"

    fun isEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}
