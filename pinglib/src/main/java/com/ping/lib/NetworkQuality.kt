package com.ping.lib

enum class NetworkQuality(val displayName: String) {
    STRONG("强"),
    MODERATE("中"),
    WEAK("弱"),
    NONE("无");

    companion object {
        fun fromLatency(latencyMs: Long): NetworkQuality = when {
            latencyMs < 0 -> NONE
            latencyMs <= 200 -> STRONG
            latencyMs <= 500 -> MODERATE
            latencyMs <= 2000 -> WEAK
            else -> NONE
        }
    }
}
