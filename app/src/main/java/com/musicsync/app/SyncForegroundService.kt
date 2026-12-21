package com.musicsync.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 前台同步服务：
 * - 运行内嵌 HTTPS 服务端（NanoHTTPD，45s 读超时适配大文件与弱 WiFi）
 * - 持有 WifiLock 与 PartialWakeLock，保证锁屏后不中断、WiFi 不休眠
 * - 监听网络切换，自动刷新局域网 IP 与常驻通知
 */
class SyncForegroundService : Service() {

    private var server: MusicSyncServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    companion object {
        const val ACTION_START = "com.musicsync.app.START"
        const val ACTION_STOP = "com.musicsync.app.STOP"
        const val ACTION_TOGGLE_REVERSE = "com.musicsync.app.TOGGLE_REVERSE"

        const val EXTRA_DIR = "extra_dir"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_ALLOW_REVERSE = "extra_allow_reverse"

        private const val CHANNEL_ID = "music_sync_service"
        private const val NOTIFICATION_ID = 1001
        private const val SOCKET_READ_TIMEOUT_MS = 45_000 // 45 秒，避免大文件传输短暂抖动断连

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var currentPort: Int = 8080
            private set

        @Volatile
        var currentDir: String = "/storage/emulated/0/Music"
            private set

        @Volatile
        var currentPairingCode: String = ""
            private set

        @Volatile
        var allowReverseSync: Boolean = false
            private set

        private val stateListeners = CopyOnWriteArraySet<() -> Unit>()

        fun addStateListener(listener: () -> Unit) {
            stateListeners.add(listener)
        }

        fun removeStateListener(listener: () -> Unit) {
            stateListeners.remove(listener)
        }

        private fun notifyStateChanged() {
            for (l in stateListeners) l()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServerAndSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_REVERSE -> {
                allowReverseSync = intent.getBooleanExtra(EXTRA_ALLOW_REVERSE, false)
                SyncLogStore.append("网页端反向删除/覆盖权限已${if (allowReverseSync) "开启" else "关闭"}")
                notifyStateChanged()
                return START_STICKY
            }
            ACTION_START -> {
                val dir = intent.getStringExtra(EXTRA_DIR)?.trim().orEmpty()
                    .ifEmpty { "/storage/emulated/0/Music" }
                val port = intent.getIntExtra(EXTRA_PORT, 8080)
                val allowReverse = intent.getBooleanExtra(EXTRA_ALLOW_REVERSE, false)
                startServer(dir, port, allowReverse)
            }
        }
        return START_STICKY
    }

    private fun startServer(dirPath: String, port: Int, allowReverse: Boolean) {
        stopServerOnly()

        createNotificationChannel()
        val code = "%06d".format(SecureRandom().nextInt(1_000_000))
        currentDir = dirPath
        currentPort = port
        currentPairingCode = code
        allowReverseSync = allowReverse

        val notification = buildNotification("服务运行中", formatNotificationContent())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireLocks()
        registerNetworkWatcher()

        try {
            val srv = MusicSyncServer(
                port = port,
                assets = applicationContext.assets,
                rootDirProvider = { File(currentDir) },
                initialPairingCode = code,
                allowReverseSyncProvider = { allowReverseSync },
                onPairingCodeRotated = { newCode ->
                    currentPairingCode = newCode
                    refreshNotification()
                    notifyStateChanged()
                },
                logger = { msg -> SyncLogStore.append(msg) }
            )
            srv.enableTls()
            srv.start(SOCKET_READ_TIMEOUT_MS, false)
            server = srv
            isRunning = true
            val displayIp = NetworkUtils.getLocalIpv4Addresses().firstOrNull() ?: "手机局域网IP"
            SyncLogStore.append("HTTPS 服务已启动: https://$displayIp:$port | 配对码: $code | 目录: $dirPath")
        } catch (e: Exception) {
            SyncLogStore.append("启动 HTTPS 服务失败: ${e.message}")
            isRunning = false
            stopServerAndSelf()
            return
        }

        notifyStateChanged()
    }

    private fun formatNotificationContent(): String {
        val displayIp = NetworkUtils.getLocalIpv4Addresses().firstOrNull() ?: "未连接WiFi"
        return "https://$displayIp:$currentPort  配对码: $currentPairingCode"
    }

    private fun refreshNotification() {
        if (!isRunning) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification("服务运行中", formatNotificationContent()))
        } catch (_: Exception) {
        }
    }

    private fun registerNetworkWatcher() {
        unregisterNetworkWatcher()
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkChanged()
                }

                override fun onLost(network: Network) {
                    onNetworkChanged()
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    onNetworkChanged()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun onNetworkChanged() {
        if (!isRunning) return
        refreshNotification()
        notifyStateChanged()
    }

    private fun unregisterNetworkWatcher() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MusicSync::WakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(wifiMode, "MusicSync::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            SyncLogStore.append("申请休眠锁异常: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun stopServerOnly() {
        unregisterNetworkWatcher()
        try {
            server?.stop()
        } catch (_: Exception) {
        }
        server = null
        isRunning = false
        releaseLocks()
    }

    private fun stopServerAndSelf() {
        val wasRunning = isRunning
        stopServerOnly()
        currentPairingCode = ""
        if (wasRunning) {
            SyncLogStore.append("HTTPS 服务已停止")
        }
        notifyStateChanged()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopServerOnly()
        notifyStateChanged()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "音乐同步服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持局域网 HTTPS 音乐同步服务在锁屏后持续运行"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, content: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, SyncForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_media_pause, "停止服务", stopPending)
            .build()
    }
}
