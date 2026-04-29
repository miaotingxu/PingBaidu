package com.ping.lib.internal

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.ping.lib.NetworkQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal object NetworkUtils {
    private const val TAG = "PingNetwork"

    // 超时参数（针对弱网环境优化）
    private const val HTTP_CONNECT_TIMEOUT = 3000
    private const val HTTP_READ_TIMEOUT = 3000
    private const val DNS_REACHABLE_TIMEOUT = 2000
    private const val TOTAL_CHECK_TIMEOUT = 15000L
    private const val SINGLE_CHECK_TIMEOUT = 5000L
    private const val PROCESS_TIMEOUT = 5000L

    private val CHECK_HOSTS = listOf("www.baidu.com", "www.qq.com", "connect.rom.miui.com")
    private val HTTP_CHECK_URLS = listOf(
        "http://connect.rom.miui.com/generate_204",
        "http://www.baidu.com",
        "http://www.qq.com"
    )
    private val DNS_SERVERS = listOf("223.5.5.5", "114.114.114.114", "8.8.8.8")

    private val isChecking = AtomicBoolean(false)
    private val consecutiveFailures = AtomicInteger(0)
    private val lastCheckTime = AtomicLong(0)

    data class PingResult(
        val isSuccess: Boolean,
        val latency: Long,
        val host: String,
        val timestamp: Long,
        val errorMessage: String? = null,
        val method: String = "unknown"
    ) {
        override fun toString(): String = if (isSuccess)
            "[$method] $host 成功, 延迟: ${latency}ms"
        else
            "[$method] $host 失败, 耗时: ${latency}ms${errorMessage?.let { ", 错误: $it" } ?: ""}"
    }

    data class CheckResult(
        val isConnected: Boolean,
        val hasInternet: Boolean,
        val latency: Long,
        val method: String,
        val details: String
    )

    fun getConsecutiveFailures(): Int = consecutiveFailures.get()

    fun resetConsecutiveFailures() {
        consecutiveFailures.set(0)
    }

    fun hasInternetCapability(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        @Suppress("DEPRECATION")
        val info = cm.activeNetworkInfo
        @Suppress("DEPRECATION")
        return info != null && info.isConnected
    }

    suspend fun checkInternetAccess(context: Context): CheckResult {
        val start = System.currentTimeMillis()
        lastCheckTime.set(start)

        if (!hasInternetCapability(context)) {
            consecutiveFailures.incrementAndGet()
            return CheckResult(false, false, System.currentTimeMillis() - start,
                "capability_check", "无网络连接能力")
        }

        if (!isChecking.compareAndSet(false, true)) {
            return CheckResult(false, false, 0, "skipped", "检测进行中，跳过")
        }

        try {
            val result = withTimeoutOrNull(TOTAL_CHECK_TIMEOUT) { performChecks() }
                ?: CheckResult(false, false, System.currentTimeMillis() - start,
                    "timeout", "检测超时(${TOTAL_CHECK_TIMEOUT}ms)")

            if (result.hasInternet) {
                resetConsecutiveFailures()
            } else {
                consecutiveFailures.incrementAndGet()
            }
            return result
        } finally {
            isChecking.set(false)
        }
    }

    private suspend fun performChecks(): CheckResult {
        val httpResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) { checkByHttp() }
            ?: PingResult(false, SINGLE_CHECK_TIMEOUT, "HTTP", System.currentTimeMillis(),
                "HTTP检测超时", "http")

        if (httpResult.isSuccess) {
            return buildSuccessResult(httpResult)
        }

        val pingResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) { checkBySystemPing() }
            ?: PingResult(false, SINGLE_CHECK_TIMEOUT, "PING", System.currentTimeMillis(),
                "Ping检测超时", "system_ping")

        if (pingResult.isSuccess) {
            return buildSuccessResult(pingResult)
        }

        // DNS 仅作为辅助判断，不单独认定有外网
        val dnsResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) { checkByDns() }
        val dnsOk = dnsResult?.isSuccess == true
        val dnsDetails = if (dnsOk) dnsResult.toString() else "DNS检测也失败"

        return CheckResult(false, false, httpResult.latency, "all_failed",
            "所有检测方式均失败: HTTP=${httpResult.errorMessage}, Ping=${pingResult.errorMessage}, DNS=$dnsDetails")
    }

    private fun buildSuccessResult(result: PingResult): CheckResult {
        val quality = NetworkQuality.fromLatency(result.latency)
        val suffix = if (quality != NetworkQuality.STRONG) " [网络质量: ${quality.displayName}]" else ""
        return CheckResult(true, true, result.latency, result.method,
            "${result.toString()}$suffix")
    }

    private suspend fun checkByHttp(): PingResult = withContext(Dispatchers.IO) {
        for (url in HTTP_CHECK_URLS) {
            try {
                val urlStart = System.currentTimeMillis()
                val r = performHttpCheck(url, urlStart)
                if (r.isSuccess) return@withContext r
            } catch (_: Exception) {}
        }
        PingResult(false, 0, "HTTP", System.currentTimeMillis(), "所有HTTP检测失败", "http")
    }

    private fun performHttpCheck(urlString: String, start: Long): PingResult {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(urlString).openConnection() as HttpURLConnection
            conn.connectTimeout = HTTP_CONNECT_TIMEOUT
            conn.readTimeout = HTTP_READ_TIMEOUT
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = true
            conn.useCaches = false
            conn.doInput = false
            conn.connect()
            val code = conn.responseCode
            val latency = System.currentTimeMillis() - start
            val ok = code == 204 || code == 200 || code in 300..399
            return PingResult(ok, latency, urlString, System.currentTimeMillis(),
                if (ok) null else "HTTP $code", "http")
        } catch (e: Exception) {
            return PingResult(false, System.currentTimeMillis() - start, urlString,
                System.currentTimeMillis(), e.message?.take(50), "http")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private suspend fun checkBySystemPing(): PingResult = withContext(Dispatchers.IO) {
        for (host in CHECK_HOSTS) {
            try {
                val hostStart = System.currentTimeMillis()
                val r = performSystemPing(host, hostStart)
                if (r.isSuccess) return@withContext r
            } catch (_: Exception) {}
        }
        PingResult(false, 0, "PING", System.currentTimeMillis(), "所有Ping检测失败", "system_ping")
    }

    private fun performSystemPing(host: String, start: Long): PingResult {
        var process: Process? = null
        var reader: BufferedReader? = null
        try {
            process = Runtime.getRuntime().exec(arrayOf("ping", "-c", "1", "-W", "2", host))
            reader = BufferedReader(InputStreamReader(process.inputStream))
            val output = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                output.append(line)
            }
            val completed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                process.waitFor(PROCESS_TIMEOUT, TimeUnit.MILLISECONDS)
            else
                waitForLegacy(process, PROCESS_TIMEOUT)

            if (!completed) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    process.destroyForcibly()
                else
                    process.destroy()
                return PingResult(false, System.currentTimeMillis() - start, host,
                    System.currentTimeMillis(), "进程超时", "system_ping")
            }

            val exit = process.exitValue()
            val latency = System.currentTimeMillis() - start
            return if (exit == 0) {
                val parsedLatency = parsePingRtt(output.toString()) ?: latency
                PingResult(true, parsedLatency, host, System.currentTimeMillis(),
                    method = "system_ping")
            } else {
                PingResult(false, latency, host, System.currentTimeMillis(),
                    "Exit code: $exit", "system_ping")
            }
        } catch (e: Exception) {
            return PingResult(false, System.currentTimeMillis() - start, host,
                System.currentTimeMillis(), e.message?.take(50), "system_ping")
        } finally {
            try { reader?.close() } catch (_: Exception) {}
            try { process?.destroy() } catch (_: Exception) {}
        }
    }

    private fun parsePingRtt(output: String): Long? {
        val patterns = listOf("time=([\\d.]+)\\s*ms", "rtt\\s+min/avg/max/mdev\\s*=\\s*[\\d.]+/([\\d.]+)/")
        for (pattern in patterns) {
            val regex = Regex(pattern)
            val match = regex.find(output)
            if (match != null) {
                return match.groupValues[1].toDoubleOrNull()?.toLong()
            }
        }
        return null
    }

    private fun waitForLegacy(process: Process, timeoutMs: Long): Boolean {
        val s = System.currentTimeMillis()
        while (System.currentTimeMillis() - s < timeoutMs) {
            try { process.exitValue(); return true } catch (_: IllegalThreadStateException) {
                Thread.sleep(50)
            }
        }
        return false
    }

    private suspend fun checkByDns(): PingResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        for (dns in DNS_SERVERS) {
            try {
                val dnsStart = System.currentTimeMillis()
                val addr = InetAddress.getByName(dns)
                if (addr.isReachable(DNS_REACHABLE_TIMEOUT)) {
                    for (host in CHECK_HOSTS) {
                        try {
                            val hostAddr = InetAddress.getByName(host)
                            val latency = System.currentTimeMillis() - dnsStart
                            return@withContext PingResult(true, latency,
                                "$host (${hostAddr.hostAddress})", System.currentTimeMillis(),
                                method = "dns")
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }
        PingResult(false, System.currentTimeMillis() - start, "DNS",
            System.currentTimeMillis(), "DNS检测失败", "dns")
    }
}
