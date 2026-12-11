package com.ddtv.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.ddtv.app.core.Logger

/**
 * 开机自启：手机重启后自动恢复直播监控前台服务，避免"重启后被系统清理、不再录制/监控"。
 * START_STICKY 的 LiveService 只在进程被杀时重启；覆盖不了设备重启，需要显式拉起。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        // ACTION_MY_PACKAGE_REPLACED：APK 升级后重新拉起。
        // 不开这个分支的话，升级后旧进程的前台服务可能继续跑（stopWithTask=false），
        // 用户以为已更新，实际仍是旧代码在录。
        val isUpgrade = action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!isUpgrade &&
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON") return
        // 设置里"开机自启"开关关闭时不拉起（直接读 prefs，冷启动时 RoomManager 尚未 init）
        val prefs = context.getSharedPreferences("ddtv_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("auto_start", true)) return
        // 用户主动退出过：不自动拉起（重启后仍尊重退出意图）
        if (com.ddtv.app.core.KeepAlive.isExited(context)) return
        try {
            Logger.init(context)  // 确保文件日志可用（进程冷启动）
            val i = Intent(context, LiveService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
            Logger.i("Boot", if (isUpgrade) "版本升级: 已重新拉起 LiveService" else "开机自启: 已拉起 LiveService")
        } catch (e: Exception) {
            // Android 12+ 后台启动 FGS 可能抛 ForegroundServiceStartNotAllowedException；
            // 部分 ROM 的 boot 广播被后台限制。此时至少注册 JobScheduler 兜底，
            // 避免"开机失败后再也不会拉起"（下次系统调度周期内仍会恢复）。
            try { Logger.e("Boot", "开机自启失败: ${e.message}") } catch (_: Exception) {}
            try { com.ddtv.app.core.KeepAlive.schedule(context) } catch (_: Exception) {}
        }
    }
}
