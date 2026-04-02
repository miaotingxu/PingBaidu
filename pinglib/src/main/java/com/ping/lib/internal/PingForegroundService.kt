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

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        val job = SupervisorJob(); serviceJob = job; serviceScope = CoroutineScope(Dispatchers.IO + job)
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
        isRunning = false; pingJob?.cancel(); serviceJob?.cancel()
        releaseWakeLock(); unregisterNetworkCallback()
        if (NetworkMonitor.config.enableLogging) LogManager.shutdown()
        sendRestartBroadcast()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "网络检测", NotificationManager.IMPORTANCE_LOW).apply {
                description = "网络连通性检测服务"; setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun createNotification(status: String): Notification {
        val cfg = NetworkMonitor.config
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(cfg.notificationTitle).setContentText(status)
            .setSmallIcon(cfg.notificationIcon).setOngoing(true).setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW).build()
    }

    private fun updateNotification(status: String) {
        try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, createNotification(status)) }
        catch (e: Exception) { Log.e(TAG, "Notification error", e) }
    }
    private fun acquireWakeLock() {
        try {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG::WakeLock").apply { acquire(WAKE_LOCK_TIMEOUT) }
        } catch (e: Exception) { Log.e(TAG, "WakeLock error", e) }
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
            val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    if (NetworkMonitor.config.enableLogging) { LogManager.log("网络连接丢失", false); LogManager.forceFlush() }
                }
            }
            cm.registerNetworkCallback(req, networkCallback!!)
        } catch (e: Exception) { Log.e(TAG, "NetworkCallback error", e) }
    }

    private fun unregisterNetworkCallback() {
        try { networkCallback?.let { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) }; networkCallback = null }
        catch (_: Exception) {}
    }

    private fun startPingTask() {
        pingJob?.cancel()
        val scope = serviceScope ?: return
        val interval = NetworkMonitor.config.pingIntervalMs
        pingJob = scope.launch {
            while (isActive) {
                try { performPing() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    if (NetworkMonitor.config.enableLogging) { LogManager.log("检测异常: ${e.message}", false); LogManager.forceFlush() }
                }
                renewWakeLock()
                try { delay(interval) } catch (e: CancellationException) { throw e }
            }
        }
    }

    private suspend fun performPing() {
        val r = try { NetworkUtils.checkInternetAccess(applicationContext) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { NetworkUtils.CheckResult(false, false, 0, "error", "检测异常: ${e.message}") }

        if (r.hasInternet) successCount++ else failCount++
        if (NetworkMonitor.config.enableLogging) { LogManager.log(r.details, r.hasInternet); LogManager.forceFlush() }

        val result = NetworkCheckResult(r.isConnected, r.hasInternet, r.latency, r.method, r.details)
        NetworkMonitor.listeners.forEach { try { it.onResult(result) } catch (_: Exception) {} }

        val status = "成功: $successCount | 失败: $failCount | ${if (r.hasInternet) "连通" else "断开"} [${r.method}]"
        withContext(Dispatchers.Main) { updateNotification(status) }
    }

    private fun sendRestartBroadcast() {
        try { sendBroadcast(Intent(this, ServiceRestartReceiver::class.java).apply { action = ACTION_RESTART }) }
        catch (e: Exception) { Log.e(TAG, "Restart broadcast error", e) }
    }
}
