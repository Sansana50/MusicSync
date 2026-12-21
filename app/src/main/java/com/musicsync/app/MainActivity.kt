package com.musicsync.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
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
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import java.io.File

/**
 * 手机端主界面：
 * 1) 顶部品牌栏与实时运行状态徽章
 * 2) 目录选择（支持记住上次配置）+ 端口 + 启停控制 + 权限与电池优化引导
 * 3) 电脑连接卡片（局域网 HTTPS 地址 + 大号 6 位随机配对码 + 独立复制按钮）
 * 4) 深色终端风运行日志（最近 200 条，支持一键清空）
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvStatusBadge: TextView
    private lateinit var etDir: EditText
    private lateinit var etPort: EditText
    private lateinit var btnToggle: Button
    private lateinit var btnPermission: Button
    private lateinit var btnBatteryOpt: Button
    private lateinit var cbAllowReverse: CheckBox
    private lateinit var tvAccessUrl: TextView
    private lateinit var tvPairingCode: TextView
    private lateinit var btnCopyUrl: Button
    private lateinit var btnCopyCode: Button
    private lateinit var btnClearLog: TextView
    private lateinit var svLog: ScrollView
    private lateinit var tvLog: TextView

    companion object {
        private const val PREFS_NAME = "musicsync_prefs"
        private const val KEY_DIR = "last_dir"
        private const val KEY_PORT = "last_port"
        private const val KEY_ALLOW_REVERSE = "allow_reverse"
    }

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
            val content = SyncLogStore.snapshot()
            tvLog.text = content.ifEmpty { "等待启动服务..." }
            svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private val stateListener: () -> Unit = {
        runOnUiThread { refreshUi() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 自动跟随系统深色 / 浅色模式
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        etDir = findViewById(R.id.etDir)
        etPort = findViewById(R.id.etPort)
        btnToggle = findViewById(R.id.btnToggle)
        btnPermission = findViewById(R.id.btnPermission)
        btnBatteryOpt = findViewById(R.id.btnBatteryOpt)
        cbAllowReverse = findViewById(R.id.cbAllowReverse)
        tvAccessUrl = findViewById(R.id.tvAccessUrl)
        tvPairingCode = findViewById(R.id.tvPairingCode)
        btnCopyUrl = findViewById(R.id.btnCopyUrl)
        btnCopyCode = findViewById(R.id.btnCopyCode)
        btnClearLog = findViewById(R.id.btnClearLog)
        svLog = findViewById(R.id.svLog)
        tvLog = findViewById(R.id.tvLog)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (SyncForegroundService.isRunning) {
            etDir.setText(SyncForegroundService.currentDir)
            etPort.setText(SyncForegroundService.currentPort.toString())
            cbAllowReverse.isChecked = SyncForegroundService.allowReverseSync
        } else {
            etDir.setText(prefs.getString(KEY_DIR, "/storage/emulated/0/Music"))
            etPort.setText(prefs.getInt(KEY_PORT, 8080).toString())
            cbAllowReverse.isChecked = prefs.getBoolean(KEY_ALLOW_REVERSE, false)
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

        btnBatteryOpt.setOnClickListener {
            requestIgnoreBatteryOptimization()
        }

        cbAllowReverse.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(KEY_ALLOW_REVERSE, isChecked).apply()
            if (SyncForegroundService.isRunning) {
                val intent = Intent(this, SyncForegroundService::class.java).apply {
                    action = SyncForegroundService.ACTION_TOGGLE_REVERSE
                    putExtra(SyncForegroundService.EXTRA_ALLOW_REVERSE, isChecked)
                }
                startService(intent)
            }
        }

        btnCopyUrl.setOnClickListener {
            val ips = NetworkUtils.getLocalIpv4Addresses()
            if (ips.isNotEmpty() && SyncForegroundService.isRunning) {
                val url = "https://${ips.first()}:${SyncForegroundService.currentPort}"
                copyToClipboard("MusicSync URL", url)
                Toast.makeText(this, "已复制网址: $url", Toast.LENGTH_SHORT).show()
            }
        }

        btnCopyCode.setOnClickListener {
            val code = SyncForegroundService.currentPairingCode
            if (code.isNotEmpty() && SyncForegroundService.isRunning) {
                copyToClipboard("MusicSync Code", code)
                Toast.makeText(this, "已复制配对码: $code", Toast.LENGTH_SHORT).show()
            }
        }

        btnClearLog.setOnClickListener {
            SyncLogStore.clear()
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
        val content = SyncLogStore.snapshot()
        tvLog.text = content.ifEmpty { "等待启动服务..." }
        svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
        refreshUi()
    }

    override fun onStop() {
        SyncLogStore.removeListener(logListener)
        SyncForegroundService.removeStateListener(stateListener)
        super.onStop()
    }

    private fun copyToClipboard(label: String, content: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, content))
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

        // 记住上次有效配置
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_DIR, dirText)
            .putInt(KEY_PORT, port)
            .putBoolean(KEY_ALLOW_REVERSE, cbAllowReverse.isChecked)
            .apply()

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

    private fun isBatteryOptIgnored(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        if (isBatteryOptIgnored()) {
            Toast.makeText(this, "已在电池优化白名单中", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "请手动在系统电池设置中允许后台运行", Toast.LENGTH_SHORT).show()
            }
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
        etDir.isEnabled = !running
        etPort.isEnabled = !running

        if (running) {
            tvStatusBadge.text = "● 运行中"
            tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_running)
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            btnToggle.text = "停止服务"
            btnToggle.setBackgroundResource(R.drawable.bg_btn_danger)
        } else {
            tvStatusBadge.text = "● 未启动"
            tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_stopped)
            tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            btnToggle.text = "启动同步服务"
            btnToggle.setBackgroundResource(R.drawable.bg_btn_primary)
        }

        val permOk = hasStoragePermission()
        btnPermission.text = if (permOk) "✓ 文件权限已授权" else "! 授予文件权限"
        btnPermission.setTextColor(
            ContextCompat.getColor(this, if (permOk) R.color.status_ok else R.color.status_warn)
        )

        val batOk = isBatteryOptIgnored()
        btnBatteryOpt.text = if (batOk) "✓ 电池优化已放行" else "电池优化白名单"
        btnBatteryOpt.setTextColor(
            ContextCompat.getColor(this, if (batOk) R.color.status_ok else R.color.text_primary)
        )

        if (running) {
            val ips = NetworkUtils.getLocalIpv4Addresses()
            val port = SyncForegroundService.currentPort
            val code = SyncForegroundService.currentPairingCode
            tvAccessUrl.text = if (ips.isEmpty()) {
                "未检测到局域网 IPv4（请确认已连 WiFi）"
            } else {
                ips.joinToString("\n") { "https://$it:$port" }
            }
            tvPairingCode.text = code.ifEmpty { "------" }
            btnCopyUrl.isEnabled = ips.isNotEmpty()
            btnCopyCode.isEnabled = code.isNotEmpty()
        } else {
            tvAccessUrl.text = "点击上方「启动同步服务」生成地址"
            tvPairingCode.text = "------"
            btnCopyUrl.isEnabled = false
            btnCopyCode.isEnabled = false
        }
    }
}
