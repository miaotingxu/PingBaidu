package com.ping.lib

import android.content.Context
import android.content.Intent
import android.os.Build
import com.ping.lib.internal.PingForegroundService
import com.ping.lib.internal.PrefManager
import java.util.concurrent.CopyOnWriteArrayList

object NetworkMonitor {

    internal val listeners = CopyOnWriteArrayList<NetworkCheckListener>()

    @Volatile
    internal var config = MonitorConfig()
        private set

    fun start(context: Context, config: MonitorConfig = MonitorConfig()) {
        this.config = config
        PrefManager.setServiceEnabled(context, true)
        val intent = Intent(context, PingForegroundService::class.java).apply {
            action = PingForegroundService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun stop(context: Context) {
        PrefManager.setServiceEnabled(context, false)
        val intent = Intent(context, PingForegroundService::class.java).apply {
            action = PingForegroundService.ACTION_STOP
        }
        context.startService(intent)
    }

    fun isRunning(): Boolean = PingForegroundService.isRunning

    fun addListener(listener: NetworkCheckListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: NetworkCheckListener) {
        listeners.remove(listener)
    }
}
