package com.jiche.carwith.screen

import android.content.Context

/**
 * How the two handlebar arrows drive CarLife.
 *
 * SEQUENCE is the default for a non-touch dash: SEEK_SUB/SEEK_ADD act like a rotary
 * knob and walk the focus through the page, including horizontally arranged items.
 * DIRECTION keeps the old DPAD_UP/DPAD_DOWN behavior for pages that only understand
 * a four-way focus grid.
 */
object HandlebarModeStore {
    private const val PREFS = "moto_handlebar_mode"
    private const val KEY_SEQUENCE = "sequence"

    fun isSequence(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEQUENCE, true)

    fun setSequence(context: Context, sequence: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SEQUENCE, sequence)
            .apply()
    }
}
