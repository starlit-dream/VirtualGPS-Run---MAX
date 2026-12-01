package com.virtualrun.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.virtualrun.app.MainActivity
import com.virtualrun.app.R

/**
 * Xposed 注入模式下的轻量前台保活服务。
 *
 * 不依赖「模拟位置信息应用」权限，也不走系统 Mock Location，仅通过低优先级前台通知
 * 与部分唤醒锁防止本应用退后台后被系统墓碑冻结，保证 [com.virtualrun.app.xposedcfg.ConfigProvider]
 * 持续可读且 UI 进度同步不被中断。
 */
class XposedKeepAliveService : Service() {

    companion object {
        private const val TAG = "XposedKeepAlive"
        private const val CHANNEL_ID = "xposed_keep_alive_channel"
        private const val NOTIFICATION_ID = 1003
        private const val WAKELOCK_TIMEOUT_MS = 10 * 60 * 60 * 1000L

        const val ACTION_START = "com.virtualrun.action.XPOSED_KEEP_ALIVE_START"
        const val ACTION_STOP = "com.virtualrun.action.XPOSED_KEEP_ALIVE_STOP"

        fun start(context: Context) {
            val intent = Intent(context, XposedKeepAliveService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "start keep-alive service failed: ${t.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, XposedKeepAliveService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "stop keep-alive service failed: ${t.message}")
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            releaseWakeLock()
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        startForeground(NOTIFICATION_ID, buildNotification())
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:xposed-keep-alive",
            ).apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "acquire wakelock failed: ${t.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Xposed 注入后台保活",
                NotificationManager.IMPORTANCE_LOW,
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("虚拟跑步 · Xposed 注入运行中")
            .setContentText("保持后台配置通道在线，点击返回地图")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
