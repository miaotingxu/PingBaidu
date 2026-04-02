package com.ping.baidu

import android.app.Application
import android.util.Log

class PingApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Log.d("PingApplication", "Application onCreate")
    }
}
