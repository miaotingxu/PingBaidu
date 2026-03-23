package com.ping.baidu.util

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

object NetworkUtils {
    private const val TAG = "PingNetwork"
    private const val TIMEOUT_MS = 2000
    private const val CONNECT_TIMEOUT = 1500
    private const val READ_TIMEOUT = 1500
    private const val TOTAL_CHECK_TIMEOUT = 10000L
    private const val SINGLE_CHECK_TIMEOUT = 2500L
    private const val PROCESS_TIMEOUT = 3000L
    
    private val CHECK_HOSTS = listOf(
        "www.baidu.com",
        "www.qq.com",
        "connect.rom.miui.com"
    )
    
    private val HTTP_CHECK_URLS = listOf(
        "http://www.baidu.com",
        "http://connect.rom.miui.com/generate_204",
        "http://www.qq.com"
    )
    
    private val isChecking = AtomicBoolean(false)
    
    data class PingResult(
        val isSuccess: Boolean,
        val latency: Long,
        val host: String,
        val timestamp: Long,
        val errorMessage: String? = null,
        val method: String = "unknown"
    ) {
        override fun toString(): String {
            return if (isSuccess) {
                "[$method] $host 成功, 延迟: ${latency}ms"
            } else {
                "[$method] $host 失败, 耗时: ${latency}ms${errorMessage?.let { ", 错误: $it" } ?: ""}"
            }
        }
    }
    
    data class NetworkCheckResult(
        val isConnected: Boolean,
        val hasInternet: Boolean,
        val isCaptivePortal: Boolean,
        val latency: Long,
        val method: String,
        val details: String
    )
    
    fun isNetworkAvailable(context: Context): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                   capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } else {
            @Suppress("DEPRECATION")
            val networkInfo = connectivityManager.activeNetworkInfo
            @Suppress("DEPRECATION")
            return networkInfo != null && networkInfo.isConnected
        }
    }
    
    fun hasInternetCapability(context: Context): Boolean {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            return isNetworkAvailable(context)
        }
    }
    
    suspend fun checkInternetAccess(context: Context): NetworkCheckResult {
        val startTime = System.currentTimeMillis()
        val threadId = Thread.currentThread().id
        
        Log.d(TAG, "[$threadId] Starting internet access check")
        
        if (!hasInternetCapability(context)) {
            Log.d(TAG, "[$threadId] No internet capability")
            return NetworkCheckResult(
                isConnected = false,
                hasInternet = false,
                isCaptivePortal = false,
                latency = System.currentTimeMillis() - startTime,
                method = "capability_check",
                details = "无网络连接能力"
            )
        }
        
        if (!isChecking.compareAndSet(false, true)) {
            Log.w(TAG, "[$threadId] Another check is in progress, skipping")
            return NetworkCheckResult(
                isConnected = false,
                hasInternet = false,
                isCaptivePortal = false,
                latency = 0,
                method = "skipped",
                details = "检测进行中，跳过"
            )
        }
        
        try {
            return withTimeoutOrNull(TOTAL_CHECK_TIMEOUT) {
                performChecks(startTime, threadId)
            } ?: run {
                val latency = System.currentTimeMillis() - startTime
                Log.w(TAG, "[$threadId] Total check timeout after ${latency}ms")
                NetworkCheckResult(
                    isConnected = false,
                    hasInternet = false,
                    isCaptivePortal = false,
                    latency = latency,
                    method = "timeout",
                    details = "检测超时(${TOTAL_CHECK_TIMEOUT}ms)"
                )
            }
        } finally {
            isChecking.set(false)
        }
    }
    
    private suspend fun performChecks(startTime: Long, threadId: Long): NetworkCheckResult {
        Log.d(TAG, "[$threadId] Has internet capability, starting HTTP check")
        
        val httpResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) {
            checkByHttp()
        } ?: PingResult(
            isSuccess = false,
            latency = SINGLE_CHECK_TIMEOUT,
            host = "HTTP",
            timestamp = System.currentTimeMillis(),
            errorMessage = "HTTP检测超时",
            method = "http"
        )
        
        Log.d(TAG, "[$threadId] HTTP check result: ${httpResult.isSuccess}, latency: ${httpResult.latency}ms")
        
        if (httpResult.isSuccess) {
            return NetworkCheckResult(
                isConnected = true,
                hasInternet = true,
                isCaptivePortal = false,
                latency = httpResult.latency,
                method = httpResult.method,
                details = httpResult.toString()
            )
        }
        
        Log.d(TAG, "[$threadId] HTTP check failed, starting ping check")
        
        val pingResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) {
            checkBySystemPing()
        } ?: PingResult(
            isSuccess = false,
            latency = SINGLE_CHECK_TIMEOUT,
            host = "PING",
            timestamp = System.currentTimeMillis(),
            errorMessage = "Ping检测超时",
            method = "system_ping"
        )
        
        Log.d(TAG, "[$threadId] Ping check result: ${pingResult.isSuccess}, latency: ${pingResult.latency}ms")
        
        if (pingResult.isSuccess) {
            return NetworkCheckResult(
                isConnected = true,
                hasInternet = true,
                isCaptivePortal = false,
                latency = pingResult.latency,
                method = pingResult.method,
                details = pingResult.toString()
            )
        }
        
        Log.d(TAG, "[$threadId] Ping check failed, starting DNS check")
        
        val dnsResult = withTimeoutOrNull(SINGLE_CHECK_TIMEOUT) {
            checkByDns()
        } ?: PingResult(
            isSuccess = false,
            latency = SINGLE_CHECK_TIMEOUT,
            host = "DNS",
            timestamp = System.currentTimeMillis(),
            errorMessage = "DNS检测超时",
            method = "dns"
        )
        
        Log.d(TAG, "[$threadId] DNS check result: ${dnsResult.isSuccess}, latency: ${dnsResult.latency}ms")
        
        if (dnsResult.isSuccess) {
            return NetworkCheckResult(
                isConnected = true,
                hasInternet = true,
                isCaptivePortal = false,
                latency = dnsResult.latency,
                method = dnsResult.method,
                details = dnsResult.toString()
            )
        }
        
        val totalLatency = System.currentTimeMillis() - startTime
        Log.d(TAG, "[$threadId] All checks failed, total latency: ${totalLatency}ms")
        
        return NetworkCheckResult(
            isConnected = false,
            hasInternet = false,
            isCaptivePortal = false,
            latency = totalLatency,
            method = "all_failed",
            details = "所有检测方式均失败: HTTP=${httpResult.errorMessage}, Ping=${pingResult.errorMessage}, DNS=${dnsResult.errorMessage}"
        )
    }
    
    private suspend fun checkByHttp(): PingResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val threadId = Thread.currentThread().id
        
        for ((index, url) in HTTP_CHECK_URLS.withIndex()) {
            Log.d(TAG, "[$threadId] HTTP check ${index + 1}/${HTTP_CHECK_URLS.size}: $url")
            
            try {
                val checkResult = performHttpCheck(url, startTime, threadId)
                if (checkResult.isSuccess) {
                    return@withContext checkResult
                }
            } catch (e: Exception) {
                Log.d(TAG, "[$threadId] HTTP check failed for $url: ${e.message}")
            }
        }
        
        PingResult(
            isSuccess = false,
            latency = System.currentTimeMillis() - startTime,
            host = "HTTP",
            timestamp = System.currentTimeMillis(),
            errorMessage = "所有HTTP检测失败",
            method = "http"
        )
    }
    
    private fun performHttpCheck(urlString: String, startTime: Long, threadId: Long): PingResult {
        var connection: HttpURLConnection? = null
        
        try {
            val url = URL(urlString)
            connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT
            connection.readTimeout = READ_TIMEOUT
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doInput = false
            
            val responseCode = connection.responseCode
            val latency = System.currentTimeMillis() - startTime
            
            Log.d(TAG, "[$threadId] HTTP $urlString -> $responseCode (${latency}ms)")
            
            val isSuccess = when {
                responseCode == 204 -> true
                responseCode == 200 -> urlString.contains("baidu") || urlString.contains("qq")
                responseCode in 300..399 -> true
                else -> false
            }
            
            return PingResult(
                isSuccess = isSuccess,
                latency = latency,
                host = urlString,
                timestamp = System.currentTimeMillis(),
                method = "http"
            )
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - startTime
            Log.d(TAG, "[$threadId] HTTP $urlString exception: ${e.message} (${latency}ms)")
            return PingResult(
                isSuccess = false,
                latency = latency,
                host = urlString,
                timestamp = System.currentTimeMillis(),
                errorMessage = e.message?.take(50),
                method = "http"
            )
        } finally {
            safeClose(connection)
        }
    }
    
    private suspend fun checkBySystemPing(): PingResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val threadId = Thread.currentThread().id
        
        for ((index, host) in CHECK_HOSTS.withIndex()) {
            Log.d(TAG, "[$threadId] Ping check ${index + 1}/${CHECK_HOSTS.size}: $host")
            
            try {
                val result = performSystemPing(host, startTime, threadId)
                if (result.isSuccess) {
                    return@withContext result
                }
            } catch (e: Exception) {
                Log.d(TAG, "[$threadId] System ping failed for $host: ${e.message}")
            }
        }
        
        PingResult(
            isSuccess = false,
            latency = System.currentTimeMillis() - startTime,
            host = "PING",
            timestamp = System.currentTimeMillis(),
            errorMessage = "所有Ping检测失败",
            method = "system_ping"
        )
    }
    
    private fun performSystemPing(host: String, startTime: Long, threadId: Long): PingResult {
        var process: Process? = null
        var reader: BufferedReader? = null
        
        try {
            val command = arrayOf("ping", "-c", "1", "-W", "2", host)
            process = Runtime.getRuntime().exec(command)
            
            reader = BufferedReader(InputStreamReader(process.inputStream))
            while (reader.readLine() != null) {
                // 只消费输出，不存储
            }
            
            val completed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.waitFor(PROCESS_TIMEOUT, TimeUnit.MILLISECONDS)
            } else {
                waitForProcessLegacy(process, PROCESS_TIMEOUT)
            }
            
            if (!completed) {
                Log.w(TAG, "[$threadId] Ping $host timeout, destroying process")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    process.destroyForcibly()
                } else {
                    process.destroy()
                }
                return PingResult(
                    isSuccess = false,
                    latency = System.currentTimeMillis() - startTime,
                    host = host,
                    timestamp = System.currentTimeMillis(),
                    errorMessage = "进程超时",
                    method = "system_ping"
                )
            }
            
            val exitCode = process.exitValue()
            val latency = System.currentTimeMillis() - startTime
            
            Log.d(TAG, "[$threadId] Ping $host -> exit=$exitCode (${latency}ms)")
            
            return PingResult(
                isSuccess = exitCode == 0,
                latency = latency,
                host = host,
                timestamp = System.currentTimeMillis(),
                errorMessage = if (exitCode == 0) null else "Exit code: $exitCode",
                method = "system_ping"
            )
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - startTime
            Log.d(TAG, "[$threadId] Ping $host exception: ${e.message} (${latency}ms)")
            return PingResult(
                isSuccess = false,
                latency = latency,
                host = host,
                timestamp = System.currentTimeMillis(),
                errorMessage = e.message?.take(50),
                method = "system_ping"
            )
        } finally {
            safeClose(reader)
            process?.destroy()
        }
    }
    
    private fun waitForProcessLegacy(process: Process, timeoutMs: Long): Boolean {
        val startTime = System.currentTimeMillis()
        while (System.currentTimeMillis() - startTime < timeoutMs) {
            try {
                process.exitValue()
                return true
            } catch (e: IllegalThreadStateException) {
                Thread.sleep(50)
            }
        }
        return false
    }
    
    private suspend fun checkByDns(): PingResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val threadId = Thread.currentThread().id
        
        val dnsServers = listOf("8.8.8.8", "114.114.114.114", "223.5.5.5")
        
        for (dns in dnsServers) {
            Log.d(TAG, "[$threadId] DNS check: $dns")
            
            try {
                val address = InetAddress.getByName(dns)
                val reachable = address.isReachable(TIMEOUT_MS)
                
                if (reachable) {
                    for (host in CHECK_HOSTS) {
                        try {
                            val hostAddress = InetAddress.getByName(host)
                            val latency = System.currentTimeMillis() - startTime
                            
                            Log.d(TAG, "[$threadId] DNS resolved $host -> ${hostAddress.hostAddress}")
                            
                            return@withContext PingResult(
                                isSuccess = true,
                                latency = latency,
                                host = "$host (${hostAddress.hostAddress})",
                                timestamp = System.currentTimeMillis(),
                                method = "dns"
                            )
                        } catch (e: Exception) {
                            Log.d(TAG, "[$threadId] DNS resolve failed for $host: ${e.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "[$threadId] DNS check failed for $dns: ${e.message}")
            }
        }
        
        PingResult(
            isSuccess = false,
            latency = System.currentTimeMillis() - startTime,
            host = "DNS",
            timestamp = System.currentTimeMillis(),
            errorMessage = "DNS检测失败",
            method = "dns"
        )
    }
    
    private fun safeClose(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing resource", e)
        }
    }
    
    private fun safeClose(connection: HttpURLConnection?) {
        try {
            connection?.disconnect()
        } catch (e: Exception) {
            Log.e(TAG, "Error disconnecting", e)
        }
    }
}
