package com.ping.baidu.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.ping.baidu.service.PingService
import com.ping.baidu.util.PreferenceManager

class ServiceRestartReceiver : BroadcastReceiver() {
    
    companion object {
        private const val TAG = "ServiceRestartReceiver"
    }
    
    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "Received broadcast: ${intent.action}")
        
        when (intent.action) {
            PingService.ACTION_RESTART -> {
                if (PreferenceManager.isServiceEnabled(context)) {
                    startService(context)
                }
            }
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON" -> {
                if (PreferenceManager.isServiceEnabled(context)) {
                    startService(context)
                }
            }
        }
    }
    
    private fun startService(context: Context) {
        try {
            val serviceIntent = Intent(context, PingService::class.java).apply {
                action = PingService.ACTION_START
            }
            
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            
            Log.d(TAG, "Service started")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start service", e)
        }
    }
}
