package com.ping.baidu

import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.ping.baidu.util.PermissionHelper
import com.ping.lib.MonitorConfig
import com.ping.lib.NetworkMonitor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvLogInfo: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var scrollView: ScrollView

    private var hasAutoStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initViews()
        checkAndRequestPermissions()
        setupListeners()
        startStatusUpdate()

        if (NetworkMonitor.isRunning()) {
            updateServiceStatus(true)
        } else if (!hasAutoStarted) {
            if (PermissionHelper.checkPermissions(this)) {
                hasAutoStarted = true
                startPingService()
            }
        }
    }

    private fun initViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvLogInfo = findViewById(R.id.tvLogInfo)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        scrollView = findViewById(R.id.scrollView)
    }

    private fun checkAndRequestPermissions() {
        if (!PermissionHelper.checkPermissions(this)) {
            PermissionHelper.requestPermissions(this)
        }
        if (!PermissionHelper.isIgnoringBatteryOptimizations(this)) {
            PermissionHelper.requestIgnoreBatteryOptimizations(this)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!PermissionHelper.canWriteExternalStorage(this)) {
                PermissionHelper.requestStorageManagerPermission(this)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val allGranted = PermissionHelper.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (!allGranted) {
            Toast.makeText(this, "部分权限未授予，应用功能可能受限", Toast.LENGTH_LONG).show()
        } else if (!hasAutoStarted) {
            hasAutoStarted = true
            startPingService()
        }
    }

    private fun setupListeners() {
        btnStart.setOnClickListener { startPingService() }
        btnStop.setOnClickListener { stopPingService() }
    }

    private fun startPingService() {
        if (!PermissionHelper.checkPermissions(this)) {
            PermissionHelper.requestPermissions(this)
            Toast.makeText(this, "请先授予必要权限", Toast.LENGTH_SHORT).show()
            return
        }
        NetworkMonitor.start(this, MonitorConfig(
            notificationTitle = "百度Ping服务",
            logFolderName = "baidulog"
        ))
        updateServiceStatus(true)
        Toast.makeText(this, "服务已启动", Toast.LENGTH_SHORT).show()
    }

    private fun stopPingService() {
        NetworkMonitor.stop(this)
        updateServiceStatus(false)
        Toast.makeText(this, "服务已停止", Toast.LENGTH_SHORT).show()
    }

    private fun updateServiceStatus(isRunning: Boolean) {
        if (isRunning) {
            tvStatus.text = "服务状态: 运行中"
            tvStatus.setTextColor(getColor(android.R.color.holo_green_dark))
            btnStart.isEnabled = false
            btnStop.isEnabled = true
        } else {
            tvStatus.text = "服务状态: 已停止"
            tvStatus.setTextColor(getColor(android.R.color.holo_red_dark))
            btnStart.isEnabled = true
            btnStop.isEnabled = false
        }
    }

    private fun startStatusUpdate() {
        lifecycleScope.launch {
            while (true) {
                updateServiceStatus(NetworkMonitor.isRunning())
                delay(2000)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateServiceStatus(NetworkMonitor.isRunning())
    }
}
