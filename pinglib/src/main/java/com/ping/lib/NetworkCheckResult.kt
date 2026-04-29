package com.ping.lib

data class NetworkCheckResult(
    val isConnected: Boolean,
    val hasInternet: Boolean,
    val quality: NetworkQuality,
    val latency: Long,
    val method: String,
    val details: String
)
