package com.ping.baidu

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import com.ping.baidu.util.LogManager

class PingApplication : Application() {
    
    companion object {
        private const val TAG = "PingApplication"
        const val CHANNEL_ID = "ping_service_channel"
    }
    
    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Application onCreate")
        
        createNotificationChannel()
        LogManager.init(this)
    }
    
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ping服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "网络连通性检测服务通知"
                setShowBadge(false)
            }
            
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }
}
