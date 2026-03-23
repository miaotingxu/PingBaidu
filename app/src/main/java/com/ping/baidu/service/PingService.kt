package com.ping.baidu.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import com.ping.baidu.MainActivity
import com.ping.baidu.R
import com.ping.baidu.receiver.ServiceRestartReceiver
import com.ping.baidu.util.LogManager
import com.ping.baidu.util.NetworkUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PingService : Service() {

    companion object {
        private const val TAG = "PingService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "ping_service_channel"
        private const val CHANNEL_NAME = "Ping服务"
        private const val PING_INTERVAL_MS = 3000L
        private const val WAKE_LOCK_TIMEOUT = 10 * 60 * 1000L

        const val ACTION_START = "com.ping.baidu.action.START"
        const val ACTION_STOP = "com.ping.baidu.action.STOP"
        const val ACTION_RESTART = "com.ping.baidu.action.RESTART"

        @Volatile
        var isRunning = false
            private set
    }

    private var serviceJob: Job? = null
    private var serviceScope: CoroutineScope? = null
    private var pingJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var successCount = 0L
    @Volatile
    private var failCount = 0L
    @Volatile
    private var lastPingTime = 0L

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "PingService onCreate")
        
        isRunning = true
        val job = SupervisorJob()
        serviceJob = job
        serviceScope = CoroutineScope(Dispatchers.IO + job)
        
        createNotificationChannel()
        acquireWakeLock()
        registerNetworkCallback()
        LogManager.init(applicationContext)
        startForeground(NOTIFICATION_ID, createNotification("服务启动中..."))
        
        Log.d(TAG, "PingService startPingTask")
        startPingTask()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "PingService onStartCommand, action: ${intent?.action}")

        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                restartPingTask()
            }
            else -> {
                if (pingJob?.isActive != true) {
                    startPingTask()
                }
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.d(TAG, "PingService onDestroy")

        isRunning = false
        
        pingJob?.cancel()
        pingJob = null
        
        serviceJob?.cancel()
        serviceJob = null
        
        releaseWakeLock()
        unregisterNetworkCallback()
        LogManager.shutdown()

        sendRestartBroadcast()

        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "网络连通性检测服务"
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(status: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }

        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("百度Ping服务")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(status: String) {
        try {
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify(NOTIFICATION_ID, createNotification(status))
        } catch (e: Exception) {
            Log.e(TAG, "Error updating notification", e)
        }
    }

    private fun acquireWakeLock() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$TAG::PingWakeLock"
            ).apply {
                acquire(WAKE_LOCK_TIMEOUT)
            }
            Log.d(TAG, "WakeLock acquired")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire wake lock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                    Log.d(TAG, "WakeLock released")
                }
            }
            wakeLock = null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release wake lock", e)
        }
    }

    private fun renewWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.acquire(WAKE_LOCK_TIMEOUT)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to renew wake lock", e)
        }
    }

    private fun registerNetworkCallback() {
        try {
            val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

            val networkRequest = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()

            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.d(TAG, "Network available: $network")
                }

                override fun onLost(network: Network) {
                    Log.d(TAG, "Network lost: $network")
                    LogManager.log("网络连接丢失", false)
                    LogManager.forceFlush()
                }
            }

            connectivityManager.registerNetworkCallback(networkRequest, networkCallback!!)
            Log.d(TAG, "Network callback registered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register network callback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let {
                val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                connectivityManager.unregisterNetworkCallback(it)
                Log.d(TAG, "Network callback unregistered")
            }
            networkCallback = null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unregister network callback", e)
        }
    }

    private fun startPingTask() {
        pingJob?.cancel()
        
        val scope = serviceScope ?: return
        
        pingJob = scope.launch {
            Log.d(TAG, "Starting ping task")

            while (isActive) {
                try {
                    performPing()
                } catch (e: CancellationException) {
                    Log.d(TAG, "Ping task cancelled")
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Ping task error", e)
                    LogManager.log("检测异常: ${e.message}", false)
                    LogManager.forceFlush()
                }

                renewWakeLock()
                
                try {
                    delay(PING_INTERVAL_MS)
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
    }

    private fun restartPingTask() {
        Log.d(TAG, "Restarting ping task")
        startPingTask()
    }

    private suspend fun performPing() {
        lastPingTime = System.currentTimeMillis()
        val threadId = Thread.currentThread().id
        
        Log.d(TAG, "[$threadId] performPing started at $lastPingTime")

        val checkResult = try {
            Log.d(TAG, "[$threadId] Calling NetworkUtils.checkInternetAccess...")
            val result = NetworkUtils.checkInternetAccess(applicationContext)
            Log.d(TAG, "[$threadId] NetworkUtils.checkInternetAccess returned: ${result.method}, success=${result.hasInternet}")
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "[$threadId] Ping execution failed", e)
            NetworkUtils.NetworkCheckResult(
                isConnected = false,
                hasInternet = false,
                isCaptivePortal = false,
                latency = 0,
                method = "error",
                details = "检测异常: ${e.message}"
            )
        }

        if (checkResult.hasInternet) {
            successCount++
        } else {
            failCount++
        }

        Log.d(TAG, "[$threadId] Writing to log: ${checkResult.details}")
        LogManager.log(checkResult.details, checkResult.hasInternet)
        LogManager.forceFlush()
        Log.d(TAG, "[$threadId] Log written and flushed")

        val status = "成功: $successCount | 失败: $failCount | ${if (checkResult.hasInternet) "连通" else "断开"} [${checkResult.method}]"
        
        withContext(Dispatchers.Main) {
            updateNotification(status)
        }

        Log.d(TAG, "[$threadId] Network check complete: ${checkResult.method}, latency=${checkResult.latency}ms")
    }

    private fun sendRestartBroadcast() {
        try {
            val intent = Intent(this, ServiceRestartReceiver::class.java).apply {
                action = ACTION_RESTART
            }
            sendBroadcast(intent)
            Log.d(TAG, "Restart broadcast sent")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send restart broadcast", e)
        }
    }
}
