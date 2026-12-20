package com.musicsync.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
 * - 运行内嵌 HTTPS 服务端（NanoHTTPD）
 * - 持有 WifiLock 与 PartialWakeLock，保证锁屏后不中断、WiFi 不休眠
 */
class SyncForegroundService : Service() {

    private var server: MusicSyncServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    companion object {
        const val ACTION_START = "com.musicsync.app.START"
        const val ACTION_STOP = "com.musicsync.app.STOP"
        const val ACTION_TOGGLE_REVERSE = "com.musicsync.app.TOGGLE_REVERSE"

        const val EXTRA_DIR = "extra_dir"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_ALLOW_REVERSE = "extra_allow_reverse"

        private const val CHANNEL_ID = "music_sync_service"
        private const val NOTIFICATION_ID = 1001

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

        val ips = NetworkUtils.getLocalIpv4Addresses()
        val displayIp = ips.firstOrNull() ?: "手机局域网IP"
        val urlText = "https://$displayIp:$port  配对码: $code"

        val notification = buildNotification("服务运行中", urlText)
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

        try {
            val srv = MusicSyncServer(
                port = port,
                assets = applicationContext.assets,
                rootDirProvider = { File(currentDir) },
                pairingCode = code,
                allowReverseSyncProvider = { allowReverseSync },
                logger = { msg -> SyncLogStore.append(msg) }
            )
            srv.enableTls()
            srv.start(5000, false)
            server = srv
            isRunning = true
            SyncLogStore.append("HTTPS 服务已启动: https://$displayIp:$port | 配对码: $code | 目录: $dirPath")
        } catch (e: Exception) {
            SyncLogStore.append("启动 HTTPS 服务失败: ${e.message}")
            isRunning = false
            stopServerAndSelf()
            return
        }

        notifyStateChanged()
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
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_media_pause, "停止服务", stopPending)
            .build()
    }
}
