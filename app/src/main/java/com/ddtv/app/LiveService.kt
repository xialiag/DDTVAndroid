package com.ddtv.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.session.MediaSession
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.ddtv.app.core.AccountManager
import com.ddtv.app.core.DanmakuItem
import com.ddtv.app.core.LiveRecorder
import com.ddtv.app.core.Logger
import com.ddtv.app.core.RoomManager

/**
 * 前台服务：保证录制/监控在后台持续运行（mediaPlayback 类型）
 * 保活机制（参考 BBDown DownloadService）：
 *  - 持有 PARTIAL_WAKE_LOCK 防止 CPU 休眠（录制时息屏不断流）
 *  - 后台线程每 2s 刷新通知 + WakeLock 超时后重新获取
 *  - START_STICKY 被杀后重启；onTaskRemoved 从最近任务移除时重启
 * 开播/下播提醒 + 登录失效检测
 */
class LiveService : Service() {

    companion object {
        const val CHANNEL_ID = "ddtv_live"
        const val CHANNEL_REMIND = "ddtv_remind"
        const val NOTIFICATION_ID = 1001
        const val REMIND_BASE_ID = 2000
        private var running = false
        fun isRunning(): Boolean = running
    }

    private var checkThread: Thread? = null
    private var loginCheckThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 用户已主动退出时绝不再复活：START_STICKY 会让系统在进程被杀后重建服务，
        // 若不拦这里，会出现"已退出但仍有前台服务在跑"（无通知控制、耗电、无法关闭）。
        if (com.ddtv.app.core.KeepAlive.isExited(this)) {
            Logger.i("Service", "用户已退出，服务不再启动")
            // 由 startForegroundService 拉起时（BootReceiver/KeepAlive/onTaskRemoved），
            // Android 8+ 要求 5 秒内必须 startForeground，直接 stopSelf 不满足 → 系统必崩
            // （RemoteServiceException）。先补一次前台再退出。
            try { createChannel(); startForegroundCompat() } catch (_: Exception) {}
            stopSelf()
            return
        }
        // 核心单例幂等初始化：开机/保活冷启动路径没有 MainActivity，RoomManager 未 init
        // 会导致第一轮轮询读 prefs/outputDir 抛 UninitializedPropertyAccessException。
        try {
            RoomManager.init(this)
            com.ddtv.app.core.CoverCache.init(this)
            AccountManager.init(this)
        } catch (e: Exception) {
            Logger.e("Service", "核心初始化失败: ${e.message}")
        }
        running = true
        createChannel()
        RoomManager.addListener(serviceRoomListener)
        RoomManager.startPolling()
        // Android 14+: mediaPlayback 前台服务要求活跃 MediaSession，补一个空会话使其合规，
        // 否则熄屏后系统按"伪前台"暂停导致录制中断（用户反馈安卓15熄屏被停）
        try {
            mediaSession = MediaSession(applicationContext, "DDTV Live").apply { setActive(true) }
        } catch (e: Exception) { Logger.w("Service", "创建 MediaSession 失败: ${e.message}") }
        // 立即显示通知，避免 Android 12+ 未及时 startForeground 导致 ANR
        startForegroundCompat()

        // WakeLock:无条件持有,保证息屏后 CPU 持续运行——轮询(开播检测)、录制、弹幕都依赖它
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DDTV:LiveWakeLock")
            wakeLock?.setReferenceCounted(false)
            wakeLock?.acquire(60 * 60 * 1000L) // 1小时超时,由下方线程续期
            Logger.i("Service", "WakeLock 已获取")
        } catch (e: Exception) {
            Logger.w("Service", "获取 WakeLock 失败: ${e.message}")
        }

        initialized = true
        // 通知刷新 + WakeLock 续期线程
        checkThread = Thread({
            while (running) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                if (!running) break
                try {
                    // WakeLock 超时被释放则重新获取
                    if (wakeLock?.isHeld == false) wakeLock?.acquire(10 * 60 * 1000L)
                } catch (_: Exception) {}
                try {
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification())
                } catch (_: Exception) {}
            }
        }, "ServiceNotify").also { it.isDaemon = true; it.start() }

        // 周期性登录态校验（每 30 分钟，对应原版登录失效提醒）
        startLoginCheckLoop()
        Logger.i("Service", "LiveService 启动，轮询间隔 ${RoomManager.settings.pollInterval}s")
    }

    private fun startLoginCheckLoop() {
        loginCheckThread = Thread({
            while (running) {
                try { Thread.sleep(30 * 60 * 1000L) } catch (_: InterruptedException) { break }
                if (!running) break
                checkLoginStatus()
            }
        }, "LoginCheck").also { it.isDaemon = true; it.start() }
    }

    private val serviceRoomListener = object : RoomManager.Listener {
        override fun onRoomsChanged() {}
        override fun onRoomUpdate(roomId: Long) { updateNotification() }
        override fun onLiveStart(roomId: Long) {
            updateNotification()
            notifyLiveChange(roomId, true)
        }
        override fun onLiveEnd(roomId: Long) {
            updateNotification()
            notifyLiveChange(roomId, false)
        }
        override fun onDanmakuEvent(item: DanmakuItem) {}
        override fun onDanmakuStatus(roomId: Long, connected: Boolean, msg: String) {}
        override fun onLog(roomId: Long, level: String, msg: String) {}
        override fun onHeartbeatLog(msg: String) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        return START_STICKY // 被杀后尝试重启
    }

    /** 以 mediaPlayback 类型启动前台（带类型以配合 MediaSession，符合 Android 14+ FGS 类型校验） */
    private fun startForegroundCompat() {
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        } catch (e: Exception) {
            // Android 14+ 在开机/升级拉起时可能拒绝 mediaPlayback（compileSdk 33 下
            // 无法声明 specialUse 兜底）。至少留一条可诊断的日志，而不是只有系统异常
            Logger.e("Service", "前台服务启动失败: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户主动退出（finishAndRemoveTask 会走到这里）：尊重退出意图，不再重启
        if (com.ddtv.app.core.KeepAlive.isExited(this)) {
            Logger.i("Service", "用户已主动退出，不重启服务")
            stopSelf()
            super.onTaskRemoved(rootIntent)
            return
        }
        // 从最近任务移除时重启服务（录制/监控需要持续运行）
        // Android 12+ 后台启动前台服务会抛 ForegroundServiceStartNotAllowedException，try/catch 兜底
        Logger.i("Service", "应用被移除，重启服务保活")
        val restartIntent = Intent(applicationContext, LiveService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                applicationContext.startForegroundService(restartIntent)
            } else {
                applicationContext.startService(restartIntent)
            }
        } catch (e: Exception) {
            Logger.e("Service", "重启前台服务失败: ${e.message}")
            try {
                applicationContext.startService(restartIntent)
                Logger.i("Service", "回退使用 startService 重启服务")
            } catch (e2: Exception) {
                Logger.e("Service", "回退 startService 失败: ${e2.message}")
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    /** onCreate 是否完整执行过：提前 return 的实例（用户已退出分支）不走收尾 */
    @Volatile private var initialized = false

    override fun onDestroy() {
        // onCreate 中途 return 的实例（退出分支）没有监听器/线程/wakelock 可收，
        // 无条件 stopAll 会把其他路径维系中的录制打断
        if (!initialized) { super.onDestroy(); return }
        running = false
        // 服务被系统停止（非用户退出）时录制线程会失去保活、裸跑至 LMK；
        // 显式收尾：cancel + disconnect + 重置运行态（有产物的会落历史）
        try { com.ddtv.app.core.LiveRecorder.stopAll() } catch (_: Exception) {}
        checkThread?.interrupt()
        checkThread = null
        loginCheckThread?.interrupt()
        loginCheckThread = null
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        try { mediaSession?.release() } catch (_: Exception) {}
        mediaSession = null
        RoomManager.removeListener(serviceRoomListener)
        RoomManager.stopPolling()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID, "DDTV 直播录制", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "直播录制与开播检测"; setShowBadge(false) }
            nm.createNotificationChannel(channel)
            // 提醒频道：高优先级带声音（对应原版开播气泡提醒）
            val remind = NotificationChannel(
                CHANNEL_REMIND, "开播/下播提醒", NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "关注主播的开播与下播通知" }
            nm.createNotificationChannel(remind)
        }
    }

    /** 开播/下播提醒通知（开播时异步抓直播间封面，用大图样式展示，对应原版直播快照提醒） */
    private fun notifyLiveChange(roomId: Long, isLive: Boolean) {
        try {
            if (!RoomManager.settings.remindLive) return
            val card = RoomManager.getRoom(roomId) ?: return
            if (!card.remind) return
            val nm = getSystemService(NotificationManager::class.java)
            val intent = Intent(this, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                this, roomId.toInt(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (isLive) "${card.name} 开播了" else "${card.name} 下播了"
            val text = if (isLive) card.title.ifEmpty { "点击查看直播" } else "本次直播已结束"
            // 卡片式副标题：分区 · 人气（开播时给出直播间上下文，更像直播间卡片）
            val sub = buildString {
                if (card.areaName.isNotEmpty()) append(card.areaName)
                if (isLive && card.popularity > 0) { if (isNotEmpty()) append(" · "); append("人气 ").append(card.popularity) }
                if (isEmpty()) append(if (isLive) "正在直播" else "")
            }

            fun build(coverPath: String? = null): android.app.Notification {
                val b = NotificationCompat.Builder(this, CHANNEL_REMIND)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSubText(sub.ifEmpty { null })
                    .setSmallIcon(R.drawable.ic_stat_ddtv)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_EVENT)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                if (coverPath != null) {
                    try {
                        val bmp = android.graphics.BitmapFactory.decodeFile(coverPath)
                        if (bmp != null) {
                            b.setLargeIcon(bmp)
                            b.setStyle(NotificationCompat.BigPictureStyle().bigPicture(bmp)
                                .setBigContentTitle(title).setSummaryText(text))
                        }
                    } catch (_: Exception) {}
                }
                return b.build()
            }

            if (isLive) {
                // 开播快照：异步下载直播间封面后带图通知（封面拉取失败则退化为普通通知）
                val coverUrl = card.cover.ifEmpty { card.face }
                if (coverUrl.isNotEmpty()) {
                    val coverFile = java.io.File(cacheDir, "snapshot_$roomId.jpg")
                    Thread({
                        try {
                            val bytes = com.ddtv.app.core.Http.getBytes(coverUrl, referer = "https://live.bilibili.com/")
                            if (bytes.isNotEmpty()) coverFile.writeBytes(bytes)
                        } catch (_: Exception) {}
                        try { nm.notify(roomId.toInt(), build(if (coverFile.exists()) coverFile.absolutePath else null)) } catch (_: Exception) {}
                    }, "Snapshot-$roomId").apply { isDaemon = true; start() }
                } else {
                    nm.notify(roomId.toInt(), build())
                }
            } else {
                nm.notify(roomId.toInt(), build())
            }
            Logger.i("Service", "提醒: ${card.name} ${if (isLive) "开播" else "下播"}")
        } catch (e: Exception) {
            Logger.w("Service", "提醒通知失败: ${e.message}")
        }
    }

    /**
     * 登录失效检测（对应原版 LoginFailureEvent + SMTP 登录失效提醒）：
     * 由 startLoginCheckLoop 每 30 分钟调用
     */
    /** 清除"登录态已失效"通知（登录恢复或用户主动登出时） */
    private fun clearLoginInvalidNotice() {
        try {
            getSystemService(NotificationManager::class.java)?.cancel(REMIND_BASE_ID + 999)
            getSharedPreferences("ddtv_settings", MODE_PRIVATE)
                .edit().remove("login_invalid_notified_at").apply()
        } catch (_: Exception) {}
    }

    private fun checkLoginStatus() {
        try {
            // 未登录且本地无保存的登录 cookie：无需校验（不打扰未登录用户）。
            // 同时清掉可能残留在通知栏的"登录态已失效"提醒 —— 用户已主动登出/未登录，
            // 那条通知既不会再更新也不会自动消失，会一直挂着。
            if (!AccountManager.isLoggedIn() && !AccountManager.hasSavedCookie()) {
                clearLoginInvalidNotice()
                return
            }
            // 内存无账号但本地有 cookie（如启动时网络异常）：checkLoginValid 内会尝试恢复
            val prefs = getSharedPreferences("ddtv_settings", MODE_PRIVATE)
            if (!AccountManager.checkLoginValid()) {
                // 冷却 12 小时：否则每 30 分钟复查一次就弹一次，用户主动登出后会被反复打扰
                val last = prefs.getLong("login_invalid_notified_at", 0L)
                val now = System.currentTimeMillis()
                if (last != 0L && now - last < 12 * 3600 * 1000L) return
                prefs.edit().putLong("login_invalid_notified_at", now).apply()
                Logger.w("Service", "登录态校验失败，通知重新登录")
                val nm = getSystemService(NotificationManager::class.java)
                val intent = Intent(this, MainActivity::class.java)
                val pi = PendingIntent.getActivity(
                    this, 9001, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val n = NotificationCompat.Builder(this, CHANNEL_REMIND)
                    .setContentTitle("⚠ DDTV 登录态已失效")
                    .setContentText("账号登录可能已过期，请重新登录以继续发送弹幕/小心心挂机")
                    .setSmallIcon(R.drawable.ic_stat_ddtv)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build()
                nm.notify(REMIND_BASE_ID + 999, n)
            } else {
                // 登录恢复正常：清掉通知与冷却，下次真实失效时能立即提醒
                clearLoginInvalidNotice()
            }
        } catch (e: Exception) {
            Logger.w("Service", "登录态检测异常: ${e.message}")
        }
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val rooms = RoomManager.getRooms()
        val recording = rooms.count { it.recState == "recording" }
        val watching = rooms.size
        val title = if (recording > 0) "正在录制 $recording 个直播间" else "监控 $watching 个直播间"
        val liveCount = rooms.count { it.liveStatus == 1 || it.liveStatus == 2 }
        val text = if (recording > 0) {
            val recNames = rooms.filter { it.recState == "recording" }.take(3)
                .joinToString("、") { it.name }.let { if (it.length > 30) it.take(30) + "…" else it }
            "录制中: $recNames"
        } else "DDTV 后台运行中 · ${liveCount} 个直播间在线"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_ddtv)
            .setContentIntent(pi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Logger.w("Service", "更新通知失败: ${e.message}")
        }
    }
}
