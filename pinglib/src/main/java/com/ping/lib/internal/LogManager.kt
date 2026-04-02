package com.ping.lib.internal

import android.content.Context
import android.util.Log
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

internal object LogManager {
    private const val TAG = "PingLibLog"
    private const val MAX_FILE_SIZE = 3 * 1024 * 1024L
    private const val MAX_FOLDER_SIZE = 500 * 1024 * 1024L
    private const val MAX_QUEUE_SIZE = 1000
    private const val FLUSH_INTERVAL_MS = 500L

    private val logQueue = ConcurrentLinkedQueue<String>()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val isInitialized = AtomicBoolean(false)
    private val isProcessing = AtomicBoolean(false)
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private val fileDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())

    @Volatile private var logFolder: File? = null
    @Volatile private var currentLogFile: File? = null

    fun init(context: Context, folderName: String) {
        if (!isInitialized.compareAndSet(false, true)) return
        try {
            logFolder = File(context.getExternalFilesDir(null), folderName).also { it.mkdirs() }
            currentLogFile = getLatestLogFile(logFolder!!)
            executor.scheduleWithFixedDelay({ processQueue() }, FLUSH_INTERVAL_MS, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.e(TAG, "Init failed", e); isInitialized.set(false)
        }
    }

    fun log(message: String, isConnected: Boolean) {
        val entry = "[${dateFormat.format(Date())}] 状态: ${if (isConnected) "通" else "不通"} | $message"
        if (logQueue.size >= MAX_QUEUE_SIZE) logQueue.poll()
        logQueue.offer(entry)
    }

    fun forceFlush() = processQueue()

    fun shutdown() {
        try {
            repeat(10) { if (logQueue.isEmpty()) return@repeat; processQueue(); Thread.sleep(50) }
            executor.shutdown(); executor.awaitTermination(2, TimeUnit.SECONDS)
            isInitialized.set(false)
        } catch (e: Exception) { Log.e(TAG, "Shutdown error", e) }
    }

    fun getLogFolderSize(): Long = logFolder?.listFiles()?.sumOf { it.length() } ?: 0
    fun getLogFileCount(): Int = logFolder?.listFiles { f -> f.name.endsWith(".log") }?.size ?: 0

    private fun getLatestLogFile(folder: File): File {
        val latest = folder.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() }?.firstOrNull()
        return if (latest != null && latest.length() < MAX_FILE_SIZE) latest else File(folder, "ping_${fileDateFormat.format(Date())}.log")
    }

    private fun processQueue() {
        if (!isInitialized.get() || logFolder == null) return
        if (!isProcessing.compareAndSet(false, true)) return
        try {
            if (logQueue.isEmpty()) return
            val folder = logFolder!!
            if (!folder.exists()) folder.mkdirs()
            var file = currentLogFile
            if (file == null || !file.exists()) { file = File(folder, "ping_${fileDateFormat.format(Date())}.log"); file.createNewFile(); currentLogFile = file }
            if (file.length() >= MAX_FILE_SIZE) { cleanFolder(); file = File(folder, "ping_${fileDateFormat.format(Date())}.log"); file.createNewFile(); currentLogFile = file }
            val entries = mutableListOf<String>()
            var e = logQueue.poll(); while (e != null && entries.size < 100) { entries.add(e); e = logQueue.poll() }
            if (entries.isEmpty()) return
            PrintWriter(FileWriter(file, true)).use { w -> entries.forEach { w.println(it) } }
        } catch (e: Exception) { Log.e(TAG, "Process error", e) } finally { isProcessing.set(false) }
    }

    private fun cleanFolder() {
        val files = logFolder?.listFiles { f -> f.isFile && f.name.endsWith(".log") } ?: return
        if (files.sumOf { it.length() } > MAX_FOLDER_SIZE) {
            files.sortedBy { it.lastModified() }.take(3).forEach { it.delete() }
        }
    }
}
