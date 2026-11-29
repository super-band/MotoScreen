package com.jiche.carwith.screen

import android.app.Application

class MotoScreenApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLogger.clearStale(this)
        CrashLogger.install(this)
        MiniState.attach(this)
    }
}
