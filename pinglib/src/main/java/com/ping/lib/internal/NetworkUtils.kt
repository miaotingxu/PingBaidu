package com.ping.lib.internal

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object NetworkUtils {
    private const val TAG = "PingNetwork"
    private const val CONNECT_TIMEOUT = 1500
    private const val READ_TIMEOUT = 1500
    private const val TIMEOUT_MS = 2000
    private const val TOTAL_CHECK_TIMEOUT = 10000L
    private const val SINGLE_CHECK_TIMEOUT = 2500L
    private const val PROCESS_TIMEOUT = 3000L

    private val CHECK_HOSTS = listOf("www.baidu.com", "www.qq.com", "connect.rom.miui.com")
    private val HTTP_CHECK_URLS = listOf(
        "http://www.baidu.com",
        "http://connect.rom.miui.com/generate_204",
        "http://www.qq.com"
    )
    private val isChecking = AtomicBoolean(false)

    data class PingResult(
        val isSuccess: Boolean, val latency: Long, val host: String,
        val timestamp: Long, val errorMessage: String? = null, val method: String = "unknown"
    ) {
        override fun toString(): String = if (isSuccess) "[$method] $host 成功, 延迟: ${latency}ms"
        else "[$method] $host 失败, 耗时: ${latency}ms${errorMessage?.let { ", 错误: $it" } ?: ""}"
    }

    data class CheckResult(
        val isConnected: Boolean, val hasInternet: Boolean,
        val latency: Long, val method: String, val details: String
    )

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
        if (!hasInternetCapability(context)) {
            return CheckResult(false, false, System.currentTimeMillis() - start, "capability_check", "无网络连接能力")
        }
        if (!isChecking.compareAndSet(false, true)) {
            return CheckResult(false, false, 0, "skipped", "检测进行中，跳过")
        }
        try {
            return withTimeoutOrNull(TOTAL_CHECK_TIMEOUT) { performChecks(start) }
                ?: CheckResult(false, false, System.currentTimeMillis() - start, "timeout", "检测超时(${TOTAL_CHECK_TIMEOUT}ms)")
        } finally {
            isChecking.set(false)
        }
    }

    private suspend fun performChecks(start: Long): CheckResult {
        val httpResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) { checkByHttp() }
            ?: PingResult(false, SINGLE_CHECK_TIMEOUT, "HTTP", System.currentTimeMillis(), "HTTP检测超时", "http")
        if (httpResult.isSuccess) return CheckResult(true, true, httpResult.latency, httpResult.method, httpResult.toString())

        val pingResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) { checkBySystemPing() }
            ?: PingResult(false, SINGLE_CHECK_TIMEOUT, "PING", System.currentTimeMillis(), "Ping检测超时", "system_ping")
        if (pingResult.isSuccess) return CheckResult(true, true, pingResult.latency, pingResult.method, pingResult.toString())

        val dnsResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) { checkByDns() }
            ?: PingResult(false, SINGLE_CHECK_TIMEOUT, "DNS", System.currentTimeMillis(), "DNS检测超时", "dns")
        if (dnsResult.isSuccess) return CheckResult(true, true, dnsResult.latency, dnsResult.method, dnsResult.toString())

        return CheckResult(false, false, System.currentTimeMillis() - start, "all_failed",
            "所有检测方式均失败: HTTP=${httpResult.errorMessage}, Ping=${pingResult.errorMessage}, DNS=${dnsResult.errorMessage}")
    }

    private suspend fun checkByHttp(): PingResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        for (url in HTTP_CHECK_URLS) {
            try {
                val r = performHttpCheck(url, start)
                if (r.isSuccess) return@withContext r
            } catch (_: Exception) {}
        }
        PingResult(false, System.currentTimeMillis() - start, "HTTP", System.currentTimeMillis(), "所有HTTP检测失败", "http")
    }

    private fun performHttpCheck(urlString: String, start: Long): PingResult {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(urlString).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT; conn.readTimeout = READ_TIMEOUT
            conn.requestMethod = "GET"; conn.instanceFollowRedirects = false; conn.useCaches = false; conn.doInput = false
            val code = conn.responseCode; val latency = System.currentTimeMillis() - start
            val ok = code == 204 || (code == 200 && (urlString.contains("baidu") || urlString.contains("qq"))) || code in 300..399
            return PingResult(ok, latency, urlString, System.currentTimeMillis(), method = "http")
        } catch (e: Exception) {
            return PingResult(false, System.currentTimeMillis() - start, urlString, System.currentTimeMillis(), e.message?.take(50), "http")
        } finally { try { conn?.disconnect() } catch (_: Exception) {} }
    }

    private suspend fun checkBySystemPing(): PingResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        for (host in CHECK_HOSTS) {
            try {
                val r = performSystemPing(host, start)
                if (r.isSuccess) return@withContext r
            } catch (_: Exception) {}
        }
        PingResult(false, System.currentTimeMillis() - start, "PING", System.currentTimeMillis(), "所有Ping检测失败", "system_ping")
    }

    private fun performSystemPing(host: String, start: Long): PingResult {
        var process: Process? = null; var reader: BufferedReader? = null
        try {
            process = Runtime.getRuntime().exec(arrayOf("ping", "-c", "1", "-W", "2", host))
            reader = BufferedReader(InputStreamReader(process.inputStream))
            while (reader.readLine() != null) {}
            val completed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) process.waitFor(PROCESS_TIMEOUT, TimeUnit.MILLISECONDS)
            else waitForLegacy(process, PROCESS_TIMEOUT)
            if (!completed) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) process.destroyForcibly() else process.destroy()
                return PingResult(false, System.currentTimeMillis() - start, host, System.currentTimeMillis(), "进程超时", "system_ping")
            }
            val exit = process.exitValue(); val latency = System.currentTimeMillis() - start
            return PingResult(exit == 0, latency, host, System.currentTimeMillis(), if (exit == 0) null else "Exit code: $exit", "system_ping")
        } catch (e: Exception) {
            return PingResult(false, System.currentTimeMillis() - start, host, System.currentTimeMillis(), e.message?.take(50), "system_ping")
        } finally { try { reader?.close() } catch (_: Exception) {}; process?.destroy() }
    }

    private fun waitForLegacy(process: Process, timeoutMs: Long): Boolean {
        val s = System.currentTimeMillis()
        while (System.currentTimeMillis() - s < timeoutMs) {
            try { process.exitValue(); return true } catch (_: IllegalThreadStateException) { Thread.sleep(50) }
        }
        return false
    }

    private suspend fun checkByDns(): PingResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        for (dns in listOf("8.8.8.8", "114.114.114.114", "223.5.5.5")) {
            try {
                if (InetAddress.getByName(dns).isReachable(TIMEOUT_MS)) {
                    for (host in CHECK_HOSTS) {
                        try {
                            val addr = InetAddress.getByName(host)
                            return@withContext PingResult(true, System.currentTimeMillis() - start, "$host (${addr.hostAddress})", System.currentTimeMillis(), method = "dns")
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }
        PingResult(false, System.currentTimeMillis() - start, "DNS", System.currentTimeMillis(), "DNS检测失败", "dns")
    }
}
