package com.ping.lib.internal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

internal class ServiceRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == PingForegroundService.ACTION_RESTART && PrefManager.isServiceEnabled(context)) {
            try {
                val serviceIntent = Intent(context, PingForegroundService::class.java).apply {
                    action = PingForegroundService.ACTION_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            } catch (e: Exception) {
                Log.e("PingLib", "Failed to restart service", e)
            }
        }
    }
}
