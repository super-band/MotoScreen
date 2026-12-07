package com.jiche.carwith.screen

import android.content.Context

/** The Bluetooth audio sink the rider explicitly chose, instead of name guessing. */
object AudioSinkStore {
    private const val PREFS = "moto_audio_sink"
    private const val KEY_ADDRESS = "address"
    private const val KEY_NAME = "name"

    data class Sink(val address: String, val name: String)

    fun load(context: Context): Sink? {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val address = prefs.getString(KEY_ADDRESS, null)?.trim()?.uppercase().orEmpty()
        if (address.isEmpty()) return null
        val name = prefs.getString(KEY_NAME, null)?.trim().orEmpty()
        return Sink(address, name.ifEmpty { address })
    }

    fun save(context: Context, address: String, name: String) {
        val normalized = address.trim().uppercase()
        if (normalized.isEmpty()) return
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ADDRESS, normalized)
            .putString(KEY_NAME, name.trim())
            .apply()
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ADDRESS)
            .remove(KEY_NAME)
            .apply()
    }
}
