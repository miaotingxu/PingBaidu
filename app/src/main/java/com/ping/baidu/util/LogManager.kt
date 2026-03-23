package com.ping.baidu.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Environment
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object LogManager {
    private const val TAG = "LogManager"
    private const val LOG_FOLDER_NAME = "baidulog"
    private const val MAX_FILE_SIZE = 3 * 1024 * 1024L
    private const val MAX_FOLDER_SIZE = 500 * 1024 * 1024L
    private const val DELETE_FILE_COUNT = 3
    private const val MAX_RETRY_COUNT = 3
    private const val MAX_QUEUE_SIZE = 1000
    private const val FLUSH_INTERVAL_MS = 500L
    
    private val logQueue = ConcurrentLinkedQueue<String>()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val isInitialized = AtomicBoolean(false)
    private val isProcessing = AtomicBoolean(false)
    
    @Volatile
    private var logFolder: File? = null
    @Volatile
    private var isUsingFallbackFolder = false
    
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private val fileDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
    
    @Volatile
    private var currentLogFile: File? = null
    
    private val failedLogCount = AtomicInteger(0)
    private val totalLogCount = AtomicInteger(0)
    private val successLogCount = AtomicInteger(0)
    
    fun init(context: Context) {
        if (!isInitialized.compareAndSet(false, true)) {
            Log.d(TAG, "LogManager already initialized")
            return
        }
        
        try {
            logFolder = getLogFolder(context)
            
            logFolder?.let { folder ->
                val created = folder.mkdirs()
                if (!created && !folder.exists()) {
                    Log.w(TAG, "Primary folder creation failed, trying fallback")
                    logFolder = getFallbackLogFolder(context)
                    isUsingFallbackFolder = true
                    logFolder?.mkdirs()
                }
                
                if (logFolder?.exists() == true) {
                    currentLogFile = getLatestLogFile(logFolder!!)
                    Log.d(TAG, "Log folder ready: ${logFolder?.absolutePath}, isFallback: $isUsingFallbackFolder")
                } else {
                    Log.e(TAG, "Failed to create any log folder")
                }
            }
            
            executor.scheduleWithFixedDelay({
                processLogQueue()
            }, FLUSH_INTERVAL_MS, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)
            
            Log.d(TAG, "LogManager initialized, folder: ${logFolder?.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize LogManager", e)
            isInitialized.set(false)
        }
    }
    
    private fun getLogFolder(context: Context): File {
        val hasStoragePermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        
        return if (hasStoragePermission) {
            val externalStorage = Environment.getExternalStorageDirectory()
            File(externalStorage, LOG_FOLDER_NAME)
        } else {
            Log.d(TAG, "No storage permission, using app-specific directory")
            isUsingFallbackFolder = true
            getFallbackLogFolder(context)
        }
    }
    
    private fun getFallbackLogFolder(context: Context): File {
        val externalFilesDir = context.getExternalFilesDir(null)
        return File(externalFilesDir, LOG_FOLDER_NAME)
    }
    
    private fun getLatestLogFile(folder: File): File {
        val files = folder.listFiles { file ->
            file.isFile && file.name.endsWith(".log")
        }?.sortedByDescending { it.lastModified() }
        
        val latestFile = files?.firstOrNull()
        
        if (latestFile != null && latestFile.length() < MAX_FILE_SIZE) {
            return latestFile
        }
        
        return createNewLogFile(folder)
    }
    
    private fun createNewLogFile(folder: File): File {
        val fileName = "ping_${fileDateFormat.format(Date())}.log"
        return File(folder, fileName)
    }
    
    fun log(message: String, isConnected: Boolean) {
        val timestamp = dateFormat.format(Date())
        val status = if (isConnected) "通" else "不通"
        val logEntry = "[$timestamp] 状态: $status | $message"
        
        if (logQueue.size >= MAX_QUEUE_SIZE) {
            Log.w(TAG, "Log queue full, dropping oldest entry")
            logQueue.poll()
        }
        
        logQueue.offer(logEntry)
    }
    
    fun forceFlush() {
        processLogQueue()
    }
    
    private fun processLogQueue() {
        if (!isInitialized.get() || logFolder == null) return
        if (!isProcessing.compareAndSet(false, true)) return
        
        try {
            if (logQueue.isEmpty()) return
            
            val folder = logFolder!!
            
            if (!folder.exists()) {
                val created = folder.mkdirs()
                if (!created) {
                    Log.e(TAG, "Failed to create log folder: ${folder.absolutePath}")
                    return
                }
                Log.d(TAG, "Log folder created: ${folder.absolutePath}")
            }
            
            var logFile = currentLogFile
            
            if (logFile == null || !logFile.exists()) {
                logFile = createNewLogFile(folder)
                val fileCreated = logFile.createNewFile()
                if (!fileCreated && !logFile.exists()) {
                    Log.e(TAG, "Failed to create log file: ${logFile.absolutePath}")
                    return
                }
                currentLogFile = logFile
                Log.d(TAG, "Log file created: ${logFile.absolutePath}")
            }
            
            if (logFile.length() >= MAX_FILE_SIZE) {
                checkAndCleanFolder()
                logFile = createNewLogFile(folder)
                val fileCreated = logFile.createNewFile()
                if (!fileCreated && !logFile.exists()) {
                    Log.e(TAG, "Failed to create new log file: ${logFile.absolutePath}")
                    return
                }
                currentLogFile = logFile
                Log.d(TAG, "New log file created: ${logFile.absolutePath}")
            }
            
            val entriesToWrite = mutableListOf<String>()
            var entry: String? = logQueue.poll()
            while (entry != null && entriesToWrite.size < 100) {
                entriesToWrite.add(entry)
                entry = logQueue.poll()
            }
            
            if (entriesToWrite.isEmpty()) return
            
            totalLogCount.addAndGet(entriesToWrite.size)
            
            var retryCount = 0
            var writeSuccess = false
            
            while (retryCount < MAX_RETRY_COUNT && !writeSuccess) {
                try {
                    PrintWriter(FileWriter(logFile, true)).use { writer ->
                        for (logEntry in entriesToWrite) {
                            writer.println(logEntry)
                        }
                    }
                    writeSuccess = true
                    successLogCount.addAndGet(entriesToWrite.size)
                } catch (e: Exception) {
                    retryCount++
                    Log.e(TAG, "Write attempt $retryCount failed: ${e.message}")
                    
                    if (retryCount < MAX_RETRY_COUNT) {
                        Thread.sleep(50)
                        
                        if (!logFile.exists()) {
                            logFile.createNewFile()
                        }
                    }
                }
            }
            
            if (!writeSuccess) {
                Log.e(TAG, "Failed to write ${entriesToWrite.size} log entries after $MAX_RETRY_COUNT attempts")
                failedLogCount.addAndGet(entriesToWrite.size)
                
                for (failedEntry in entriesToWrite) {
                    if (logQueue.size < MAX_QUEUE_SIZE) {
                        logQueue.offer(failedEntry)
                    }
                }
            }
            
        } catch (e: Exception) {
            Log.e(TAG, "Error processing log queue", e)
        } finally {
            isProcessing.set(false)
        }
    }
    
    private fun checkAndCleanFolder() {
        val folder = logFolder ?: return
        
        try {
            val files = folder.listFiles { file -> file.isFile && file.name.endsWith(".log") }
                ?: return
            
            val totalSize = files.sumOf { it.length() }
            
            if (totalSize > MAX_FOLDER_SIZE) {
                val sortedFiles = files.sortedBy { it.lastModified() }
                var deletedCount = 0
                
                for (file in sortedFiles) {
                    if (deletedCount >= DELETE_FILE_COUNT) break
                    
                    if (file.delete()) {
                        Log.d(TAG, "Deleted old log file: ${file.name}")
                        deletedCount++
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error cleaning log folder", e)
        }
    }
    
    fun getLogFolderSize(): Long {
        val folder = logFolder ?: return 0
        return folder.listFiles()?.sumOf { it.length() } ?: 0
    }
    
    fun getLogFileCount(): Int {
        val folder = logFolder ?: return 0
        return folder.listFiles { file -> file.isFile && file.name.endsWith(".log") }?.size ?: 0
    }
    
    fun shutdown() {
        try {
            Log.d(TAG, "LogManager shutdown started, queue size: ${logQueue.size}")
            
            for (i in 1..10) {
                if (logQueue.isEmpty()) break
                processLogQueue()
                Thread.sleep(50)
            }
            
            executor.shutdown()
            val terminated = executor.awaitTermination(2, TimeUnit.SECONDS)
            
            if (!terminated) {
                executor.shutdownNow()
            }
            
            Log.d(TAG, "LogManager shutdown - Total: $totalLogCount, Success: $successLogCount, Failed: $failedLogCount, Queue remaining: ${logQueue.size}")
            
            isInitialized.set(false)
        } catch (e: Exception) {
            Log.e(TAG, "Error shutting down LogManager", e)
        }
    }
    
    fun getStats(): LogStats {
        return LogStats(
            totalLogs = totalLogCount.get(),
            successLogs = successLogCount.get(),
            failedLogs = failedLogCount.get(),
            queueSize = logQueue.size,
            currentLogFile = currentLogFile?.absolutePath,
            logFolder = logFolder?.absolutePath,
            isUsingFallbackFolder = isUsingFallbackFolder
        )
    }
    
    data class LogStats(
        val totalLogs: Int,
        val successLogs: Int,
        val failedLogs: Int,
        val queueSize: Int,
        val currentLogFile: String?,
        val logFolder: String?,
        val isUsingFallbackFolder: Boolean
    )
}
