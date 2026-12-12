package com.ddtv.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.core.app.ActivityCompat
import com.ddtv.app.core.BiliLiveApi
import com.ddtv.app.core.FFmpegRepair
import com.ddtv.app.core.Http
import com.ddtv.app.core.LiveRecorder
import com.ddtv.app.core.Logger
import com.ddtv.app.core.RoomManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * JS ↔ Kotlin 桥接。UI 全部在 WebView 中（VSCode 风格），业务逻辑在本类 + core 包。
 */
class DDTVBridge(private val context: Context, private val webView: WebView) {

    /**
     * 录制文件路径归属校验：只允许操作录制目录内的文件。
     * 桥方法接收的 path 来自 JS，必须视为不可信输入——否则 delete/rename 可作用于
     * shared_prefs 下的 xml 等任意文件（篡改 prefs 即可改全部配置）。
     */
    private fun isRecordPath(path: String): Boolean {
        return try {
            val root = RoomManager.outputDir.canonicalPath
            val f = File(path).canonicalFile
            f.path == root || f.path.startsWith(root + File.separator)
        } catch (_: Exception) { false }
    }

    /**
     * 日志文件路径归属校验：只允许操作 logs 目录下的 ddtv_*.log / crash_*.txt。
     * 与 isRecordPath 同族——桥方法接收的 path 来自 JS，必须视为不可信输入，
     * 否则会把 shared_prefs 等敏感文件交给系统分享面板外发。
     */
    private fun isLogPath(path: String): Boolean {
        return try {
            val dir = Logger.logDir() ?: return false
            val f = File(path).canonicalFile
            val root = dir.canonicalPath
            if (!f.path.startsWith(root + File.separator)) return false
            // 必须覆盖三类实际产物：
            //   ddtv_YYYYMMDD.log        每日滚动日志（Logger 写）
            //   ddtv_log_YYYYMMDD_HHmmss.txt  设置页「保存日志」导出
            //   crash_*.txt              崩溃日志
            f.name.matches(Regex("(ddtv_[0-9]+\\.log|ddtv_log_[0-9_]+\\.txt|crash_.+\\.txt)"))
        } catch (_: Exception) { false }
    }

    /**
     * 统一错误 JSON：异常 message 可能含引号/反斜杠/换行/U+2028，手工模板会产出非法 JSON，
     * 前端 JSON.parse 抛异常后整个功能静默失败（如历史页被清空）。
     */
    private fun err(e: Throwable?, fallback: String = "操作失败"): String =
        JSONObject().apply { put("code", -1); put("msg", e?.message ?: fallback) }.toString()

    /** 带业务前缀的错误 JSON（如"生成字幕失败: xxx"），同样经 JSONObject 序列化 */
    private fun errWith(e: Throwable?, prefix: String): String =
        JSONObject().apply { put("code", -1); put("msg", "$prefix: ${e?.message ?: "未知错误"}") }.toString()

    // 本实例注册的单槽 listener 引用：release() 判等清空，
    // 防止把新实例（重建后）刚注册的 listener 误抹
    private var myRepairListener: (() -> Unit)? = null
    private var myToastListener: ((String, String) -> Unit)? = null
    private var myListenListener: ((Long, Boolean, String) -> Unit)? = null
    init {
        // 修复任务状态变化 → 推 JS 任务列表
        myRepairListener = { pushRepairTasks() }
        com.ddtv.app.core.RepairTaskManager.listener = myRepairListener
        // 原生侧 toast → JS（用户可见的失败反馈，避免只剩日志）
        myToastListener = { msg, level ->
            pushToJs(JSONObject().apply { put("type", "toast"); put("msg", msg); put("level", level) })
        }
        com.ddtv.app.core.RoomManager.toastListener = myToastListener
        // 在线听直播状态变化 → 推 JS 更新按钮/提示(进程内播放器,不依赖 Service)
        com.ddtv.app.core.ListenPlayer.init(context)
        myListenListener = { roomId, p, label ->
            val card = com.ddtv.app.core.RoomManager.getRoom(roomId)
            pushToJs(JSONObject().apply {
                put("type", "listen_status")
                // active 以当前实际收听状态为准（停止/下播后为 false，前端据此隐藏控制器）
                put("active", com.ddtv.app.core.ListenPlayer.activeRoom() == roomId)
                put("playing", p)
                put("roomId", roomId)
                put("name", card?.name ?: "房间 $roomId")
                put("label", label)
            }.toString())
        }
        com.ddtv.app.core.ListenPlayer.listener = myListenListener
        applyScreenOn(RoomManager.settings.keepScreenOn)
        startMainWatchdog()
        startJsProbe()
    }

    // ============ JS 心跳探针(前端卡死检测与自愈) ============
    // WebView 的 JS 线程/渲染卡死时主线程可能仍正常(推送照常入队但不执行),
    // 用 evaluateJavascript 探针确认 JS 是否响应:45s 无响应 → reload 自愈
    // (前端 init() 会从 bridge 重拉全量状态;视图/弹幕房间由 localStorage 恢复)
    @Volatile private var lastJsAck = System.currentTimeMillis()
    @Volatile private var jsReloadCount = 0
    @Volatile private var lastJsReload = 0L

    /** App 是否前台可见（MainActivity onStart/onStop 同步）。后台时国产 ROM 会冻结
     *  WebView 的 JS 执行,探针必然无响应——此时不判"无响应"也不 reload(无效且刷屏)。 */
    @Volatile private var appVisible = true

    /** 回到前台：重置探针基准,给 JS 一个 grace 期,避免后台冻结造成的滞后被立即误判 */
    fun onAppVisible() {
        lastJsAck = System.currentTimeMillis()
        appVisible = true
    }

    fun onAppHidden() {
        appVisible = false
    }

    private fun startJsProbe() {
        jsProbeThread = Thread({
            while (!released) {
                try { Thread.sleep(15000) } catch (_: InterruptedException) { break }
                try {
                    webView.post {
                        // 回调执行 = JS 线程确实响应(主线程 post 执行不代表 JS 活着)
                        webView.evaluateJavascript("window.__jsPing=(window.__jsPing||0)+1") {
                            lastJsAck = System.currentTimeMillis()
                        }
                    }
                } catch (_: Exception) {}
            }
        }, "JsProbe").apply { isDaemon = true; start() }
    }

    private fun checkJsHealth() {
        if (!appVisible) return  // 后台冻结场景:不判无响应、不 reload(见 onAppHidden 注释)
        val now = System.currentTimeMillis()
        val stall = now - lastJsAck
        if (stall <= 45000) return
        // 已 reload 过 2 次仍无响应:停止自动 reload(防循环),仅保持降载
        if (jsReloadCount >= 2 || now - lastJsReload < 90000) {
            if (jsReloadCount >= 2 && now - lastJsReload > 600000) {
                // 10 分钟后再给一次机会(可能已恢复又再次卡死)
                jsReloadCount = 0
            }
            return
        }
        jsReloadCount++
        lastJsReload = now
        Logger.w("Bridge", "前端 JS ${stall / 1000}s 无响应,第 $jsReloadCount 次 reload 自愈")
        try {
            webView.post { webView.reload() }
        } catch (_: Exception) {}
    }

    // ============ 屏幕常亮(设置项) ============

    fun reapplyKeepScreenOn() = applyScreenOn(RoomManager.settings.keepScreenOn)

    private fun applyScreenOn(on: Boolean) {
        try {
            mainHandler.post {
                val activity = context as? android.app.Activity ?: return@post
                if (on) activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (_: Exception) {}
    }

    // ============ 主线程健康看门狗(ANR 自愈) ============
    // 背景:大直播间弹幕 + 多路录制时,高频 pushToJs(evaluateJavascript)会淹没主线程
    // 消息队列 → 点击无响应 + ANR 弹窗。看门狗每 3s 检测主线程心跳,阻塞超 5s 判定繁忙:
    // ①打日志 ②丢弃积压弹幕(只留最新 100 条) ③弹幕批量窗口 300ms→2s;主线程恢复后自动回缩。
    // 注意:tick 原先只在 pushToJs(业务推送)时刷新,空闲期(无弹幕/无事件)会停更导致
    // 假阳性降载;且降载日志经 Logger.listener→pushLog 又会刷新 tick,形成 30s 自激循环。
    // 修复:看门狗自身每 3s post 一次保底心跳,空闲时也持续刷新 tick;主线程真卡死时
    // 心跳 runnable 排队不执行,tick 停更,stall 照常增长,判定不受影响。
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var mainThreadTick = System.currentTimeMillis()
    /** 释放标志：两个守护线程（JsProbe/MainWatchdog）在 release() 后必须退出。
     *  原实现是 while(true) 且不保存线程句柄，Activity 每次重建就新起两条僵尸线程，
     *  旧线程持续对已 destroy 的 WebView post()/evaluateJavascript()。 */
    @Volatile private var released = false
    @Volatile private var jsProbeThread: Thread? = null
    @Volatile private var watchdogThread: Thread? = null
    @Volatile private var mainBusy = false
    @Volatile private var watchdogLogCooldown = 0L

    private fun startMainWatchdog() {
        watchdogThread = Thread({
            while (!released) {
                try { Thread.sleep(3000) } catch (_: InterruptedException) { break }
                // 保底心跳:主线程空闲时持续刷新 tick(避免业务推送停更导致的假阳性)
                mainHandler.post { mainThreadTick = System.currentTimeMillis() }
                val now = System.currentTimeMillis()
                val stall = now - mainThreadTick
                // 后台/息屏时主线程本就停摆，post 不执行会让 stall 累积成分钟级假象
                // （实测日志里出现 551094ms）。此时不判阻塞、不降载，避免误导排查。
                if (!appVisible) {
                    mainBusy = false
                    mainThreadTick = now   // 重置基准，恢复前台后重新计时
                    continue
                }
                mainBusy = stall > 5000
                checkJsHealth()
                if (mainBusy) {
                    // 降载:丢弃积压弹幕,只留最新 100 条
                    var dropped = 0
                    while (danmakuQueue.size > 100) { danmakuQueue.poll(); dropped++ }
                    if (dropped > 0 && now - watchdogLogCooldown > 10000) {
                        watchdogLogCooldown = now
                        Logger.w("Bridge", "主线程阻塞 ${stall}ms,自动降载(丢弃积压弹幕 $dropped 条,批量窗口 2s)")
                    } else if (dropped == 0 && now - watchdogLogCooldown > 30000) {
                        watchdogLogCooldown = now
                        Logger.w("Bridge", "主线程阻塞 ${stall}ms,已降载等待恢复")
                    }
                }
            }
        }, "MainWatchdog").apply { isDaemon = true; start() }
    }

    // ============ 主题 ============

    /** 获取主题: "dark"/"light"/"system" */
    @JavascriptInterface
    fun getThemeSync(): String {
        return try {
            context.getSharedPreferences("ddtv_settings", Context.MODE_PRIVATE)
                .getString("theme", "system") ?: "system"
        } catch (e: Exception) {
            "system"
        }
    }

    /** 保存主题: "dark"/"light"/"system" */
    @JavascriptInterface
    fun setTheme(theme: String) {
        try {
            context.getSharedPreferences("ddtv_settings", Context.MODE_PRIVATE)
                .edit().putString("theme", theme).apply()
        } catch (e: Exception) {
            Logger.w("Bridge", "setTheme 失败: ${e.message}")
        }
    }

    // ============ 页面栈深度（Android 返回键） ============

    @JavascriptInterface
    fun getRooms(): String {
        val arr = JSONArray()
        RoomManager.getRooms().forEach { arr.put(roomToJson(it)) }
        return arr.toString()
    }

    @JavascriptInterface
    fun addRoom(input: String): String {
        // 必须异步：addRoom 内部要串行打 2~3 次网络请求（room_init/uid→roomId），
        // 在 JS 线程同步执行会让整个 WebView 冻结数十秒，且长时间占用 RoomManager.lock。
        return try {
            val r = RoomManager.addRoomAsync(input)
            JSONObject().apply { put("code", r.first); put("msg", r.second) }.toString()
        } catch (e: Exception) {
            JSONObject().apply { put("code", -1); put("msg", e.message ?: "添加失败") }.toString()
        }
    }

    @JavascriptInterface
    fun removeRoom(roomId: Long) {
        RoomManager.removeRoom(roomId)
        // 正在收听该房间 → 一并停止播放，避免残留
        // （原 ListenService 已删除：它是从未启动的死代码，实际播放由进程内 ListenPlayer 承担）
        if (com.ddtv.app.core.ListenPlayer.activeRoom() == roomId) com.ddtv.app.core.ListenPlayer.stop()
    }

    @JavascriptInterface
    fun refreshRoom(roomId: Long) {
        Thread({ RoomManager.refreshRoomInfo(roomId) }, "RefreshRoom").start()
    }

    @JavascriptInterface
    fun setAutoRecord(roomId: Long, on: Boolean) {
        RoomManager.updateRoom(roomId) { it.autoRecord = on }
    }

    @JavascriptInterface
    fun setRemind(roomId: Long, on: Boolean) {
        RoomManager.updateRoom(roomId) { it.remind = on }
    }

    @JavascriptInterface
    fun setDanmakuOpen(roomId: Long, on: Boolean): String {
        RoomManager.updateRoom(roomId) { card ->
            card.danmakuOpen = on
            if (on && card.liveStatus == 1) RoomManager.ensureDanmaku(card)
            if (!on) RoomManager.stopDanmaku(roomId)
        }
        val msg = if (on) "已开启连接弹幕" else "已关闭连接弹幕"
        return JSONObject().put("code", 0).put("msg", msg).toString()
    }

    @JavascriptInterface
    fun setQuality(roomId: Long, qn: Int) {
        RoomManager.updateRoom(roomId) { it.quality = qn }
    }

    @JavascriptInterface
    fun setAudioOnly(roomId: Long, on: Boolean) {
        // 完全跟随用户开关；电台/聊天室分区仅作默认值与 UI 提示，不再强制（2026-10 修正）
        RoomManager.updateRoom(roomId) { it.audioOnly = on }
    }

    // ============ UP 搜索添加直播间 ============

    /**
     * 异步搜索 UP 主（推荐）：同步版会阻塞 JS 线程最长 30s（网络超时 + 可能多页）。
     * 立即返回，结果经 search_result 事件回推。
     */
    @JavascriptInterface
    fun searchLiveUsersAsync(keyword: String, reqId: Long) {
        Thread({
            var items = "[]"
            try { items = searchLiveUsers(keyword) } catch (_: Exception) {}
            pushToJs(JSONObject().apply {
                put("type", "search_result")
                put("reqId", reqId)
                put("items", JSONArray(items))
            })
        }, "SearchUp").apply { isDaemon = true; start() }
    }

    /** 按 UP 名搜索直播间，返回 JSON 数组（同步版，仅保留给内部/兼容调用） */
    @JavascriptInterface
    fun searchLiveUsers(keyword: String): String {
        val arr = JSONArray()
        try {
            com.ddtv.app.core.BiliLiveApi.searchLiveUsers(keyword).forEach { u ->
                arr.put(JSONObject().apply {
                    put("roomId", u.roomId)
                    put("uid", u.uid)
                    put("uname", u.uname)
                    put("face", u.face)
                    put("liveStatus", u.liveStatus)
                    put("title", u.title)
                    put("online", u.online)
                    put("shortId", u.shortId)
                })
            }
        } catch (_: Exception) {}
        return arr.toString()
    }

    /** 添加搜索结果房间（名字/头像直接入库，无需 room_init 补全） */
    @JavascriptInterface
    fun addRoomFromSearch(json: String): String {
        return try {
            val o = JSONObject(json)
            val u = com.ddtv.app.core.SearchLiveUser(
                roomId = o.optLong("roomId"),
                uid = o.optLong("uid"),
                uname = o.optString("uname"),
                face = o.optString("face"),
                liveStatus = o.optInt("liveStatus"),
                title = o.optString("title"),
                online = o.optLong("online"),
                shortId = o.optLong("shortId"),
            )
            when (com.ddtv.app.core.RoomManager.addRoomFromSearch(u)) {
                1 -> """{"code":1,"msg":"已添加"}"""
                0 -> """{"code":0,"msg":"房间已存在"}"""
                else -> """{"code":-1,"msg":"该UP主暂无直播间"}"""
            }
        } catch (e: Exception) {
            err(e)
        }
    }

    /**
     * 打开直播间观看（对应原版 Desktop 播放窗口）：
     * 优先 B站 App 深链 bilibili://live/{roomId}，失败则用浏览器打开网页版
     */
    @JavascriptInterface
    fun openLiveRoom(roomId: Long): String {
        return try {
            val deepLink = "bilibili://live/$roomId"
            val webUrl = "https://live.bilibili.com/$roomId"
            // 方式A：指定 B站 App 包名深链
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                intent.setPackage("tv.danmaku.bili")
                context.startActivity(intent)
                return """{"code":1,"msg":"已打开B站App直播间"}"""
            } catch (e: android.content.ActivityNotFoundException) {
                Logger.d("Bridge", "openLiveRoom 深链 ActivityNotFound")
            } catch (e: Exception) {
                Logger.w("Bridge", "openLiveRoom 深链异常: ${e.javaClass.simpleName}: ${e.message}")
            }
            // 方式B：不指定包名
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return """{"code":1,"msg":"已打开B站App直播间"}"""
            } catch (e: android.content.ActivityNotFoundException) {
                Logger.d("Bridge", "openLiveRoom 无包名深链 ActivityNotFound")
            }
            // 兜底：浏览器打开网页版
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(webUrl))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return """{"code":1,"msg":"已用浏览器打开直播间"}"""
            } catch (e: Exception) {
                Logger.e("Bridge", "openLiveRoom 浏览器跳转失败: ${e.message}")
                err(e)
            }
        } catch (e: Exception) {
            err(e)
        }
    }

    /** 在线听直播：播放当前房间音频（无画面，可后台/锁屏收听） */
    @JavascriptInterface
    fun startListen(roomId: Long): String {
        val card = RoomManager.getRoom(roomId) ?: run {
            com.ddtv.app.core.Logger.i("Listen", "[bridge] startListen 房间不存在 room=$roomId")
            return """{"code":-1,"msg":"房间不存在"}"""
        }
        if (card.liveStatus != 1 && card.liveStatus != 2) {
            com.ddtv.app.core.Logger.i("Listen", "[bridge] startListen 未开播拒绝 room=$roomId liveStatus=${card.liveStatus}")
            return """{"code":0,"msg":"房间未开播，无法收听"}"""
        }
        // 轮播(2) B 站侧 playurl 为空，必然取流失败；提前拒绝并给出明确原因，
        // 避免"点了听直播 → 一直转圈/切换中 → 才报获取直播流失败"
        if (card.liveStatus == 2) {
            com.ddtv.app.core.Logger.i("Listen", "[bridge] startListen 轮播拒绝 room=$roomId")
            return JSONObject().apply { put("code", 0); put("msg", "主播正在轮播，暂无可收听的声音") }.toString()
        }
        com.ddtv.app.core.Logger.i("Listen", "[bridge] startListen room=$roomId liveStatus=${card.liveStatus} 录制中=${com.ddtv.app.core.LiveRecorder.isRecordingRoom(roomId)}")
        com.ddtv.app.core.ListenPlayer.start(roomId)
        return """{"code":1,"msg":"正在连接直播…"}"""
    }

    @JavascriptInterface
    fun stopListen(): String {
        com.ddtv.app.core.ListenPlayer.stop()
        return """{"code":1,"msg":"已停止收听"}"""
    }

    @JavascriptInterface
    fun getListenStatus(): String {
        return com.ddtv.app.core.ListenPlayer.statusJson()
    }

    /** 切换当前收听的播放/暂停（前端控制器用） */
    @JavascriptInterface
    fun toggleListenPlay(): String {
        // 返回结果而不是 void：前端需要据此判断失败并恢复控制条
        return try {
            com.ddtv.app.core.ListenPlayer.toggle()
            JSONObject().apply { put("code", 1); put("msg", "ok") }.toString()
        } catch (e: Exception) {
            err(e, "切换失败")
        }
    }

    @JavascriptInterface
    fun startRecordNow(roomId: Long): String {
        val card = RoomManager.getRoom(roomId) ?: return """{"code":-1,"msg":"房间不存在"}"""
        if (LiveRecorder.isRecording(roomId)) return """{"code":0,"msg":"正在录制中"}"""
        card.manualStop = false
        Thread({
            val ok = LiveRecorder.start(card)
            if (!ok) {
                pushLog(roomId, "warn", "录制启动失败（可能上一段正在收尾，请稍后重试）")
                pushToJs("""{"type":"toast","msg":"录制启动失败：上一段可能正在收尾，请稍后重试","level":"warn"}""")
            }
        }, "StartRec").start()
        return """{"code":1,"msg":"已启动"}"""
    }

    @JavascriptInterface
    fun stopRecordNow(roomId: Long) {
        RoomManager.getRoom(roomId)?.let {
            it.manualStop = true  // 手动停止：直播不断时轮询不自动重启
            RoomManager.stopRecording(it)
        }
    }

    @JavascriptInterface
    fun getRecentDanmaku(roomId: Long, limit: Int): String {
        val arr = JSONArray()
        RoomManager.getRecentDanmaku(roomId, limit).forEach { arr.put(danmakuToJson(it)) }
        return arr.toString()
    }

    @JavascriptInterface
    fun retryDanmaku(roomId: Long) {
        RoomManager.retryDanmaku(roomId)
    }

    /** 查询弹幕连接状态（面板打开时主动拉取，避免错过一次性状态事件） */
    @JavascriptInterface
    fun getDanmakuStatus(roomId: Long): String {
        val (connected, msg) = RoomManager.getDanmakuStatus(roomId)
        val m = if (connected) "已连接" else msg
        return JSONObject().apply {
            put("connected", connected)
            put("msg", m)
        }.toString()
    }

    @JavascriptInterface
    fun sendDanmaku(roomId: Long, text: String): String {
        val (ok, reason) = RoomManager.sendDanmaku(roomId, text)
        return JSONObject().apply {
            put("code", if (ok) 1 else -1)
            put("msg", reason)
        }.toString()
    }

    // ============ 设置 ============

    /** 网络自检：用真实 Http 栈打 3 个接口，返回状态码/响应体片段（远端排障用） */
    @JavascriptInterface
    fun selfTestNet(): String {
        return try {
            val rid = RoomManager.getRooms().firstOrNull()?.roomId ?: 1L
            Thread({
                try { pushToJs(JSONObject().apply { put("type", "selftest"); put("result", com.ddtv.app.core.BiliLiveApi.selfTest(rid)) }.toString()) } catch (_: Exception) {}
            }, "SelfTest").apply { isDaemon = true; start() }
            """{"code":1,"msg":"自检中，稍后弹出结果"}"""
        } catch (e: Exception) { err(e) }
    }

    /** 轮询健康：前端据此区分"确实 0 个在播"与"状态获取失败" */
    @JavascriptInterface
    fun getPollHealth(): String = try {
        val h = org.json.JSONObject(RoomManager.pollHealthJson())
        val net = org.json.JSONObject(com.ddtv.app.core.Http.statsJson())
        h.put("reqPerMin", net.optInt("perMin"))
        h.put("reqPeak", net.optInt("peak"))
        h.toString()
    } catch (e: Exception) { """{"stale":false,"lastOkAt":0,"failStreak":0}""" }

    @JavascriptInterface
    fun getSettings(): String {
        val s = RoomManager.settings
        return JSONObject().apply {
            put("pollInterval", s.pollInterval)
            put("quality", s.defaultQuality)
            put("autoRecord", s.autoRecordDefault)
            put("saveCover", s.saveCover)
            put("minFileSizeMB", s.minFileSizeMB)
            put("splitByTitle", s.splitByTitle)
            put("autoThrottle", s.autoThrottle)
            put("splitSeconds", s.splitSeconds)
            put("splitSizeMB", s.splitSizeMB)
            put("remuxAfterLive", s.remuxAfterLive)
            put("heartbeatGlobal", s.heartbeatGlobal)
            put("danmakuDefault", s.danmakuDefault)
            put("remindLive", s.remindLive)
            put("blockBarrage", s.blockBarrage)
            put("fileNameFormat", s.fileNameFormat)
            put("repairDeleteSource", s.repairDeleteSource)
            put("recordMode", s.recordMode)
            put("flvAppendOnReconnect", s.flvAppendOnReconnect)
            put("debugServer", s.debugServer)
            put("keepScreenOn", s.keepScreenOn)
            put("keepAliveJob", s.keepAliveJob)
            put("updateRepo", s.updateRepo)
            put("autoUpdate", s.autoUpdate)
            put("autoStart", s.autoStart)
            put("danmakuSrt", s.danmakuSrt)
            put("danmakuSubFormat", s.danmakuSubFormat)
            put("subSpeed", s.subSpeed)
            put("subFontSize", s.subFontSize)
            put("subTracks", s.subTracks)
            put("subShowName", s.subShowName)
            put("subContentAll", s.subContentAll)
            put("subWhiteColor", s.subWhiteColor)
            put("subFont", s.subFont)
            put("outputDir", RoomManager.outputDir.absolutePath)
            put("version", com.ddtv.app.BuildConfig.VERSION_NAME)
        }.toString()
    }

    @JavascriptInterface
    fun setSettings(json: String): String {
        return try {
            // 参数来自 JS（调试工具/异常前端都可能传超大串）：限长防解析内存峰值
            if (json.length > 64_000) return """{"code":-1,"msg":"设置数据过大"}"""
            val o = JSONObject(json)
            RoomManager.settings.apply {
                // 必须限幅：负数会让 Thread.sleep 抛 IllegalArgumentException（该异常不被
                // 轮询循环捕获）→ 轮询线程永久死亡且 running 仍为 true，再也无法重启；
                // 超大值则让检测间隔变成"天"，表现为静默失效。
                pollInterval = o.optInt("pollInterval", pollInterval).coerceIn(5, 3600)
                // 白名单外（0/负数/任意整数）保留旧值：qn 直接进 playurl，0 会让 B 站走未定义行为
                defaultQuality = o.optInt("quality", defaultQuality).let {
                    if (it in intArrayOf(30000, 20000, 10000, 400, 250, 150, 80)) it else defaultQuality
                }
                // 前端键名 autoRecord 对应 AppSettings.autoRecordDefault（历史命名差异）
                autoRecordDefault = o.optBoolean("autoRecord", autoRecordDefault)
                saveCover = o.optBoolean("saveCover", saveCover)
                autoThrottle = o.optBoolean("autoThrottle", autoThrottle)
                minFileSizeMB = o.optLong("minFileSizeMB", minFileSizeMB).let { if (it < 0) 0 else it }
                splitByTitle = o.optBoolean("splitByTitle", splitByTitle)
                // 负分割值没有语义且会写进 prefs；上限 24h/100GB 防手滑输入超大值
                splitSeconds = o.optLong("splitSeconds", splitSeconds).coerceIn(0, 86400)
                splitSizeMB = o.optLong("splitSizeMB", splitSizeMB).coerceIn(0, 102400)
                remuxAfterLive = o.optBoolean("remuxAfterLive", remuxAfterLive)
                heartbeatGlobal = o.optBoolean("heartbeatGlobal", heartbeatGlobal)
                danmakuDefault = o.optBoolean("danmakuDefault", danmakuDefault)
                remindLive = o.optBoolean("remindLive", remindLive)
                // 长度上限：blockBarrage 每条弹幕都要 split/any 一遍（CPU 放大），
                // fileNameFormat 展开后超 255 字节会让 createNewFile 抛 ENAMETOOLONG
                blockBarrage = o.optString("blockBarrage", blockBarrage).take(512)
                fileNameFormat = o.optString("fileNameFormat", fileNameFormat).take(120)
                repairDeleteSource = o.optBoolean("repairDeleteSource", repairDeleteSource)
                recordMode = o.optString("recordMode", recordMode).let {
                    if (it in setOf("flv", "hls", "auto")) it else recordMode
                }
                flvAppendOnReconnect = o.optBoolean("flvAppendOnReconnect", flvAppendOnReconnect)
                debugServer = o.optBoolean("debugServer", debugServer)
                keepScreenOn = o.optBoolean("keepScreenOn", keepScreenOn)
                keepAliveJob = o.optBoolean("keepAliveJob", keepAliveJob)
                updateRepo = o.optString("updateRepo", updateRepo)
                autoUpdate = o.optBoolean("autoUpdate", autoUpdate)
                autoStart = o.optBoolean("autoStart", autoStart)
                danmakuSrt = o.optBoolean("danmakuSrt", danmakuSrt)
                danmakuSubFormat = o.optString("danmakuSubFormat", danmakuSubFormat).let { if (it == "ass" || it == "assdm" || it == "srt") it else "srt" }
                subSpeed = o.optString("subSpeed", subSpeed).let { if (it == "slow" || it == "fast") it else "normal" }
                subFontSize = o.optInt("subFontSize", subFontSize).let { if (it in arrayOf(22, 26, 30)) it else 26 }
                subTracks = o.optInt("subTracks", subTracks).let { if (it in arrayOf(4, 6, 8)) it else 6 }
                subShowName = o.optBoolean("subShowName", subShowName)
                subContentAll = o.optBoolean("subContentAll", subContentAll)
                subWhiteColor = o.optBoolean("subWhiteColor", subWhiteColor)
                subFont = o.optString("subFont", subFont).take(32)
            }
            RoomManager.saveSettings()
            com.ddtv.app.core.LiveRecorder.applySettings(RoomManager.settings)
            applyScreenOn(RoomManager.settings.keepScreenOn)
            val warn = if (RoomManager.settings.heartbeatGlobal && !com.ddtv.app.core.AccountManager.isLoggedIn())
                "已开启小心心，但未登录，登录后才会实际上报" else "设置已保存"
            JSONObject().put("code", 1).put("msg", warn).toString()
        } catch (e: Exception) {
            err(e)
        }
    }

    @JavascriptInterface
    fun setPolling(on: Boolean) {
        if (on) RoomManager.startPolling() else RoomManager.stopPolling()
    }

    /** 调试服务器开关（19864 端口，默认关） */
    @JavascriptInterface
    fun setDebugServer(on: Boolean): String {
        RoomManager.settings.debugServer = on
        RoomManager.saveSettings()
        if (on) com.ddtv.app.core.DebugServer.start(allowLan = true) else com.ddtv.app.core.DebugServer.stop()
        return """{"code":1,"msg":"${if (on) "调试服务器已开启: " + com.ddtv.app.core.DebugServer.accessUrl() else "调试服务器已关闭"}"}"""
    }

    // ============ 自动更新（GitHub Releases，参照原版 ProgramUpdates） ============

    // 直接取构建产物版本：避免 build.gradle 改了这里忘改（历史上曾出现两处不一致）
    private val currentVersion: String = com.ddtv.app.BuildConfig.VERSION_NAME

    /** 解析 "v0.7.0" / "0.7.0-beta1" 为可比较数字段列表 */
    private fun versionParts(v: String): List<Long> {
        return Regex("\\d+").findAll(v).map { it.value.toLong() }.toList()
    }

    private fun versionCompare(a: String, b: String): Int {
        val pa = versionParts(a); val pb = versionParts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0L }; val y = pb.getOrElse(i) { 0L }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /** 检查 GitHub Releases 最新版，结果异步推给 JS（update_result 事件；silent=true 时 JS 不弹“已是最新/失败”提示，BBDown 同款） */
    @JavascriptInterface
    fun checkUpdate(repo: String, silent: Boolean) {
        val ownerRepo = repo.trim().removePrefix("https://github.com/").removeSuffix("/")
        // owner/repo 只允许 GitHub 合法字符：含 ? # .. 会改掉请求路径/查询
        if (!Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(ownerRepo)) {
            Logger.w("Bridge", "updateRepo 格式非法: $ownerRepo")
            pushToJs("{\"type\":\"update_result\",\"ok\":false,\"msg\":\"仓库名格式应为 owner/repo\"}")
            return
        }
        Thread({
            try {
                val url = "https://api.github.com/repos/$ownerRepo/releases/latest"
                val body = Http.get(url)
                val o = JSONObject(body)
                val tag = o.optString("tag_name", "")
                if (tag.isEmpty()) {
                    pushToJs("""{"type":"update_result","ok":false,"silent":$silent,"msg":"仓库不存在或无 Release"}""")
                    return@Thread
                }
                val latest = tag.removePrefix("v")
                val hasUpdate = versionCompare(latest, currentVersion) > 0
                pushToJs(JSONObject().apply {
                    put("type", "update_result")
                    put("ok", true)
                    put("silent", silent)
                    put("hasUpdate", hasUpdate)
                    put("current", currentVersion)
                    put("latest", latest)
                    put("url", o.optString("html_url", "https://github.com/$ownerRepo/releases"))
                    put("note", o.optString("body", "").take(500))
                }.toString())
            } catch (e: Exception) {
                pushToJs(JSONObject().apply {
                    put("type", "update_result")
                    put("ok", false)
                    put("silent", silent)
                    put("msg", e.message ?: "网络错误")
                }.toString())
            }
        }, "CheckUpdate").apply { isDaemon = true; start() }
    }

    /** 用系统浏览器打开链接 */
    @JavascriptInterface
    fun openUrl(url: String) {
        try {
            // 只放行 http(s)：url 来自 update_result 事件（GitHub Release 的 html_url），
            // 属于外部可控字段；intent:// / bilibili:// / file:// 会拉起任意 Activity 或本地文件
            val u = Uri.parse(url)
            val scheme = (u.scheme ?: "").lowercase()
            if (scheme != "https" && scheme != "http") {
                Logger.w("Bridge", "拒绝打开非 http(s) 链接: $scheme")
                return
            }
            context.startActivity(Intent(Intent.ACTION_VIEW, u).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (e: Exception) {
            Logger.w("Bridge", "打开链接失败: ${e.message}")
        }
    }

    // ============ 录制文件 ============

    @JavascriptInterface
    fun getRecordFiles(): String {
        val arr = JSONArray()
        try {
            val root = RoomManager.outputDir
            if (root.exists()) {
                root.listFiles()?.forEach { liver ->
                    if (liver.isDirectory) {
                        liver.listFiles()?.forEach { day ->
                            if (day.isDirectory) {
                                day.listFiles()?.forEach { f ->
                                    if (f.isFile && (f.name.endsWith(".flv") || f.name.endsWith(".mp4") || f.name.endsWith(".m4a"))) {
                                        val isAudio = f.name.endsWith(".m4a")
                                        arr.put(JSONObject().apply {
                                            put("name", f.name)
                                            put("path", f.absolutePath)
                                            put("size", f.length())
                                            put("mtime", f.lastModified())
                                            put("uploader", liver.name)
                                            put("isFlv", f.name.endsWith(".flv"))
                                            put("isAudio", isAudio)
                                            // 封面优先级：同目录 _cover.jpg（视频录制时保存）→ m4a 元数据嵌入封面（提取后缓存）
                                            val cover = java.io.File(f.absolutePath.substringBeforeLast('.') + "_cover.jpg")
                                            val coverUri = if (cover.exists()) {
                                                try {
                                                    androidx.core.content.FileProvider.getUriForFile(
                                                        context, "com.ddtv.app.fileprovider", cover).toString()
                                                } catch (_: Exception) { null }
                                            } else null
                                            if (coverUri != null) put("coverPath", coverUri)
                                            else if (isAudio) audioCoverUri(f)?.let { put("coverPath", it) }
                                        })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Logger.w("Bridge", "getRecordFiles 失败: ${e.message}")
        }
        return arr.toString()
    }

    /** m4a 元数据嵌入封面：MediaMetadataRetriever 提取 → 缓存文件（key=路径|mtime，0 字节=无封面负缓存不重试） */
    private fun audioCoverUri(f: java.io.File): String? {
        return try {
            val key = "audio|${f.absolutePath}|${f.lastModified()}"
            val cf = com.ddtv.app.core.CoverCache.cacheFile(key) ?: return null
            if (cf.exists()) {
                return if (cf.length() > 0) com.ddtv.app.core.CoverCache.uriFor(context, cf) else null
            }
            val mmr = android.media.MediaMetadataRetriever()
            try {
                mmr.setDataSource(f.absolutePath)
                val pic = mmr.embeddedPicture
                if (pic != null && pic.isNotEmpty()) {
                    com.ddtv.app.core.CoverCache.writeCache(key, pic)
                        ?.let { return com.ddtv.app.core.CoverCache.uriFor(context, it) }
                }
                com.ddtv.app.core.CoverCache.writeCache(key, ByteArray(0))
                null
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }
        } catch (_: Exception) { null }
    }

    /** 网络封面 → 本地缓存 URI（未缓存则返回原 URL 并后台拉取，下轮轮询自动换本地） */
    private fun coverImage(url: String): String {
        if (url.isBlank() || !url.startsWith("http")) return url
        val f = com.ddtv.app.core.CoverCache.cachedFile(url)
        if (f != null) return com.ddtv.app.core.CoverCache.uriFor(context, f) ?: url
        com.ddtv.app.core.CoverCache.cacheAsync(url) { done ->
            if (done != null) com.ddtv.app.core.Logger.i("Cache", "封面已缓存: ${url.take(80)}")
        }
        return url
    }

    @JavascriptInterface
    fun deleteRecordFile(path: String): String {
        if (!isRecordPath(path)) return """{"code":-1,"msg":"非法路径"}"""
        // 正在录制的文件不能删：删除后录制线程继续写已消失的 inode，收尾时 exists=false
        // 走"幽灵条目"分支，整段凭空消失且历史计数归零
        if (com.ddtv.app.core.LiveRecorder.isFileBeingRecorded(path))
            return """{"code":-1,"msg":"该文件正在录制中，结束后才能删除"}"""
        return try {
            val f = java.io.File(path)
            if (f.exists() && f.delete()) """{"code":1,"msg":"已删除"}""" else """{"code":0,"msg":"删除失败"}"""
        } catch (e: Exception) {
            err(e)
        }
    }

    /** 重命名录制文件（不含扩展名；同步改名同名的 mp4/_repaired 变体） */
    @JavascriptInterface
    fun renameFile(path: String, newName: String): String {
        if (!isRecordPath(path)) return """{"code":-1,"msg":"非法路径"}"""
        // 正在录制中改名：句柄仍指向旧 inode，收尾按旧路径查找会失败 → 整段丢失
        if (com.ddtv.app.core.LiveRecorder.isFileBeingRecorded(path))
            return """{"code":-1,"msg":"该文件正在录制中，结束后才能重命名"}"""
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            val name = newName.trim()
            if (name.isEmpty()) return """{"code":-1,"msg":"文件名不能为空"}"""
            val sanitized = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val ext = f.extension
            val newFile = java.io.File(f.parentFile, if (ext.isNotEmpty()) "$sanitized.$ext" else sanitized)
            if (newFile.exists()) return """{"code":-1,"msg":"同名文件已存在"}"""
            if (f.renameTo(newFile)) {
                // 同步改名转封装变体（xxx.mp4 / xxx_repaired.mp4 / xxx_transcoded.mp4）
                try {
                    val base = f.absolutePath.substringBeforeLast('.')
                    listOf("$base.mp4", "${base}_repaired.mp4", "${base}_transcoded.mp4").forEach { p ->
                        val v = java.io.File(p)
                        if (v.exists()) {
                            val suffix = p.substringAfter(base, "")
                            v.renameTo(java.io.File(newFile.parentFile, newFile.nameWithoutExtension + suffix + "." + v.extension))
                        }
                    }
                } catch (_: Exception) {}
                pushToJs("""{"type":"files_changed"}""")
                """{"code":1,"msg":"已重命名","path":"${newFile.absolutePath}"}"""
            } else """{"code":-1,"msg":"重命名失败"}"""
        } catch (e: Exception) {
            err(e)
        }
    }

    /** 复制文本到剪贴板（文件路径等） */
    @JavascriptInterface
    fun copyText(text: String): String {
        return try {
            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("DDTV", text))
            """{"code":1}"""
        } catch (e: Exception) {
            err(e)
        }
    }

    @JavascriptInterface
    fun remuxFile(path: String): String {
        // 与其它文件类桥方法一致：只允许录制目录内。否则配合 repairDeleteSource
        // 可在任意目录生成/删除文件（FFmpeg 会把产物写到源文件同目录）。
        if (!isRecordPath(path)) return """{"code":-1,"msg":"非法路径"}"""
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            // 快速转封装仅对 FLV 有意义：mp4 输入走 remux 会“伪成功”（输出=输入路径），直接拒绝
            if (!path.lowercase().endsWith(".flv"))
                return """{"code":-1,"msg":"仅支持 FLV 文件的快速转封装"}"""
            if (com.ddtv.app.core.LiveRecorder.isFileBeingRecorded(path))
                return """{"code":-1,"msg":"该文件正在录制中，结束后才能转封装"}"""
            val t = com.ddtv.app.core.RepairTaskManager.submit(path, "remux")
            """{"code":1,"msg":"已加入任务队列","id":${t.id}}"""
        } catch (e: Exception) {
            err(e)
        }
    }

    // ============ 录制历史 ============

    @JavascriptInterface
    fun getHistories(): String {
        val arr = JSONArray()
        RoomManager.getHistories().forEachIndexed { idx, h ->
            arr.put(JSONObject().apply {
                put("name", h.name)
                put("time", h.time)
                put("title", h.title)
                put("roomId", h.roomId)
                put("fileCount", h.fileCount)
                put("index", idx)
                // 历史封面：该主播录制目录下最新一张 _cover.jpg
                put("coverPath", RoomManager.latestCoverFor(h.name) ?: "")
            })
        }
        return arr.toString()
    }

    /** 删除一条录制历史 */
    @JavascriptInterface
    fun deleteHistory(index: Int): String {
        return if (RoomManager.deleteHistory(index)) """{"code":1,"msg":"已删除"}""" else """{"code":-1,"msg":"删除失败"}"""
    }

    /** 批量删除录制历史（indices 为 JSON 数组；倒序删避免索引错位） */
    @JavascriptInterface
    fun deleteHistories(indices: String): String {
        return try {
            val arr = JSONArray(indices)
            val idxs = (0 until arr.length()).map { arr.getInt(it) }.sortedDescending()
            if (idxs.isEmpty()) return """{"code":-1,"msg":"未选择记录"}"""
            RoomManager.deleteHistories(idxs)
            """{"code":1,"msg":"已删除 ${idxs.size} 条"}"""
        } catch (e: Exception) {
            err(e)
        }
    }

    // ============ 数据统计 ============

    @JavascriptInterface
    fun getStats(): String {
        return RoomManager.getStats().toString()
    }

    // ============ 修复工具（对应原版 ToolsPage 手动修复） ============

    /**
     * 手动修复/转封装文件（FFmpegKit）：
     * - mode=remux: -c copy 快速转封装（flv→mp4）
     * - mode=repair: 修复损坏文件（-err_detect ignore_err 重封装）
     */
    @JavascriptInterface
    fun repairFile(path: String, mode: String): String {
        if (!isRecordPath(path)) return """{"code":-1,"msg":"非法路径"}"""
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            if (com.ddtv.app.core.LiveRecorder.isFileBeingRecorded(path))
                return """{"code":-1,"msg":"该文件正在录制中，结束后才能修复"}"""
            val t = com.ddtv.app.core.RepairTaskManager.submit(path, mode)
            """{"code":1,"msg":"已加入任务队列","id":${t.id}}"""
        } catch (e: Exception) {
            err(e)
        }
    }

    // ============ 修复任务队列（任务列表/管理） ============

    @JavascriptInterface
    fun getRepairTasks(): String {
        val arr = JSONArray()
        com.ddtv.app.core.RepairTaskManager.list().forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    @JavascriptInterface
    fun cancelRepairTask(id: Long) {
        com.ddtv.app.core.RepairTaskManager.cancel(id)
    }

    @JavascriptInterface
    fun retryRepairTask(id: Long) {
        com.ddtv.app.core.RepairTaskManager.retry(id)
    }

    @JavascriptInterface
    fun removeRepairTask(id: Long): String {
        return if (com.ddtv.app.core.RepairTaskManager.remove(id))
            """{"code":1,"msg":"已删除"}"""
        else """{"code":-1,"msg":"运行中/排队中不能删除"}"""
    }

    private fun pushRepairTasks() {
        val arr = JSONArray()
        com.ddtv.app.core.RepairTaskManager.list().forEach { arr.put(it.toJson()) }
        pushToJs("""{"type":"repair_task_update","tasks":$arr}""")
    }

    /** 分享文件（修复结果等） */
    @JavascriptInterface
    fun shareFile(path: String): String {
        if (!isRecordPath(path)) return """{"code":-1,"msg":"非法路径"}"""
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "com.ddtv.app.fileprovider", f
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "分享录制文件"))
            """{"code":1,"msg":"ok"}"""
        } catch (e: Exception) {
            err(e)
        }
    }

    /** 播放录制文件：自动选可播变体（已转码 > 已修复 > 转封装 mp4）；FLV/拼接 fMP4 先修复再播 */
    @JavascriptInterface
    fun playFile(path: String): String {
        if (!isRecordPath(path)) return """{"code":-1,"msg":"非法路径"}"""
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            // 变体优先：系统播放器对 FLV 与 HLS 拼接的 fMP4 支持差，优先播修复/转码产物
            val base = f.absolutePath.removeSuffix(".flv").removeSuffix(".mp4")
            val preferred = listOf("${base}_transcoded.mp4", "${base}_repaired.mp4", "$base.mp4")
                .firstOrNull { java.io.File(it).exists() && java.io.File(it).length() > 0 }
            val play = preferred ?: path
            val pf = java.io.File(play)
            if (!pf.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            if (!play.endsWith(".flv")) {
                if (preferred != null && play != path) {
                    // 已有修复/转码/转封装产物：直接播
                    openPlayer(play)
                    return """{"code":1,"msg":"ok"}"""
                }
                // 普通 mp4（非分片封装）可直播；HLS 拼接的 fMP4 需先修复
                if (!isFragmentedMp4(pf)) {
                    openPlayer(play)
                    return """{"code":1,"msg":"ok"}"""
                }
            }
            // FLV 或 HLS 原始拼接：异步修复链（repair → transcode 兜底），完成后自动播放
            Thread({
                if (com.ddtv.app.core.LiveRecorder.isFileBeingRecorded(path)) {
                    pushLog(0, "warn", "录制中的文件暂不能修复，请录制结束后再试")
                    pushToJs("""{"type":"toast","msg":"录制中的文件暂不能修复","level":"warn"}""")
                    return@Thread
                }
                Logger.i("Bridge", "播放前修复: $path")
                pushLog(0, "info", "正在修复录制文件，完成后自动播放…")
                var out = FFmpegRepair.repair(path, "repair")
                if (out == null) {
                    pushLog(0, "warn", "快速修复失败，尝试完整转码…")
                    out = FFmpegRepair.repair(path, "transcode")
                }
                val finalPath = out ?: path
                webView.post {
                    if (out != null && java.io.File(out).exists()) {
                        pushToJs(JSONObject().apply { put("type", "toast"); put("msg", "修复完成，开始播放"); put("level", "ok") })
                    } else {
                        pushToJs(JSONObject().apply { put("type", "toast"); put("msg", "文件损坏，无法修复，尝试直接播放"); put("level", "warn") })
                    }
                    if (!openPlayer(finalPath)) {
                        pushToJs(JSONObject().apply { put("type", "toast"); put("msg", "无法打开播放器（文件可能已被删除）"); put("level", "err") })
                    }
                    pushToJs("""{"type":"files_changed"}""")  // 刷新文件列表（修复产物已生成）
                }
            }, "PlayFix").apply { isDaemon = true; start() }
            """{"code":1,"msg":"正在修复"}"""
        } catch (e: Exception) {
            Logger.e("Bridge", "playFile 失败: ${e.message}")
            err(e)
        }
    }

    /** 检测 fMP4（HLS init+分片拼接）：文件头 1MB 内出现 moof box 即为分片 MP4 */
    private fun isFragmentedMp4(f: java.io.File): Boolean {
        return try {
            if (!f.exists() || f.length() < 12) return false
            val len = minOf(1024 * 1024, f.length().toInt())
            val buf = ByteArray(len)
            java.io.RandomAccessFile(f, "r").use { raf -> raf.readFully(buf) }
            String(buf, Charsets.ISO_8859_1).contains("moof")
        } catch (e: Exception) {
            Logger.w("Bridge", "fMP4 检测失败: ${e.message}")
            false
        }
    }

    /** 用系统播放器打开本地视频 */
    /**
     * 用系统播放器打开文件。
     * 必须自带 try/catch：调用点之一在 webView.post{} 里（不受外层 try 保护），
     * 文件被外部删除时 FileProvider 抛 IllegalArgumentException、
     * 或系统无可用播放器时抛 ActivityNotFoundException，都会直接崩主线程。
     * @return 是否成功拉起
     */
    private fun openPlayer(path: String): Boolean {
        return try {
            val f = java.io.File(path)
            if (!f.exists()) return false
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "com.ddtv.app.fileprovider", f)
            val mime = when {
                path.endsWith(".mp4") -> "video/mp4"
                path.endsWith(".flv") -> "video/x-flv"
                else -> "video/*"
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Logger.w("Bridge", "打开播放器失败: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    // ============ 账号 ============

    // ============ 账号（Web 扫码登录，与原版 DDTV 一致） ============

    @JavascriptInterface
    fun getAccount(): String {
        val am = com.ddtv.app.core.AccountManager
        val acc = am.account
        val web = am.getWebAccount()
        val json = JSONObject().apply {
            put("code", 1)
            put("logged", acc != null && acc.isLoggedIn)
            if (acc != null && acc.isLoggedIn) {
                put("uid", acc.uid)
                put("uname", acc.uname)
                put("face", acc.face)
                put("level", acc.level)
            }
            put("web", JSONObject().apply {
                put("logged", web != null)
                if (web != null) { put("uid", web.uid); put("uname", web.uname); put("face", web.face) }
            })
        }
        return json.toString()
    }

    @JavascriptInterface
    fun startQrcodeLogin() {
        com.ddtv.app.core.AccountManager.startQrcodeLogin()
    }

    @JavascriptInterface
    fun cancelQrcodeLogin() {
        com.ddtv.app.core.AccountManager.cancelQrcodeLogin()
    }

    /**
     * 打开文件管理器选择文件（SAF，修复工具用）。
     * 选中后复制到应用私有目录，通过 file_picked 事件把路径推给 JS
     */
    @JavascriptInterface
    fun pickFile(mimeType: String) {
        try {
            // 仅做类型校验：SAF 启动依赖 Activity 上下文
            if (context !is android.app.Activity) {
                pushLog(0, "warn", "文件选择不可用")
                return
            }
            MainActivity.filePickCallback = { path ->
                MainActivity.filePickCallback = null
                if (path != null) {
                    pushLog(0, "info", "已选择文件: ${path.substringAfterLast('/')}")
                    pushToJs(JSONObject().apply { put("type", "file_picked"); put("path", path) })
                } else {
                    pushLog(0, "info", "已取消选择")
                }
            }
            MainActivity.pickFileFromSystem(mimeType.ifBlank { "*/*" })
            Logger.d("Bridge", "pickFile 已启动: $mimeType")
        } catch (e: Exception) {
            Logger.e("Bridge", "pickFile 异常: ${e.message}")
        }
    }

    @JavascriptInterface
    fun logout() {
        com.ddtv.app.core.AccountManager.logout()
    }

    /**
     * 跳转B站确认（移植自 BBDownAndroid openBiliApp）：
     * 优先用 bilibili://browser?url= 深链接在B站App内置浏览器打开授权确认页
     * （App 已登录则直接显示确认按钮）；无 App 则跳应用市场/浏览器。
     */
    @JavascriptInterface
    fun openAuthBrowser(): String {
        return try {
            Logger.i("Bridge", "openAuthBrowser 开始")
            // 扫码登录:跳转 B站App 内置浏览器打开授权确认页(App 已登录则直接显示确认按钮)
            val authUrl = com.ddtv.app.core.AccountManager.ensureQrLogin()
            Logger.i("Bridge", "openAuthBrowser authUrl=$authUrl")
            if (authUrl.isBlank()) return """{"code":-1,"msg":"授权链接获取失败，请稍后重试"}"""
            val pm = context.packageManager
            val biliPackage = "tv.danmaku.bili"

            // 检查 B站 App 是否已安装（Android 11+ 需要 <queries> 声明）
            val isBiliInstalled = try {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(biliPackage, 0)
                Logger.i("Bridge", "openAuthBrowser 检测到B站App")
                true
            } catch (e: PackageManager.NameNotFoundException) {
                Logger.w("Bridge", "openAuthBrowser 未检测到B站App (NameNotFoundException)")
                false
            } catch (e: Exception) {
                Logger.e("Bridge", "openAuthBrowser getPackageInfo 异常: ${e.javaClass.simpleName}: ${e.message}")
                false
            }

            if (!isBiliInstalled) {
                Logger.i("Bridge", "openAuthBrowser 尝试跳转应用市场")
                try {
                    val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$biliPackage"))
                    marketIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(marketIntent)
                    return """{"code":1,"msg":"未检测到B站App，已跳转应用市场"}"""
                } catch (e: Exception) {
                    Logger.w("Bridge", "openAuthBrowser 应用市场跳转失败: ${e.message}")
                    try {
                        val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://app.bilibili.com"))
                        browserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(browserIntent)
                        return """{"code":1,"msg":"未检测到B站App，已打开官网"}"""
                    } catch (e2: Exception) {
                        Logger.e("Bridge", "openAuthBrowser 浏览器跳转失败: ${e2.message}")
                        return """{"code":-1,"msg":"未检测到哔哩哔哩App，请先安装"}"""
                    }
                }
            }

            // 已安装：用深链接在 B站App 内置浏览器打开授权确认页
            val encodedUrl = java.net.URLEncoder.encode(authUrl, "UTF-8")
            val deepLinks = listOf(
                "bilibili://browser?url=$encodedUrl",
                "bilibili://browser?url=$encodedUrl&navhide=1",
                "bilibili://forward?url=$encodedUrl",
                "activity://main/web?url=$encodedUrl"
            )
            for (deepLink in deepLinks) {
                // 方式A：指定B站App包名
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink))
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    intent.setPackage(biliPackage)
                    context.startActivity(intent)
                    Logger.i("Bridge", "openAuthBrowser 深链接成功(指定包名): $deepLink")
                    return """{"code":1,"msg":"已跳转B站App，请点击确认授权"}"""
                } catch (e: android.content.ActivityNotFoundException) {
                    Logger.d("Bridge", "openAuthBrowser 深链接 ActivityNotFound: $deepLink")
                } catch (e: SecurityException) {
                    Logger.w("Bridge", "openAuthBrowser 深链接 SecurityException: $deepLink - ${e.message}")
                } catch (e: Exception) {
                    Logger.w("Bridge", "openAuthBrowser 深链接异常: $deepLink - ${e.javaClass.simpleName}: ${e.message}")
                }
                // 方式B：不指定包名（bilibili:// scheme 只有B站App能处理）
                if (deepLink.startsWith("bilibili://")) {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink))
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        Logger.i("Bridge", "openAuthBrowser 深链接成功(无包名): $deepLink")
                        return """{"code":1,"msg":"已跳转B站App，请点击确认授权"}"""
                    } catch (e: android.content.ActivityNotFoundException) {
                        Logger.d("Bridge", "openAuthBrowser 无包名深链接 ActivityNotFound: $deepLink")
                    } catch (e: Exception) {
                        Logger.w("Bridge", "openAuthBrowser 无包名深链接异常: $deepLink - ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }

            // 兜底：直接启动 B站App 主界面
            Logger.i("Bridge", "openAuthBrowser 所有深链接失败，尝试启动App主界面")
            val launchIntent = pm.getLaunchIntentForPackage(biliPackage)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                Logger.i("Bridge", "openAuthBrowser 启动App主界面成功")
                return """{"code":1,"msg":"已打开B站App，请手动扫码完成授权"}"""
            }

            Logger.w("Bridge", "openAuthBrowser getLaunchIntentForPackage 返回 null")
            """{"code":-1,"msg":"无法跳转B站授权页面，请直接扫码"}"""
        } catch (e: Exception) {
            Logger.e("Bridge", "openAuthBrowser 顶层异常: ${e.javaClass.simpleName}: ${e.message}")
            err(e)
        }
    }

    // ============ 调试日志 ============

    /** 保存录制目录（设置页文字输入，参照 BBDownAndroid） */
    @JavascriptInterface
    fun setOutputDir(path: String): String {
        val err = RoomManager.setOutputDir(path.trim())
        if (err == null) {
            // 前端有 output_dir_changed 分支（此前无任何推送点，属死代码）：补上以便其他视图同步
            pushToJs(JSONObject().apply {
                put("type", "output_dir_changed")
                put("path", RoomManager.outputDir.absolutePath)
            })
            return JSONObject().apply { put("code", 1); put("msg", "录制目录已保存") }.toString()
        }
        return JSONObject().apply { put("code", -1); put("msg", err) }.toString()
    }

    /** 请求存储权限（Android 11+ 跳「所有文件访问」设置页，更早版本弹运行时权限） */
    @JavascriptInterface
    fun requestStoragePermission() {
        try {
            val act = context as? android.app.Activity ?: return
            act.runOnUiThread {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    try {
                        act.startActivity(android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            android.net.Uri.parse("package:${act.packageName}")))
                    } catch (_: Exception) {
                        try {
                            act.startActivity(android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        } catch (_: Exception) {}
                    }
                } else {
                    act.requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 1005)
                }
            }
        } catch (_: Exception) {}
    }

    // ============ 权限（设置页手动授权入口，不再依赖特定操作触发） ============

    /** 查询权限状态：type = notification | storage | battery */
    @JavascriptInterface
    fun getPermissionStatus(type: String): String {
        // 未知类型要明确报错：原实现落到 else->false，前端会把拼错的 type
        // 当成"权限未授予"并引导用户去授权一个不存在的权限
        if (type !in setOf("notification", "storage", "battery", "standby")) {
            return JSONObject().apply { put("code", -1); put("msg", "未知权限类型: $type") }.toString()
        }
        val granted = try {
            when (type) {
                "notification" -> {
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        androidx.core.content.ContextCompat.checkSelfPermission(
                            context, android.Manifest.permission.POST_NOTIFICATIONS) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                    } else true
                }
                "storage" -> {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        android.os.Environment.isExternalStorageManager()
                    } else true
                }
                "battery" -> {
                    val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
                    pm.isIgnoringBatteryOptimizations(context.packageName)
                }
                // 后台限制检测：RESTRICTED(45)/后者在 MIUI 上表现为"受限"，系统会主动清理与限制网络
                "standby" -> {
                    if (android.os.Build.VERSION.SDK_INT >= 28) {
                        val us = context.getSystemService(android.content.Context.USAGE_STATS_SERVICE)
                                as? android.app.usage.UsageStatsManager
                        val bucket = us?.appStandbyBucket ?: 10  // 10=ACTIVE 兜底视为正常
                        bucket != 45 && bucket != 5
                    } else true
                }
                else -> false
            }
        } catch (_: Exception) { false }
        return """{"code":1,"granted":$granted}"""
    }

    /** 手动触发授权：type = notification | storage | battery */
    @JavascriptInterface
    fun requestPermission(type: String) {
        try {
            val act = context as? android.app.Activity ?: return
            when (type) {
                "notification" -> act.runOnUiThread {
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                            act, android.Manifest.permission.POST_NOTIFICATIONS) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                        if (granted) return@runOnUiThread  // 已授权：JS 侧已先查状态并提示
                        val prefs = act.getSharedPreferences("ddtv_settings", android.content.Context.MODE_PRIVATE)
                        val asked = prefs.getBoolean("notif_asked", false)
                        if (asked && !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(
                                act, android.Manifest.permission.POST_NOTIFICATIONS)) {
                            // 拒绝过且系统不再弹窗（don't ask again）→ 引导去系统通知设置页
                            try {
                                act.startActivity(android.content.Intent(
                                    android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, act.packageName))
                            } catch (_: Exception) {}
                        } else {
                            prefs.edit().putBoolean("notif_asked", true).apply()
                            androidx.core.app.ActivityCompat.requestPermissions(
                                act, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1006)
                        }
                    }
                }
                "battery" -> act.runOnUiThread {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                        try {
                            act.startActivity(android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                android.net.Uri.parse("package:${act.packageName}")))
                        } catch (_: Exception) {
                            try {
                                act.startActivity(android.content.Intent(
                                    android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            } catch (_: Exception) {}
                        }
                    }
                }
                "storage" -> requestStoragePermission()
            }
        } catch (_: Exception) {}
    }

    /** 打开系统"应用详情/后台应用管理"界面（引导用户允许 DDTV 后台运行、自启动，防被系统杀进程） */
    /**
     * 用户主动「完全退出」：停止录制/听直播/弹幕/心跳/轮询 → 取消保活任务并停止前台服务 →
     * 置退出标记（保活不再拉起）→ 结束 Activity 并从最近任务移除。
     * 目的：让用户能真正关掉 App，不再长期占用后台。
     */
    @JavascriptInterface
    fun exitApp() {
        try {
            // 1) 停所有业务
            try { com.ddtv.app.core.LiveRecorder.stopAll() } catch (_: Exception) {}
            try { com.ddtv.app.core.ListenPlayer.stop() } catch (_: Exception) {}
            try { com.ddtv.app.core.ListenNotify.cancel() } catch (_: Exception) {}
            try { RoomManager.stopAllDanmaku() } catch (_: Exception) {}
            try { com.ddtv.app.core.WatchHeartbeat.stopAll() } catch (_: Exception) {}
            try { RoomManager.stopPolling() } catch (_: Exception) {}
            // 本地中继端点：accept 线程 + 15s 空闲检查 + 最长 6h 的僵连接，
            // 不停的话 Activity 销毁后仍常驻（中继的数据源已经 stopAll 了）
            try { com.ddtv.app.core.LiveStreamServer.stop() } catch (_: Exception) {}
            // 2) 取消保活并置退出标记（顺序：先标记，避免停止服务后被 Job 立刻拉起）
            com.ddtv.app.core.KeepAlive.markExited(context, true)
            com.ddtv.app.core.KeepAlive.cancel(context)
            // 3) 停止前台服务
            try { context.stopService(android.content.Intent(context, com.ddtv.app.LiveService::class.java)) } catch (_: Exception) {}
            // 4) 结束界面并从最近任务移除
            mainHandler.post {
                val act = context as? android.app.Activity ?: return@post
                if (android.os.Build.VERSION.SDK_INT >= 21) act.finishAndRemoveTask() else act.finish()
            }
        } catch (e: Exception) {
            Logger.w("Bridge", "退出失败: ${e.message}")
        }
    }

    @JavascriptInterface
    fun openAppBackgroundSettings(): String {
        return try {
            val intent = android.content.Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:${context.packageName}")
            ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
            """{"code":1,"msg":"已打开系统应用设置"}"""
        } catch (e: Exception) {
            errWith(e, "无法打开")
        }
    }



    /** 为录像文件生成同名 .srt 字幕（关联同目录弹幕 json，工具页用） */
    @JavascriptInterface
    fun exportDanmakuSrt(path: String, format: String?): String {
        if (!isRecordPath(path)) return """{"code":-1,"msg":"非法路径"}"""
        // 白名单：format 直接决定输出扩展名，未校验时会按任意串落盘
        val fmt = format?.lowercase()?.takeIf { it == "srt" || it == "ass" || it == "assdm" }
        return try {
            com.ddtv.app.core.DanmakuExport.exportForVideo(path, fmt)
        } catch (e: Exception) {
            errWith(e, "生成字幕失败")
        }
    }

    /** 扫描录制目录下所有 FLV，ffmpeg 校验损坏的自动加入修复队列（工具页"自动修复"用） */
    @JavascriptInterface
    fun scanAndRepairFlv(): String {
        // isPlayable 内部是同步 FFmpegKit.execute（整片解码），逐个跑会冻结 JS 线程数分钟。
        // 改为后台任务，进度经日志/修复任务事件回推，立即返回"已开始"。
        if (scanning) return """{"code":0,"msg":"已在扫描中，请稍候"}"""
        scanning = true
        Thread({
            try {
                val dir = com.ddtv.app.core.RoomManager.outputDir
                val flvs = ArrayList<java.io.File>()
                dir.walkTopDown()
                    .filter { it.isFile && it.extension.equals("flv", true) && !com.ddtv.app.core.LiveRecorder.isFileBeingRecorded(it.absolutePath) }
                    .forEach { flvs.add(it) }
                var broken = 0
                val toRepair = ArrayList<String>()
                flvs.forEachIndexed { i, f ->
                    if (!com.ddtv.app.core.FFmpegRepair.isPlayable(f.absolutePath)) { broken++; toRepair.add(f.absolutePath) }
                    if (i % 20 == 0) com.ddtv.app.core.Logger.i("Bridge", "扫描进度 ${i + 1}/${flvs.size}")
                }
                toRepair.forEach { path ->
                    // remux 的输出是 xxx.mp4：若同名产物已存在（上次进程中途被杀留下的
                    // 半截文件，或旧版本转出的坏文件），repairAsync 会因"目标存在"直接判完成，
                    // 坏文件永远修不掉。此时改用 repair 模式写 _repaired.mp4，绕过冲突且不覆盖原产物
                    val mp4 = java.io.File(com.ddtv.app.core.FFmpegRepair.outputFor(path, "remux"))
                    val mode = if (mp4.exists()) "repair" else "remux"
                    com.ddtv.app.core.RepairTaskManager.submit(path, mode)
                }
                val msg = "扫描完成：共 ${flvs.size} 个 FLV，损坏 $broken 个，已加入修复队列"
                com.ddtv.app.core.Logger.i("Bridge", msg)
                com.ddtv.app.core.RoomManager.pushToast(msg, "info")
            } catch (e: Exception) {
                com.ddtv.app.core.RoomManager.pushToast("扫描失败: ${e.message}", "err")
            } finally {
                scanning = false
            }
        }, "ScanFlv").apply { isDaemon = true; start() }
        return """{"code":1,"msg":"已开始后台扫描，完成后会提示"}"""
    }

    @Volatile private var scanning = false

    /** JS 侧调试日志统一写入运行日志（统一入口，不再散落在页面 DOM） */
    @JavascriptInterface
    fun logDebug(msg: String) {
        com.ddtv.app.core.Logger.i(0, "[JS] ${msg.take(300)}")
    }

    // ============ 日志保存/管理（BBDownAndroid 同款） ============

    /** 清空内存日志（文件日志保留） */
    @JavascriptInterface
    fun clearDebugLogs(): String {
        com.ddtv.app.core.Logger.clear()
        com.ddtv.app.core.Logger.i("Bridge", "内存日志已清空")
        return """{"code":1,"msg":"日志已清除"}"""
    }

    /** 保存调试日志到文件 → {path}（与崩溃日志同目录 logs/） */
    @JavascriptInterface
    fun saveLogsToFile(): String {
        return try {
            val logDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "logs").apply { mkdirs() }
            val timestamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.CHINA)
                .format(java.util.Date())
            val logFile = File(logDir, "ddtv_log_$timestamp.txt")
            com.ddtv.app.core.Logger.exportToFile(logFile)
            com.ddtv.app.core.Logger.i("Bridge", "日志已保存到: ${logFile.absolutePath} (共 ${com.ddtv.app.core.Logger.getCount()} 条)")
            JSONObject().apply {
                put("code", 1)
                put("msg", "日志已保存")
                put("path", logFile.absolutePath)
            }.toString()
        } catch (e: Exception) {
            com.ddtv.app.core.Logger.e("Bridge", "保存日志失败", e)
            errWith(e, "保存日志失败")
        }
    }

    /** 分享日志文件（系统分享面板） */
    @JavascriptInterface
    fun shareLogFile(path: String): String {
        if (!isLogPath(path)) return """{"code":-1,"msg":"非法路径"}"""
        return try {
            val file = File(path)
            if (!file.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "DDTV 调试日志")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "分享日志").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            """{"code":1,"msg":"ok"}"""
        } catch (e: Exception) {
            errWith(e, "分享失败")
        }
    }

    /** 崩溃日志列表 → [{filename,time,size,content,path}]（content 截断防卡顿） */
    @JavascriptInterface
    fun getCrashLogs(): String {
        return try {
            val arr = JSONArray()
            CrashHandler.getCrashLogs(context).forEach { f ->
                val j = JSONObject()
                j.put("filename", f.name)
                j.put("time", f.lastModified())
                j.put("size", f.length())
                j.put("path", f.absolutePath)
                val content = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
                j.put("content", content.take(3000))
                arr.put(j)
            }
            arr.toString()
        } catch (e: Exception) {
            "[]"
        }
    }

    /** 删除指定崩溃日志 */
    @JavascriptInterface
    fun deleteCrashLog(name: String): String {
        return if (CrashHandler.deleteCrashLog(context, name)) {
            com.ddtv.app.core.Logger.i("Bridge", "已删除崩溃日志: $name")
            """{"code":1,"msg":"已删除"}"""
        } else {
            """{"code":-1,"msg":"删除失败"}"""
        }
    }

    /** 清空全部崩溃日志 */
    @JavascriptInterface
    fun clearCrashLogs(): String {
        var n = 0
        CrashHandler.getCrashLogs(context).forEach { if (it.delete()) n++ }
        com.ddtv.app.core.Logger.i("Bridge", "已清除 $n 个崩溃日志")
        return """{"code":1,"msg":"已清除 $n 个崩溃日志"}"""
    }

    // ============ 历史日志文件（按天 ddtv_*.log，App 内管理页） ============

    /** 历史日志文件列表 → [{filename,size,time,path}]（ddtv_*.log 按天升序保留，7天轮转） */
    @JavascriptInterface
    fun getLogFiles(): String {
        return try {
            val dir = com.ddtv.app.core.Logger.logDir() ?: return "[]"
            val arr = JSONArray()
            dir.listFiles { f -> f.name.matches(Regex("ddtv_[0-9]+\\.log")) }
                ?.sortedByDescending { it.lastModified() }?.forEach { f ->
                    arr.put(JSONObject().apply {
                        put("filename", f.name)
                        put("size", f.length())
                        put("time", f.lastModified())
                        put("path", f.absolutePath)
                    })
                }
            arr.toString()
        } catch (e: Exception) { "[]" }
    }

    /** 读取历史日志文件内容（白名单防路径穿越；取前 60000 字符防卡顿） */
    @JavascriptInterface
    fun readLogFile(name: String): String {
        return try {
            if (!name.matches(Regex("ddtv_[0-9]+\\.log"))) return """{"code":-1,"msg":"非法文件名"}"""
            val dir = com.ddtv.app.core.Logger.logDir() ?: return """{"code":-1,"msg":"日志目录不存在"}"""
            val f = java.io.File(dir, name)
            if (!f.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
            JSONObject().apply {
                put("code", 1)
                put("filename", name)
                put("content", text.take(60000))
                put("path", f.absolutePath)
            }.toString()
        } catch (e: Exception) {
            errWith(e, "读取失败")
        }
    }

    /** 删除历史日志文件 */
    @JavascriptInterface
    fun deleteLogFile(name: String): String {
        return try {
            if (!name.matches(Regex("ddtv_[0-9]+\\.log"))) return """{"code":-1,"msg":"非法文件名"}"""
            val dir = com.ddtv.app.core.Logger.logDir() ?: return """{"code":-1,"msg":"日志目录不存在"}"""
            val f = java.io.File(dir, name)
            if (f.exists()) f.delete()
            com.ddtv.app.core.Logger.i("Bridge", "已删除历史日志: $name")
            """{"code":1,"msg":"已删除"}"""
        } catch (e: Exception) { errWith(e, "删除失败") }
    }

    // ============ 关注列表 ============

    /** 关注分组（异步：同步桥里发网络请求会抛 NetworkOnMainThreadException 并冻结 JS 线程） */
    @JavascriptInterface
    fun loadFollowGroups() {
        Thread({
            try {
                val arr = JSONArray()
                BiliLiveApi.getFollowGroups().forEach { g ->
                    arr.put(JSONObject().apply {
                        put("tagid", g.tagid)
                        put("name", g.name)
                        put("count", g.count)
                    })
                }
                pushToJs("""{"type":"follow_groups","groups":$arr}""")
            } catch (e: Exception) {
                pushToJs("""{"type":"follow_groups","groups":[]}""")
            }
        }, "FollowGroups").apply { isDaemon = true; start() }
    }

    /**
     * 异步加载关注列表（线程池执行，完成后 push follows_loaded 事件）。
     * 账号页入口：同步版 getFollowList 会在 WebView JS 线程上跑完整网络流程（全部分组+分页+实时状态），
     * 关注人数多时阻塞 JS 线程导致页面卡死——必须异步。
     */
    @JavascriptInterface
    fun loadFollows(tagid: Long, reqId: Long) {
        Thread({
            try {
                val uid = com.ddtv.app.core.AccountManager.account?.uid
                if (uid == null) {
                    pushToJs("""{"type":"follows_loaded","tagid":$tagid,"reqId":$reqId,"users":[]}""")
                    return@Thread
                }
                // tagid = -1 用缓存版（5 分钟内不重复全量拉取）
                val list = if (tagid == -1L) BiliLiveApi.getFollowAllCached(uid)
                    else BiliLiveApi.refreshLiveStatus(BiliLiveApi.getFollowList(uid, tagid, 1))
                val arr = JSONArray()
                list.forEach { u ->
                    arr.put(JSONObject().apply {
                        put("mid", u.mid)
                        put("uname", u.uname)
                        put("face", u.face)
                        put("liveStatus", u.liveStatus)
                        put("roomId", u.roomId)
                    })
                }
                pushToJs("""{"type":"follows_loaded","tagid":$tagid,"reqId":$reqId,"users":$arr}""")
            } catch (e: Exception) {
                pushToJs("""{"type":"follows_loaded","tagid":$tagid,"reqId":$reqId,"users":[]}""")
            }
        }, "LoadFollows").apply { isDaemon = true; start() }
    }

    @JavascriptInterface
    fun importFollows(midsJson: String): String {
        return try {
            val arr = JSONArray(midsJson)
            if (arr.length() == 0) return """{"code":-1,"msg":"未勾选用户"}"""
            Thread({
                // 线程体必须自带 try：addRoomsBatch 内部有网络/串行化操作，
                // 异常穿出 Thread.run 会直接崩进程，且 UI 永远停在"导入中…"
                try {
                    // 兼容旧格式（纯 mid 数字数组）与新格式（[{mid, roomId}]，直播中的 UP 带房间号）
                    val first = arr.opt(0)
                    if (first is Number) {
                        val uids = mutableListOf<Long>()
                        for (i in 0 until arr.length()) {
                            val v = arr.optLong(i)
                            if (v > 0L) uids.add(v)   // optLong 对非数字返回 0，过滤避免加出 uid=0 的房间
                        }
                        val added = RoomManager.addRoomsBatch(uids)
                        pushLog(0, "info", "关注导入完成，新增 $added 个房间")
                    } else {
                        val items = mutableListOf<Pair<Long, Long>>()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val mid = o.optLong("mid")
                            if (mid > 0L) items.add(mid to o.optLong("roomId"))
                        }
                        val added = RoomManager.addRoomsBatchWithRoomIds(items)
                        pushLog(0, "info", "关注导入完成，新增 $added 个房间")
                    }
                    pushToJs("""{"type":"rooms_changed"}""")
                } catch (e: Exception) {
                    pushLog(0, "err", "关注导入失败: ${e.message}")
                    pushToJs("""{"type":"toast","msg":"关注导入失败: ${e.message ?: "未知错误"}","level":"err"}""")
                }
            }, "ImportFollow").start()
            """{"code":1,"msg":"导入中…"}"""
        } catch (e: Exception) {
            err(e)
        }
    }

    // ============ 日志 ============

    @JavascriptInterface
    fun getLogs(limit: Int): String {
        val arr = JSONArray()
        com.ddtv.app.core.Logger.recent(limit).forEach { l ->
            arr.put(JSONObject().apply {
                put("roomId", l.roomId)
                put("level", l.level)
                put("msg", l.msg)
                put("time", l.time)
            })
        }
        return arr.toString()
    }

    // ============ 序列化 ============

    private fun roomToJson(card: com.ddtv.app.core.RoomCard): JSONObject {
        return JSONObject().apply {
            put("roomId", card.roomId)
            put("shortId", card.shortId)
            put("uid", card.uid)
            put("name", card.name)
            put("face", coverImage(card.face))
            put("sign", card.sign)
            put("title", card.title)
            put("cover", coverImage(card.cover))
            put("liveStatus", card.liveStatus)
            put("liveTime", card.liveTime)
            put("areaName", card.areaName)
            put("popularity", card.popularity)
            put("autoRecord", card.autoRecord)
            put("quality", card.quality)
            put("danmakuOpen", card.danmakuOpen)
            put("remind", card.remind)
            put("audioOnly", card.audioOnly)
            put("voiceRoom", card.voiceRoom)
            put("cutSeconds", card.cutSeconds)
            put("cutSizeMB", card.cutSizeMB)
            put("recState", card.recState)
            put("recMode", card.recMode)
            put("recFile", card.recFile)
            put("recSize", card.recSize)
            put("recSpeed", card.recSpeed)
            put("recStartTime", card.recStartTime)
            put("livePopularity", card.livePopularity)
            put("danmakuCount", card.danmakuCount)
            put("lastError", card.lastError)
            put("files", JSONArray(card.files))
        }
    }

    private fun danmakuToJson(item: com.ddtv.app.core.DanmakuItem): JSONObject {
        return JSONObject().apply {
            put("roomId", item.roomId)
            put("type", item.type)
            put("user", item.user)
            put("uid", item.uid)
            put("content", item.content)
            put("time", item.time)
            put("color", item.color)
            put("extra", item.extra)
        }
    }

    // ============ 原生 → JS 推送 ============

    fun pushToJs(payload: String) {
        // payload 作为 JS 源码执行：手工拼 JSON 若含换行/U+2028/U+2029 会变成语法错误
        //（事件静默丢失），也能构造注入。统一兜底转义；调用方优先用 JSONObject 重载。
        val safe = payload
            .replace(String(Character.toChars(0x2028)), "\\u2028")
            .replace(String(Character.toChars(0x2029)), "\\u2029")
        webView.post {
            mainThreadTick = System.currentTimeMillis()
            try {
                webView.evaluateJavascript(
                    "window.onNativeEvent && window.onNativeEvent($safe)", null
                )
            } catch (e: Exception) {
                Logger.w("Bridge", "JS推送失败: ${e.message}")
            }
        }
    }

    /** 推事件给 JS：JSONObject 重载，从 API 层杜绝手工拼 JSON（含未转义的换行/引号）。 */
    fun pushToJs(event: JSONObject) = pushToJs(event.toString())

    /**
     * 释放桥持有的全局监听器与 WebView 引用。
     * 这三个 listener 是单槽 @Volatile var，捕获了 this（含 WebView）。Activity 重建后
     * 单例仍存活 → 每次事件都 pushToJs 到已销毁的 WebView（抛异常 + 整条 WebView 泄漏）。
     */
    fun release() {
        // 先置位再中断：两个守护线程的 while 条件依赖它，interrupt 用于打断 sleep
        released = true
        try { jsProbeThread?.interrupt() } catch (_: Exception) {}
        try { watchdogThread?.interrupt() } catch (_: Exception) {}
        // 判等清空：新实例可能已注册，无条件置 null 会抹掉它的监听
        try { if (com.ddtv.app.core.RepairTaskManager.listener === myRepairListener) com.ddtv.app.core.RepairTaskManager.listener = null } catch (_: Exception) {}
        try { if (com.ddtv.app.core.RoomManager.toastListener === myToastListener) com.ddtv.app.core.RoomManager.toastListener = null } catch (_: Exception) {}
        try { if (com.ddtv.app.core.ListenPlayer.listener === myListenListener) com.ddtv.app.core.ListenPlayer.listener = null } catch (_: Exception) {}
        danmakuQueue.clear()
    }

    fun pushRoomsChanged() = pushToJs("""{"type":"rooms_changed"}""")
    fun pushRoomUpdate(roomId: Long) = pushToJs("""{"type":"room_update","roomId":$roomId}""")

    // ============ 弹幕批量推送 ============
    // 大直播间弹幕风暴下逐条 pushToJs 会让主线程被 evaluateJavascript 淹没
    // (点击无响应 + ANR);按 300ms 窗口合并成数组一次推送。
    private val danmakuQueue = java.util.concurrent.ConcurrentLinkedQueue<com.ddtv.app.core.DanmakuItem>()
    private val danmakuFlushLock = Any()
    private var danmakuFlushScheduled = false

    fun pushDanmaku(item: com.ddtv.app.core.DanmakuItem) {
        danmakuQueue.add(item)
        // 入队侧硬上限：flush 由 webView.postDelayed 调度，WebView 被后台冻结时 post 不执行，
        // 队列只增不减（大直播间 50~200 条/秒，几分钟就是上万条）。与弹幕缓冲同口径 2000。
        if (danmakuQueue.size > 2000) {
            var dropped = 0
            while (danmakuQueue.size > 2000) { danmakuQueue.poll() ?: break; dropped++ }
            if (dropped > 0) Logger.d("Bridge", "弹幕推送队列超限，丢弃最旧 $dropped 条")
        }
        val shouldSchedule = synchronized(danmakuFlushLock) {
            if (danmakuFlushScheduled) false else { danmakuFlushScheduled = true; true }
        }
        // 主线程繁忙时拉大批量窗口(2s),恢复后回缩 300ms
        val window = if (mainBusy) 2000L else 300L
        if (shouldSchedule) webView.postDelayed({ flushDanmaku() }, window)
    }

    private fun flushDanmaku() {
        synchronized(danmakuFlushLock) { danmakuFlushScheduled = false }
        if (danmakuQueue.isEmpty()) return
        val batch = ArrayList<com.ddtv.app.core.DanmakuItem>(danmakuQueue.size)
        while (true) { danmakuQueue.poll()?.let { batch.add(it) } ?: break }
        // 单批上限 500(与弹幕面板 DOM 上限一致),超出丢弃最旧,避免超大 JSON 卡主线程
        if (batch.size > 500) {
            val drop = batch.size - 500
            repeat(drop) { batch.removeAt(0) }
            Logger.d("Bridge", "弹幕单批超限,丢弃最旧 $drop 条")
        }
        val arr = JSONArray()
        batch.forEach { arr.put(danmakuToJson(it)) }
        pushToJs("""{"type":"danmaku","items":$arr}""")
    }

    fun pushDanmakuStatus(roomId: Long, connected: Boolean, msg: String) = pushToJs(
        JSONObject().apply {
            put("type", "danmaku_status")
            put("roomId", roomId)
            put("connected", connected)
            put("msg", msg)
        }.toString())
    fun pushLog(roomId: Long, level: String, msg: String) = pushToJs(
        JSONObject().apply {
            put("type", "log")
            put("roomId", roomId)
            put("level", level)
            put("msg", msg)
        }.toString()
    )
    fun pushAccount() = pushToJs("""{"type":"account_changed"}""")
    fun pushQrcode(imageData: String?, message: String) = pushToJs(
        JSONObject().apply {
            put("type", "qrcode")
            put("image", imageData ?: "")
            put("message", message)
        }.toString()
    )
}
