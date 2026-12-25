package com.carlauncher.custom

import android.app.Application

class CarLauncherApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashReportManager.install(this)
    }
}
