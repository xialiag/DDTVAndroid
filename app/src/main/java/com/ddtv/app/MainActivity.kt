package com.ddtv.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.ddtv.app.core.AccountManager
import com.ddtv.app.core.DanmakuItem
import com.ddtv.app.core.DebugServer
import com.ddtv.app.core.FFmpegRemux
import com.ddtv.app.core.FFmpegRepair
import com.ddtv.app.core.LiveRecorder
import com.ddtv.app.core.Logger
import com.ddtv.app.core.RoomManager

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var bridge: DDTVBridge

    companion object {
        /** FFmpeg 版本日志进程级只打一次（Activity 重建不重复刷） */
        private val ffmpegVersionLogged = java.util.concurrent.atomic.AtomicBoolean(false)
        /** 进程级一次性补传修守卫：Activity 被系统重建（onCreate 重跑）时不重复扫描/提交 */
        private val pendingRecoveryDone = java.util.concurrent.atomic.AtomicBoolean(false)

        private const val REQ_NOTIFICATION = 1003
        private const val REQ_BATTERY = 1004

        /** SAF 文件选择回调（修复工具等用）：把选中的文件复制到应用私有目录并回调 JS */
        @Volatile var filePickCallback: ((String?) -> Unit)? = null

        @Volatile private var filePickerLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>>? = null
        /** 由 Activity 注册 SAF launcher（onCreate 中调用） */
        fun registerFilePicker(launcher: androidx.activity.result.ActivityResultLauncher<Array<String>>) {
            filePickerLauncher = launcher
        }

        /** 打开系统文件选择器（Bridge 调用） */
        fun pickFileFromSystem(mimeType: String) {
            filePickerLauncher?.launch(arrayOf(mimeType.ifBlank { "*/*" }))
        }

    }

    /** SAF 文件选择（OpenDocument，用户可从文件管理器/最近/下载等选任意文件） */
    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) {
            filePickCallback?.invoke(null)
            return@registerForActivityResult
        }
        try {
            // 复制到应用私有目录（FFmpegKit 需要真实文件路径，且避免长期持 URI 权限）
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
        Thread({
            var copied: String? = null
            try {
                val displayName = queryDisplayName(uri) ?: "picked_${System.currentTimeMillis()}"
                val ext = displayName.substringAfterLast('.', "mp4")
                val dest = java.io.File(cacheDir, "picked_${System.currentTimeMillis()}.$ext")
                contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                copied = dest.absolutePath
                Logger.i("Bridge", "SAF 文件已复制: $copied")
            } catch (e: Exception) {
                Logger.w("Bridge", "SAF 文件复制失败: ${e.message}")
            }
            runOnUiThread { filePickCallback?.invoke(copied) }
        }, "SafCopy").apply { isDaemon = true; start() }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        } catch (_: Exception) { null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = Color.parseColor("#1E1E1E")

        // 初始化核心
        // Logger 必须最先 init：RoomManager.init 内部就会打"加载房间 N 个"等日志，
        // 晚于它初始化会让这些早期日志因 appContext==null 而丢失（文件里缺前几条）。
        Logger.init(this)
        RoomManager.init(this)
        com.ddtv.app.core.CoverCache.init(this)
        AccountManager.init(this)
        // 全局崩溃捕获（BBDownAndroid 同款：崩溃日志写 logs/crash_*.txt，DebugServer/设置页可查看）
        CrashHandler.install(this)
        // 调试服务器默认关闭，设置页可开启（默认关避免局域网他人访问）
        if (RoomManager.settings.debugServer) DebugServer.start(allowLan = true)

        // 注册 SAF 文件选择器（修复工具用）
        MainActivity.registerFilePicker(filePicker)

        // 先建 WebView 与桥（setupWebView 内部依赖 bridge，顺序不能反）
        setupWebView()
        bridge = DDTVBridge(this, webView)
        webView.addJavascriptInterface(bridge, "AndroidBridge")
        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")

        uiAccountListener = object : AccountManager.Listener {
            // uid 去重:AccountInit 启动恢复时会激活登录态 + 末尾"补一次通知"两次回调,
            // 后者仅用于刷新 UI 资料,不应重复提示"登录成功"(此前启动时日志出现两条)
            private var lastLoginPushUid = -1L
            override fun onLoginStateChanged(account: com.ddtv.app.core.AccountInfo?) {
                bridge.pushAccount()
                if (account != null) {
                    if (account.uid != lastLoginPushUid) {
                        lastLoginPushUid = account.uid
                        bridge.pushLog(0, "info", "登录成功: ${account.uname}")
                    }
                } else {
                    lastLoginPushUid = -1L
                }
            }
            override fun onQrcodeUpdated(imageData: String?, message: String) {
                bridge.pushQrcode(imageData, message)
            }
        }

        // 挂接事件 → JS
        RoomManager.addListener(uiRoomListener)
        LiveRecorder.addListener(uiRecorderListener)
        uiLoggerListener = object : Logger.Listener {
            override fun onLog(line: Logger.LogLine) {
                bridge.pushLog(line.roomId, line.level, line.msg)
            }
        }

        // 恢复上次未完成的修复任务（中断的修复自动继续）
        try { com.ddtv.app.core.RepairTaskManager.restorePending(this) } catch (_: Exception) {}

        // 打开 App = 用户未退出：清除退出标记并确保保活任务在位，然后启动前台服务。
        // 只在冷启动清：finishAndRemoveTask 之后 Activity 可能仍被系统重建
        // （MY_PACKAGE_REPLACED/通知 PendingIntent），此时清标记会让退出意图被静默抹掉
        if (savedInstanceState == null) com.ddtv.app.core.KeepAlive.markExited(this, false)
        if (RoomManager.settings.keepAliveJob) com.ddtv.app.core.KeepAlive.schedule(this) else com.ddtv.app.core.KeepAlive.cancel(this)
        startService(Intent(this, LiveService::class.java))

        // 补提取/补转封装/补弹幕存档：进程级只做一次。
        // Activity 每被系统重建一次 onCreate 就重跑一轮：remuxPendingFlvs 没有
        // 节流（extractPending 有 60s 节流），recoverDanmakuJsonl 是整目录 walk，
        // 重建频繁时（多窗口/低内存回收）会反复扫描并重复提交修复任务。
        if (pendingRecoveryDone.compareAndSet(false, true)) {
            // 补提取：audioOnly 房间残留的未提取音频（进程被杀等场景），后台静默执行
            com.ddtv.app.core.LiveRecorder.extractPendingAudioFiles()
            // 补转封装：意外退出/中断残留的 flv(应转 mp4 未转)，后台静默补转
            com.ddtv.app.core.LiveRecorder.remuxPendingFlvs()
            // 补弹幕存档：异常退出残留的实时流水 jsonl(无正式 .json)读回生成存档
            com.ddtv.app.core.RoomManager.recoverDanmakuJsonl()
        }

        // 启动时打印 ffmpeg 引擎版本（调试日志：确认打包的是 v8 还是 v6）
        // 进程级只打一次：Activity 被系统重建(onCreate 重跑)时不再重复刷日志
        Thread({
            try {
                if (ffmpegVersionLogged.compareAndSet(false, true)) {
                    // 用 FFmpegKitConfig 直读运行时版本（BBDownAndroid 同款 API）；execute("-version") 解析输出在部分构建下为空
                    val ff = com.arthenica.ffmpegkit.FFmpegKitConfig.getFFmpegVersion()
                    val kit = com.arthenica.ffmpegkit.FFmpegKitConfig.getVersion()
                    Logger.i("FFmpeg", "FFmpeg $ff (kit $kit)")
                }
            } catch (e: Exception) {
                Logger.w("FFmpeg", "获取 ffmpeg 版本失败: ${e.message}")
            }
        }, "FfmpegVersion").apply { isDaemon = true; start() }

        // 启动后自动检查更新（需已配置 GitHub 仓库且开启开关；等 WebView 就绪再推事件，静默模式：有新版本才提示）
        webView.postDelayed({
            val s = RoomManager.settings
            if (s.autoUpdate && s.updateRepo.isNotBlank()) {
                bridge.checkUpdate(s.updateRepo, true)
            }
        }, 5000)

        // 返回键：先交 JS 处理应用内导航（弹层→菜单→管理模式→二级页返回），
        // JS 返回 false 表示已到主界面无可返回，此时才退出应用
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("(window.__back ? (window.__back() ? '1' : '0') : '0')") { r ->
                    if (r?.trim() != "\"1\"") finish()
                }
            }
        })
    }

    private val uiRoomListener = object : RoomManager.Listener {
        override fun onRoomsChanged() = bridge.pushRoomsChanged()
        override fun onRoomUpdate(roomId: Long) = bridge.pushRoomUpdate(roomId)
        override fun onLiveStart(roomId: Long) {
            bridge.pushRoomUpdate(roomId)
            // "检测到开播" 已由 RoomManager.notifyLog → onLog 推送,这里不重复
        }
        override fun onLiveEnd(roomId: Long) {
            bridge.pushRoomUpdate(roomId)
            // "直播结束" 日志已由 RoomManager.notifyLog → onLog 推送一次,这里不重复
        }
        override fun onDanmakuEvent(item: DanmakuItem) = bridge.pushDanmaku(item)
        override fun onDanmakuStatus(roomId: Long, connected: Boolean, msg: String) = bridge.pushDanmakuStatus(roomId, connected, msg)
        override fun onLog(roomId: Long, level: String, msg: String) = bridge.pushLog(roomId, level, msg)
        override fun onHeartbeatLog(msg: String) = bridge.pushLog(0, "info", msg)
    }

    private val lastProgressPush = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    // onDestroy 判等清空用：Android 不保证旧实例 destroy 早于新实例 create，
    // 无条件置 null 会抹掉新实例刚注册的 listener
    private var uiLoggerListener: Logger.Listener? = null
    private var uiAccountListener: AccountManager.Listener? = null

    private val uiRecorderListener = object : LiveRecorder.Listener {
        override fun onStateChange(roomId: Long, state: String, file: String) {
            bridge.pushRoomUpdate(roomId)
            bridge.pushLog(roomId, "info", when (state) {
                "recording" -> "开始录制: ${file.substringAfterLast('/')}"
                "idle" -> "录制已停止"
                else -> state
            })
        }
        override fun onProgress(roomId: Long, size: Long, speed: Long) {
            // 每读块触发,节流到 1 秒 1 次,否则主线程被 evaluateJavascript 淹没(ANR)
            val now = System.currentTimeMillis()
            if (now - (lastProgressPush[roomId] ?: 0L) >= 1000) {
                lastProgressPush[roomId] = now
                bridge.pushRoomUpdate(roomId)
            }
        }
        override fun onSegmentEnd(roomId: Long, file: String) {
            bridge.pushRoomUpdate(roomId)
            bridge.pushLog(roomId, "info", "分段完成: ${file.substringAfterLast('/')}")
        }
        override fun onLiveEnded(roomId: Long, files: List<String>, reason: String) {
            bridge.pushRoomUpdate(roomId)
            bridge.pushLog(roomId, "info", "本次直播共录制 ${files.size} 个文件")
            // 录制历史（对应原版 RecEndEvent + HistoryPage）
            RoomManager.getRoom(roomId)?.let { card ->
                RoomManager.recordHistory(card, files)
                // 录制结束统一落盘弹幕/礼物：覆盖"手动停止录制仍在直播"场景（下播分支亦落盘，内容不丢）
                RoomManager.saveDanmakuFile(card)
            }
            // 直播结束 → 转封装/修复（flv 优先 remux，mp4 直接 repair 修截断尾部）
            if (RoomManager.settings.remuxAfterLive) {
                // 仅录音频模式（含语音房）：段结束已提取 m4a；残留 flv 是提取失败品，不再转无视频流的 mp4
                val audioOnly = RoomManager.getRoom(roomId)?.effectiveAudioOnly == true
                // 统一交给 RepairTaskManager（单消费者串行队列）：
                // 原实现"一文件一线程"在分段录制(10+ 段)+多房间同播时会同时拉起十几个 FFmpeg
                // 会话，内存/CPU 打满导致系统杀进程（本项目"卡顿闪退"的已知机理）。
                files.filter { !(audioOnly && it.endsWith(".flv")) }.forEach { f ->
                    com.ddtv.app.core.RepairTaskManager.submit(
                        f, if (f.endsWith(".flv")) "remux" else "repair"
                    )
                }
            }
        }
        override fun onError(roomId: Long, error: String) {
            bridge.pushLog(roomId, "error", "录制错误: $error")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView = WebView(this)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true   // 加载 assets 需要
            // 封面/缩略图全部是 FileProvider 的 content:// URI（CoverCache.uriFor），
            // 关掉 contentAccess 会让所有本地图片变成空白 —— 前端看起来就像"改坏了"。
            // 所以 content:// 必须允许；只收紧 JS 侧的 file:// 跨源读取。
            allowContentAccess = true
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            setSupportZoom(false)
            builtInZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            // 页面全部来自 assets(file://)，不存在需要放行的 https→http 混合内容；
            // 默认的 ALWAYS_ALLOW 只是白开一个降级面
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        // addJavascriptInterface 与 loadUrl 在 onCreate 中 bridge 赋值后调用
        webView.webViewClient = object : WebViewClient() {
            // 弹幕/错误文案全部经过 esc，理论上不会渲染出 <a>；但一旦出现（或注入成功），
            // 默认行为会把 WebView 导航到外站，用户看到的是一个没有返回键的空白页。
            // 只允许 file:// 与 about: 的站内导航，其余交给系统浏览器（或不处理）。
            override fun shouldOverrideUrlLoading(view: WebView?, req: android.webkit.WebResourceRequest?): Boolean {
                val u = req?.url?.toString() ?: return true
                if (u.startsWith("file://") || u.startsWith("about:")) return false
                try {
                    startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u)))
                } catch (_: Exception) {}
                return true
            }
        }
        webView.webChromeClient = WebChromeClient()
    }

    private var permissionRequested = false

    override fun onResume() {
        super.onResume()
        // 可见性同步：onStart 已调用一次，这里再调一次是幂等的。
        // singleTask + 桌面图标复用时，某些 ROM 只走 onNewIntent→onResume，
        // 若 appVisible 停留在 false，看门狗会直接 continue → JS 卡死自愈失效。
        bridge.onAppVisible()
        // 重新应用屏幕常亮：部分 ROM 在切后台/回前台后可能丢失窗口 flag
        bridge.reapplyKeepScreenOn()
        if (!permissionRequested) {
            permissionRequested = true
            // onCreate 里 Activity 尚未 resume 时 requestPermissions 会被部分 ROM 静默丢弃，
            // 移到首次 onResume 再弹；电池豁免设置页延后，避免抢焦点把通知授权弹窗顶掉
            requestNotificationPermission()
            webView.postDelayed({ requestBatteryExemption() }, 2500)
        }
    }

    override fun onStart() {
        super.onStart()
        // 前台可见：恢复 JS 无响应检测（重置探针 grace，避免后台冻结后一回来就误判 reload）
        bridge.onAppVisible()
    }

    override fun onStop() {
        super.onStop()
        // 后台不可见：暂停 JS 无响应检测与 reload（国产 ROM 后台冻结 WebView 时探针必然无响应，
        // 此前导致无效 reload 刷屏且 reload 本身在后台也不生效）
        bridge.onAppHidden()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                getSharedPreferences("ddtv_settings", Context.MODE_PRIVATE)
                    .edit().putBoolean("notif_asked", true).apply()
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATION)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATION) {
            Logger.i("Perm", "通知权限: " + if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) "已授予" else "被拒绝")
        }
    }

    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val prefs = getSharedPreferences("ddtv_settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("batteryExemptAsked", false)) return
        prefs.edit().putBoolean("batteryExemptAsked", true).apply()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                ))
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        // 录制需要后台持续，服务独立于 Activity 生命周期
        // 保存未完成的修复任务：退出后下次启动自动继续（running 的半成品输出会被重跑覆盖）
        try { com.ddtv.app.core.RepairTaskManager.persistPending(this) } catch (_: Exception) {}
        // 解除监听：RoomManager/LiveRecorder/Logger 都是静态 object，不移除会永久持有
        // 本 Activity（整个 View 树）→ 内存泄漏，且重建后旧实例仍收事件（重复回调）。
        try { RoomManager.removeListener(uiRoomListener) } catch (_: Exception) {}
        try { LiveRecorder.removeListener(uiRecorderListener) } catch (_: Exception) {}
        // 单槽 listener 用"持有者判等"清空：Android 不保证旧实例的 onDestroy 早于
        // 新实例的 onCreate（配置重建/多窗口/ROM 差异），若新实例已注册而旧实例再走
        // onDestroy，无条件置 null 会把新实例的 listener 抹掉 → 日志/账号推送静默中断
        if (Logger.listener === uiLoggerListener) Logger.listener = null
        // AccountManager 的 listener 同样捕获了 this（含 WebView）：单槽 var 不清会让
        // 旧 Activity 永不回收，且旧实例仍会向已销毁的 WebView 推登录/二维码事件
        try { if (com.ddtv.app.core.AccountManager.listener === uiAccountListener) com.ddtv.app.core.AccountManager.listener = null } catch (_: Exception) {}
        // SAF 选择结果回调是静态单槽且捕获本实例的 bridge（→WebView）：
        // 不清的话旧实例永不回收，且选择器结果回来会把路径推给已销毁的 WebView
        try { if (filePickCallback != null) filePickCallback = null } catch (_: Exception) {}
        // 释放桥的全局监听器（单槽 var 捕获 WebView），再销毁 WebView：
        // 否则残留 lambda 会持续向已销毁的 WebView 推事件（异常 + 整条 WebView 泄漏）
        try { bridge.release() } catch (_: Exception) {}
        try {
            webView.removeJavascriptInterface("AndroidBridge")
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.removeAllViews()
            webView.destroy()
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
