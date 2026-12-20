package com.musicsync.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

/**
 * 手机端主界面：
 * 1) 目录选择
 * 2) 启动/停止服务 + 端口输入
 * 3) 局域网 HTTPS 地址 + 6 位随机配对码 + 复制按钮
 * 4) 最近 200 条运行日志
 */
class MainActivity : AppCompatActivity() {

    private lateinit var etDir: EditText
    private lateinit var etPort: EditText
    private lateinit var btnToggle: Button
    private lateinit var btnPermission: Button
    private lateinit var cbAllowReverse: CheckBox
    private lateinit var tvAccessInfo: TextView
    private lateinit var btnCopy: Button
    private lateinit var svLog: ScrollView
    private lateinit var tvLog: TextView

    private val legacyPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.all { it }
        if (granted) {
            SyncLogStore.append("已获得存储读写权限")
        } else {
            SyncLogStore.append("存储权限被拒绝，无法扫描或读取音乐目录")
        }
        refreshUi()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            SyncLogStore.append("通知权限未授予，锁屏后可能无法看到前台服务通知")
        }
    }

    private val logListener: () -> Unit = {
        runOnUiThread {
            tvLog.text = SyncLogStore.snapshot()
            svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private val stateListener: () -> Unit = {
        runOnUiThread { refreshUi() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etDir = findViewById(R.id.etDir)
        etPort = findViewById(R.id.etPort)
        btnToggle = findViewById(R.id.btnToggle)
        btnPermission = findViewById(R.id.btnPermission)
        cbAllowReverse = findViewById(R.id.cbAllowReverse)
        tvAccessInfo = findViewById(R.id.tvAccessInfo)
        btnCopy = findViewById(R.id.btnCopy)
        svLog = findViewById(R.id.svLog)
        tvLog = findViewById(R.id.tvLog)

        if (SyncForegroundService.isRunning) {
            etDir.setText(SyncForegroundService.currentDir)
            etPort.setText(SyncForegroundService.currentPort.toString())
            cbAllowReverse.isChecked = SyncForegroundService.allowReverseSync
        }

        btnToggle.setOnClickListener {
            if (SyncForegroundService.isRunning) {
                stopSyncService()
            } else {
                startSyncServiceWithChecks()
            }
        }

        btnPermission.setOnClickListener {
            requestStoragePermission(forcePrompt = true)
        }

        cbAllowReverse.setOnCheckedChangeListener { _, isChecked ->
            if (SyncForegroundService.isRunning) {
                val intent = Intent(this, SyncForegroundService::class.java).apply {
                    action = SyncForegroundService.ACTION_TOGGLE_REVERSE
                    putExtra(SyncForegroundService.EXTRA_ALLOW_REVERSE, isChecked)
                }
                startService(intent)
            }
        }

        btnCopy.setOnClickListener {
            val text = tvAccessInfo.text?.toString().orEmpty()
            if (text.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MusicSync", text))
                Toast.makeText(this, "已复制访问地址与配对码", Toast.LENGTH_SHORT).show()
            }
        }

        // 启动时检查存储权限与通知权限
        checkNotificationPermission()
        if (!hasStoragePermission()) {
            requestStoragePermission(forcePrompt = false)
        }
    }

    override fun onStart() {
        super.onStart()
        SyncLogStore.addListener(logListener)
        SyncForegroundService.addStateListener(stateListener)
        tvLog.text = SyncLogStore.snapshot()
        svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        refreshUi()
    }

    override fun onStop() {
        SyncLogStore.removeListener(logListener)
        SyncForegroundService.removeStateListener(stateListener)
        super.onStop()
    }

    private fun startSyncServiceWithChecks() {
        if (!hasStoragePermission()) {
            SyncLogStore.append("缺少文件访问权限，请先授权后再启动服务")
            Toast.makeText(this, "请先授予所有文件访问权限", Toast.LENGTH_SHORT).show()
            requestStoragePermission(forcePrompt = true)
            return
        }

        val dirText = etDir.text.toString().trim().ifEmpty { "/storage/emulated/0/Music" }
        val dirFile = File(dirText)
        if (!dirFile.exists() || !dirFile.isDirectory) {
            SyncLogStore.append("目录不存在或不是文件夹: $dirText")
            Toast.makeText(this, "目录不存在: $dirText", Toast.LENGTH_SHORT).show()
            return
        }

        val port = etPort.text.toString().trim().toIntOrNull()
        if (port == null || port !in 1024..65535) {
            Toast.makeText(this, "请输入 1024~65535 之间的端口", Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(this, SyncForegroundService::class.java).apply {
            action = SyncForegroundService.ACTION_START
            putExtra(SyncForegroundService.EXTRA_DIR, dirText)
            putExtra(SyncForegroundService.EXTRA_PORT, port)
            putExtra(SyncForegroundService.EXTRA_ALLOW_REVERSE, cbAllowReverse.isChecked)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopSyncService() {
        val intent = Intent(this, SyncForegroundService::class.java).apply {
            action = SyncForegroundService.ACTION_STOP
        }
        startService(intent)
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val readOk = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val writeOk = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            readOk && writeOk
        }
    }

    private fun requestStoragePermission(forcePrompt: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager() || forcePrompt) {
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        } else {
            legacyPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    private fun checkNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun refreshUi() {
        val running = SyncForegroundService.isRunning
        btnToggle.text = if (running) "停止服务" else "启动服务"
        etDir.isEnabled = !running
        etPort.isEnabled = !running
        btnPermission.text = if (hasStoragePermission()) "已授权" else "去授权"

        if (running) {
            val ips = NetworkUtils.getLocalIpv4Addresses()
            val port = SyncForegroundService.currentPort
            val code = SyncForegroundService.currentPairingCode
            val urls = if (ips.isEmpty()) {
                "未检测到局域网 IPv4（请确认已连接 WiFi）"
            } else {
                ips.joinToString("\n") { "https://$it:$port" }
            }
            tvAccessInfo.text = "$urls\n配对码: $code"
            btnCopy.isEnabled = ips.isNotEmpty()
        } else {
            tvAccessInfo.text = "服务未启动"
            btnCopy.isEnabled = false
        }
    }
}
