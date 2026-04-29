package com.ping.lib

data class MonitorConfig(
    val pingIntervalMs: Long = 3000L,
    val weakNetworkIntervalMs: Long = 10000L,
    val consecutiveFailuresThreshold: Int = 3,
    val enableLogging: Boolean = true,
    val logFolderName: String = "network_monitor_log",
    val notificationTitle: String = "网络检测服务",
    val notificationIcon: Int = android.R.drawable.ic_dialog_info
)
