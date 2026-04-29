package com.ping.lib.internal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.ping.lib.NetworkCheckResult
import com.ping.lib.NetworkMonitor
import com.ping.lib.NetworkQuality
import kotlinx.coroutines.*

internal class PingForegroundService : Service() {

    companion object {
        private const val TAG = "PingLibService"
        private const val NOTIFICATION_ID = 2001
        private const val CHANNEL_ID = "ping_lib_channel"
        private const val WAKE_LOCK_TIMEOUT = 10 * 60 * 1000L
        const val ACTION_START = "com.ping.lib.action.START"
        const val ACTION_STOP = "com.ping.lib.action.STOP"
        const val ACTION_RESTART = "com.ping.lib.action.RESTART"
        @Volatile var isRunning = false; private set
    }

    private var serviceJob: Job? = null
    private var serviceScope: CoroutineScope? = null
    private var pingJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var successCount = 0L
    @Volatile private var failCount = 0L
    @Volatile private var currentQuality = NetworkQuality.NONE
    private var isWeakNetwork = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        val job = SupervisorJob()
        serviceJob = job
        serviceScope = CoroutineScope(Dispatchers.IO + job)
        createNotificationChannel()
        acquireWakeLock()
        registerNetworkCallback()
        val cfg = NetworkMonitor.config
        if (cfg.enableLogging) LogManager.init(applicationContext, cfg.logFolderName)
        startForeground(NOTIFICATION_ID, createNotification("服务启动中..."))
        startPingTask()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_RESTART, ACTION_START -> { if (pingJob?.isActive != true) startPingTask() }
            else -> { if (pingJob?.isActive != true) startPingTask() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        pingJob?.cancel()
        serviceJob?.cancel()
        releaseWakeLock()
        unregisterNetworkCallback()
        if (NetworkMonitor.config.enableLogging) LogManager.shutdown()
        sendRestartBroadcast()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "网络检测", NotificationManager.IMPORTANCE_LOW).apply {
                description = "网络连通性检测服务"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun createNotification(status: String): Notification {
        val cfg = NetworkMonitor.config
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(cfg.notificationTitle)
            .setContentText(status)
            .setSmallIcon(cfg.notificationIcon)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(status: String) {
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, createNotification(status))
        } catch (e: Exception) {
            Log.e(TAG, "Notification error", e)
        }
    }

    private fun acquireWakeLock() {
        try {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG::WakeLock")
                .apply { acquire(WAKE_LOCK_TIMEOUT) }
        } catch (e: Exception) {
            Log.e(TAG, "WakeLock error", e)
        }
    }

    private fun releaseWakeLock() {
        try { wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null } catch (_: Exception) {}
    }

    private fun renewWakeLock() {
        try { wakeLock?.let { if (it.isHeld) it.acquire(WAKE_LOCK_TIMEOUT) } } catch (_: Exception) {}
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    if (NetworkMonitor.config.enableLogging) {
                        LogManager.log("网络连接丢失", false)
                        LogManager.forceFlush()
                    }
                    NetworkUtils.resetConsecutiveFailures()
                }
            }
            cm.registerNetworkCallback(req, networkCallback!!)
        } catch (e: Exception) {
            Log.e(TAG, "NetworkCallback error", e)
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(it)
            }
            networkCallback = null
        } catch (_: Exception) {}
    }

    private fun calculateInterval(): Long {
        val cfg = NetworkMonitor.config
        val threshold = cfg.consecutiveFailuresThreshold
        val failures = NetworkUtils.getConsecutiveFailures()
        return when {
            currentQuality == NetworkQuality.WEAK || failures >= threshold -> cfg.weakNetworkIntervalMs
            currentQuality == NetworkQuality.MODERATE -> (cfg.pingIntervalMs * 2).coerceAtMost(cfg.weakNetworkIntervalMs)
            else -> cfg.pingIntervalMs
        }
    }

    private fun startPingTask() {
        pingJob?.cancel()
        val scope = serviceScope ?: return
        pingJob = scope.launch {
            while (isActive) {
                try {
                    performPing()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (NetworkMonitor.config.enableLogging) {
                        LogManager.log("检测异常: ${e.message}", false)
                        LogManager.forceFlush()
                    }
                }
                renewWakeLock()
                val interval = calculateInterval()
                try { delay(interval) } catch (e: CancellationException) { throw e }
            }
        }
    }

    private suspend fun performPing() {
        val r = try {
            NetworkUtils.checkInternetAccess(applicationContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NetworkUtils.CheckResult(false, false, 0, "error", "检测异常: ${e.message}")
        }

        val quality = NetworkQuality.fromLatency(r.latency)
        currentQuality = if (r.hasInternet) quality else NetworkQuality.NONE
        val wasWeak = isWeakNetwork
        isWeakNetwork = quality == NetworkQuality.WEAK || quality == NetworkQuality.NONE

        if (r.hasInternet) successCount++ else failCount++

        if (NetworkMonitor.config.enableLogging) {
            LogManager.log(r.details, r.hasInternet)
            LogManager.forceFlush()
        }

        val result = NetworkCheckResult(
            r.isConnected, r.hasInternet, quality, r.latency, r.method, r.details
        )
        NetworkMonitor.listeners.forEach {
            try { it.onResult(result) } catch (_: Exception) {}
        }

        val qualityLabel = when (quality) {
            NetworkQuality.STRONG -> "强"
            NetworkQuality.MODERATE -> "中"
            NetworkQuality.WEAK -> "弱"
            NetworkQuality.NONE -> "无"
        }
        val connStatus = if (r.hasInternet) "连通" else "断开"
        val status = "成功: $successCount | 失败: $failCount | 质量: $qualityLabel | $connStatus [${r.method}]"
        withContext(Dispatchers.Main) { updateNotification(status) }

        if (wasWeak && !isWeakNetwork) {
            if (NetworkMonitor.config.enableLogging) {
                LogManager.log("网络质量恢复: ${quality.displayName} (延迟: ${r.latency}ms)", true)
            }
        } else if (!wasWeak && isWeakNetwork) {
            if (NetworkMonitor.config.enableLogging) {
                LogManager.log("网络质量下降: ${quality.displayName} (延迟: ${r.latency}ms)", false)
            }
        }
    }

    private fun sendRestartBroadcast() {
        try {
            sendBroadcast(Intent(this, ServiceRestartReceiver::class.java).apply {
                action = ACTION_RESTART
            })
        } catch (e: Exception) {
            Log.e(TAG, "Restart broadcast error", e)
        }
    }
}
