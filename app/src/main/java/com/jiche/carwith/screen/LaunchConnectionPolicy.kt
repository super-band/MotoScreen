package com.jiche.carwith.screen

import android.content.Context

object LaunchConnectionPolicy {
    fun shouldAutoConnect(
        enabled: Boolean,
        hasSavedVehicle: Boolean,
        serviceActive: Boolean,
    ): Boolean = enabled && hasSavedVehicle && !serviceActive
}

object AutoConnectStore {
    private const val PREFS = "moto_connection"
    private const val KEY_AUTO_CONNECT_SAVED_VEHICLE = "auto_connect_saved_vehicle"
    private const val KEY_DEFAULT_OFF_MIGRATED = "auto_connect_default_off_migrated"

    fun isEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_DEFAULT_OFF_MIGRATED, false)) {
            // Older builds could leave this enabled. Make the new default explicit
            // once; the rider can still opt back in from the home switch.
            prefs.edit()
                .putBoolean(KEY_AUTO_CONNECT_SAVED_VEHICLE, false)
                .putBoolean(KEY_DEFAULT_OFF_MIGRATED, true)
                .apply()
            return false
        }
        return prefs.getBoolean(KEY_AUTO_CONNECT_SAVED_VEHICLE, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CONNECT_SAVED_VEHICLE, enabled)
            .apply()
    }
}
