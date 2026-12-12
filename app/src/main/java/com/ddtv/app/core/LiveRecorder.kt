package com.ddtv.app.core

import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 直播录制引擎（移植 DDTV Core/RuntimeObject/Download/FLV.cs + HLS.cs + Basics.cs）
 *
 * 录制模式（对应 DDTV RecordingMode）：
 *  - auto：HLS(fmp4) 优先，无 HLS 流时降级 FLV
 *  - flv：仅 FLV（http_stream+flv+avc 直连流）
 *  - hls：仅 HLS（http_hls+fmp4+avc 分片下载）
 *
 * 特性：
 *  - FLV 断流重试 3 次（2s/4s/8s 指数退避），重试前重新获取流地址
 *  - HLS 增量拉取 m3u8 分片，支持二级 m3u8、ENDLIST 收尾
 *  - 分割：标题变化 / 按时长 / 按大小（房间级优先，全局兜底）
 *  - 主播重推流（live_time 变化）自动切分
 *  - 断点续写 Append 模式；结束后按阈值清理小文件
 *  - 可选保存封面 cover.jpg（每段录制开始时）
 */
object LiveRecorder {

    interface Listener {
        fun onStateChange(roomId: Long, state: String, file: String)
        fun onProgress(roomId: Long, size: Long, speed: Long)
        fun onSegmentEnd(roomId: Long, file: String)
        fun onLiveEnded(roomId: Long, files: List<String>, reason: String)
        fun onError(roomId: Long, error: String)
    }

    @Volatile var listener: Listener? = null
        set(value) {
            synchronized(listeners) {
                field?.let { listeners.remove(it) }
                field = value
                value?.let { listeners.add(it) }
            }
        }

    private val listeners = mutableListOf<Listener>()

    /** 多监听器注册 */
    fun addListener(l: Listener) {
        synchronized(listeners) { listeners.add(l) }
        // 补发 UI 重建期间缓存的结束事件（否则那一段录制会无历史/无转封装）
        if (pendingEnds.isNotEmpty()) {
            val snapshot = pendingEnds.toMap()
            pendingEnds.clear()
            snapshot.forEach { (roomId, v) ->
                try { l.onLiveEnded(roomId, v.first, v.second) } catch (_: Exception) {}
            }
            if (snapshot.isNotEmpty()) {
                Logger.i("Recorder", "补发 ${snapshot.size} 条缓存的录制结束事件")
            }
        }
    }

    fun removeListener(l: Listener) {
        synchronized(listeners) { listeners.remove(l) }
    }

    private fun notifyStateChange(roomId: Long, state: String, file: String) =
        synchronized(listeners) { listeners.toList() }.forEach { it.onStateChange(roomId, state, file) }

    // 进度推送节流：最多每 500ms 推一次，避免高频 read 循环把 WebView/主线程打满
    private val lastProgressPush = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    private fun notifyProgress(roomId: Long, size: Long, speed: Long) {
        val now = System.currentTimeMillis()
        val last = lastProgressPush[roomId] ?: 0L
        if (now - last < 500) return
        lastProgressPush[roomId] = now
        synchronized(listeners) { listeners.toList() }.forEach { it.onProgress(roomId, size, speed) }
    }
    private fun notifySegmentEnd(roomId: Long, file: String) =
        synchronized(listeners) { listeners.toList() }.forEach { it.onSegmentEnd(roomId, file) }
    private fun notifyLiveEnded(roomId: Long, files: List<String>, reason: String) =
        synchronized(listeners) { listeners.toList() }.forEach { it.onLiveEnded(roomId, files, reason) }

    /**
     * 无监听者期间产生的结束事件：Activity 销毁（listener 被摘除）时录制线程可能仍在收尾，
     * 若此时就 consumeHadProduct 并 notify（列表为空），历史/弹幕存档/转封装会被**永久丢弃**
     * —— CAS 已消费，重建的 Activity 再也收不到。这里先缓存，等 addListener 时补发。
     */
    private val pendingEnds = java.util.concurrent.ConcurrentHashMap<Long, Pair<List<String>, String>>()

    /** 有产物才通知；无监听者时缓存待补发（不消费 hadProduct 语义由 CAS 在补发时完成） */
    private fun notifyLiveEndedIfProduct(task: RecTask, files: List<String>, reason: String) {
        if (!task.hadProduct) return
        val snapshot = synchronized(listeners) { listeners.toList() }
        if (snapshot.isEmpty()) {
            Logger.w("Recorder", "结束事件暂无监听者（UI 重建中），缓存待补发 room=${task.card.roomId}")
            pendingEnds[task.card.roomId] = files to reason
            return
        }
        if (!task.consumeHadProduct()) {
            // 产物已被别的路径消费（例如本会话早先缓存过 pendingEnds、
            // 重建后的 Activity 已通过 addListener 补发过）。顺手清掉残留，
            // 否则下次 addListener 会把它当成新事件再补发一次 → 历史重复 + 修复任务重跑
            pendingEnds.remove(task.card.roomId)
            return
        }
        pendingEnds.remove(task.card.roomId)
        snapshot.forEach { it.onLiveEnded(task.card.roomId, files, reason) }
    }
    private fun notifyError(roomId: Long, error: String) =
        synchronized(listeners) { listeners.toList() }.forEach { it.onError(roomId, error) }

    /** 房间被删除时清理按房间记录的节流表（否则长期增删房间会留下残留键） */
    fun forgetRoom(roomId: Long) {
        lastProgressPush.remove(roomId)
        pendingEnds.remove(roomId)
    }

    @Volatile var outputRoot: File = File("")

    @Volatile var recordMode: String = "flv"
    @Volatile var flvAppendOnReconnect: Boolean = true
    @Volatile var splitByTitle: Boolean = false
    @Volatile var splitSeconds: Long = 0
    @Volatile var splitSizeMB: Long = 0
    @Volatile var minFileSizeMB: Long = 0
    @Volatile var remuxAfterLive: Boolean = true
    @Volatile var saveCover: Boolean = true

    fun applySettings(s: AppSettings) {
        recordMode = s.recordMode
        flvAppendOnReconnect = s.flvAppendOnReconnect
        splitByTitle = s.splitByTitle
        splitSeconds = s.splitSeconds
        splitSizeMB = s.splitSizeMB
        minFileSizeMB = s.minFileSizeMB
        remuxAfterLive = s.remuxAfterLive
        saveCover = s.saveCover
    }

    private val running = HashMap<Long, RecTask>()
    /**
     * 正在收尾（recordLoop 已结束、run() 的 finally 尚未完成）的房间。
     * stop() 只从 running 移除就返回，线程仍可能在 fixFlvTail/历史通知；
     * 此时立刻 start 新任务，run() 顶部的 card.files.clear() 会清掉旧段正在
     * 处理的文件记录 → 该段历史条目丢失。
     */
    private val finishing = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    class RecTask(val card: RoomCard) {
        val cancel = AtomicBoolean(false)
        @Volatile var thread: Thread? = null
        /** 当前活跃网络连接（stop 时断开以打断阻塞读流） */
        @Volatile var conn: HttpURLConnection? = null
        /** 断流重试计数（跨分段累计，避免每次分段重置导致无限重连） */
        @Volatile var retryCount = 0
        /** 最近一次分段结束时的 HTTP 状态码（0=非 HTTP 失败）：用于限制 4xx 的换线次数 */
        @Volatile var lastHttpCode = 0
        /** 连续 4xx 换线次数：4xx 不随分段重置，避免"线路 1→2→1→2"无限循环 */
        @Volatile var httpFailCount = 0
        /** 当前录制线路 URL（Listen 听直播据此选不同 CDN host 错开，避免同节点并发取流） */
        @Volatile var streamUrl: String = ""
        /** 本次录制会话是否曾产生过可用产物（分段被阈值删除后仍为 true，用于停止时判断是否要落历史/弹幕） */
        private val hadProductUsed = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile var hadProduct: Boolean = false

        /** 取用（并消费）"本会话有产物"标记：保证同一会话只通知一次结束事件 */
        fun consumeHadProduct(): Boolean {
            if (!hadProduct) return false
            return hadProductUsed.compareAndSet(false, true)
        }
    }

    /** 当前录制线路的 CDN host（听直播选线用）；未录制返回 null */
    fun currentStreamHost(roomId: Long): String? {
        val u = synchronized(running) { running[roomId]?.streamUrl } ?: return null
        return Regex("""^https?://([^/]+)""").find(u)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
    }

    /** 与其它访问点一致加锁：running 是普通 HashMap，无锁读可能撞上 put/remove 导致
     *  ConcurrentModificationException 或读到撕裂状态。 */
    fun isRecording(roomId: Long): Boolean = synchronized(running) { running.containsKey(roomId) }

    /** 判断文件是否正被某房间录制写入（修复/删除等操作必须避开，否则会打断录制） */
    fun isFileBeingRecorded(path: String): Boolean {
        // 路径口径必须与桥层 isRecordPath(canonicalPath) 一致：
        // /sdcard 与 /storage/emulated/0 是同一挂载的双入口，用户手输 /sdcard/... 时
        // absolutePath 比对会失配 → 正在录制的文件被判定"未录制"，可被删除/修复，
        // 修复成功后 repairDeleteSource 还会把正在写的源文件删掉（整段丢失）。
        val absolute = try { File(path).absolutePath } catch (_: Exception) { path }
        val canonical = try { File(path).canonicalPath } catch (_: Exception) { absolute }
        synchronized(running) {
            return running.values.any { t ->
                val rf = t.card.recFile
                if (rf.isEmpty()) return@any false
                if (rf == absolute || rf == canonical || rf == path) return@any true
                // 兜底：互相 canonical 化后比对（任一侧可能是 /sdcard 写法）
                val rfCanon = try { File(rf).canonicalPath } catch (_: Exception) { rf }
                rfCanon == canonical
            }
        }
    }

    /**
     * 当前"有打开文件句柄"的房间集合：目录迁移/文件修复必须避开的真正判据。
     * 与 isRecording 的区别：录制线程可能在两段之间的取流等待期（无句柄），
     * 此时迁移目录是安全的；反之异常路径下 running 已清但句柄未关时，迁移会毁数据。
     */
    private val openSegments = java.util.Collections.synchronizedSet(HashSet<Long>())

    fun markSegmentOpen(roomId: Long) { openSegments.add(roomId) }

    fun markSegmentClosed(roomId: Long) { openSegments.remove(roomId) }

    fun hasOpenSegment(roomId: Long): Boolean = openSegments.contains(roomId)

    /**
     * 该房间当前是否可复用录制流（听直播的前提：中继只支持 FLV 字节流）。
     *
     * 除了 recMode=="flv"，还必须确认中继确有会话：HLS 段开始时会对该房间调
     * LiveStreamRelay.end()，而 recMode 直到 hlsSegment 内部才被改成 "hls" ——
     * 这中间的窗口里若用户点"听直播"，只判 recMode 会走复用分支，结果
     * waitForStream 白等 15 秒才 503（用户看到"连接中…"十几秒）。
     */
    fun isFlvRecording(roomId: Long): Boolean =
        synchronized(running) { running[roomId]?.card?.recMode == "flv" } && LiveStreamRelay.hasData(roomId)

    /** 记录本次会话已产生可用产物（分段被阈值删除不影响该标记） */
    private fun markHadProduct(roomId: Long) {
        synchronized(running) { running[roomId]?.hadProduct = true }
    }

    /** 房间当前是否在录制（Listen 在线听直播取流时据此错开线路，避免同一直播间并发取流被 B 站限流 403） */
    fun isRecordingRoom(roomId: Long): Boolean = synchronized(running) { running.containsKey(roomId) }

    @Volatile private var lastBackfillAt = 0L

    /**
     * 启动时/录制结束后补提取：audioOnly 房间目录里残留的未提取音频（进程被杀/重启导致收尾未跑），
     * 扫描 *_original.flv|mp4 且无对应 *_audio.m4a 的文件，后台提取为 m4a（内部三级容错：完整→容错copy→重编码）。
     * 防抖：每分钟最多执行一次。
     */
    /** 音频提取进行中的输出路径（补提取线程与录制线程互斥，避免同输入并发写同一 m4a） */
    private val audioExtractInFlight = java.util.Collections.synchronizedSet(HashSet<String>())

    fun extractPendingAudioFiles() {
        val now = System.currentTimeMillis()
        if (now - lastBackfillAt < 60_000) return
        lastBackfillAt = now
        Thread({
            try {
                RoomManager.getRooms().filter { it.effectiveAudioOnly }.forEach cardLoop@{ card ->
                    val dir = File(RoomManager.outputDir, sanitize(card.dirName()))
                    if (!dir.isDirectory) return@cardLoop
                    dir.walkTopDown().forEach { f ->
                        if (!f.isFile) return@forEach
                        val n = f.name
                        if (n.endsWith("_original.flv") || n.endsWith("_original.mp4")) {
                            val m4a = f.absolutePath.substringBeforeLast('.') + "_audio.m4a"
                            // 正在录制的文件不碰；同一输出已有提取在跑也不碰
                            // （录制线程的 afterSegmentFinalized 用同一路径产出 m4a，
                            //  并发会互相覆盖出被截断的音频、且无任何报错）
                            if (!File(m4a).exists() && !isFileBeingRecorded(f.absolutePath)
                                && audioExtractInFlight.add(m4a)) {
                                try {
                                    Logger.i("Recorder", "[${card.name}] 补提取音频: ${f.name}")
                                    val out = FFmpegRemux.extractAudio(f.absolutePath, card.title, card.name)
                                    if (out != null) Logger.i("Recorder", "[${card.name}] 补提取完成: ${File(out).name}")
                                } finally {
                                    audioExtractInFlight.remove(m4a)
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }, "AudioBackfill").apply { isDaemon = true; start() }
    }

    /**
     * 启动补转封装：录制目录里残留的 flv(意外退出/中断导致收尾未触发转 mp4)，
     * 且"自动转封装 MP4"设置开启、非录制中、无对应 mp4 的，后台静默加入修复队列。
     */
    fun remuxPendingFlvs() {
        // walkTopDown 会遍历整个录制目录（长期使用可达数千文件），且每项都要抢 running 锁；
        // 原实现直接在 MainActivity.onCreate 主线程执行 → 冷启动 ANR。统一丢到后台。
        Thread({
            try {
                if (!RoomManager.settings.remuxAfterLive) return@Thread
                val flvs = RoomManager.outputDir.walkTopDown()
                    .filter { it.isFile && it.extension.equals("flv", true) && !isFileBeingRecorded(it.absolutePath) }
                    .toList()
                var pending = 0
                flvs.forEach { f ->
                    val mp4 = File(f.absolutePath.removeSuffix(".flv") + ".mp4")
                    if (!mp4.exists() || mp4.length() == 0L) { RepairTaskManager.submit(f.absolutePath, "remux"); pending++ }
                }
                if (pending > 0) Logger.i("Recorder", "启动补转: $pending 个未转 mp4 的 FLV 已加入修复队列")
            } catch (_: Exception) {}
        }, "RemuxPending").apply { isDaemon = true; start() }
    }

    fun start(card: RoomCard): Boolean {
        synchronized(running) {
            if (running.containsKey(card.roomId)) return false
            if (finishing.contains(card.roomId)) {
                Logger.w("Recorder", "[${card.name}] 上一段仍在收尾，暂不允许开始")
                return false
            }
            val task = RecTask(card)
            running[card.roomId] = task
            task.thread = Thread({ run(task) }, "Rec-${card.roomId}").apply { start() }
            return true
        }
    }

    fun stop(roomId: Long) {
        // 先断连（此时 running 仍含该房，能读到 conn），再移除并置取消标志；
        // 原顺序先 remove 会导致 disconnect 读不到 conn，停止最长要等 readTimeout 30s 才能生效
        LiveRecorder.disconnect(roomId)
        synchronized(running) {
            running.remove(roomId)?.cancel?.set(true)
        }
        // 结束该房间的录制流中继（若有听直播在复用，会读到 EOF 并提示直播结束）
        LiveStreamRelay.end(roomId)
    }

    fun stopAll() {
        val tasks = synchronized(running) {
            val list = running.values.toList()
            list.forEach {
                it.cancel.set(true)
                it.conn?.disconnect()   // 打断阻塞 read，让录制线程立即退出
            }
            running.clear()
            list
        }
        // 所有房间的录制流中继一并结束
        tasks.forEach { LiveStreamRelay.end(it.card.roomId) }
        // 有产物的会话要落历史：清空 running 后录制线程的收尾会因 isRecording=false 而可能
        // 不再触发通知，这里补一次（幂等：notifyLiveEnded 内部按已记录去重）
        tasks.forEach { t ->
            // hadProduct 一次性消费：避免录制线程收尾与这里各通知一次 → 历史重复记录
            try { notifyLiveEndedIfProduct(t, t.card.files.toList(), "stopped") } catch (_: Exception) {}
            // 复位运行态，避免重启后 UI 仍显示"正在录制"（recState 只在录制线程置位）
            try {
                if (t.card.recState == "recording") t.card.recState = "idle"
                t.card.recFile = ""
            } catch (_: Exception) {}
        }
    }

    /** 断开指定房间的活跃连接（打断阻塞中的 read，让停止立即生效） */
    private fun disconnect(roomId: Long) {
        val conn = synchronized(running) { running[roomId]?.conn }
        conn?.disconnect()
    }

    private fun run(task: RecTask) {
        val card = task.card
        try {
            // 状态写入与首次广播也放进 try：监听器回调（pushToJs → evaluateJavascript）
            // 抛异常时若穿出 Thread.run 会直接崩进程，且 UI 永久停在初始状态
            card.recState = "recording"
            card.recStartTime = System.currentTimeMillis()
            card.recSize = 0
            card.recSpeed = 0
            card.files.clear()
            card.lastError = ""
            notifyStateChange(card.roomId, "recording", "")
            recordLoop(task)
        } catch (e: Exception) {
            Logger.e("Recorder", "[${card.name}] 录制异常: ${e.message}")
            card.lastError = e.message ?: "录制异常"
            card.recState = "idle"
            notifyError(card.roomId, e.message ?: "录制异常")
            notifyStateChange(card.roomId, "idle", "")
            // 异常收尾也迁移占位目录（此时流已断，无打开句柄，可安全改名）
            try { RoomManager.migratePlaceholderFolder(card, force = true) } catch (_: Exception) {}
        } finally {
            finishing.add(card.roomId)
            try {
                // 条件移除：若期间已重新 start（新任务入 map），不要误删新任务
                val removed = synchronized(running) { running.remove(card.roomId, task) }
                if (removed) {
                    // 录制侧收尾必须同时结束中继会话：异常退出（未走正常 end() 分支）时
                    // RoomStream 连同 6~12MB 缓冲会永久留在 rooms 里，且不再有任何路径回收它
                    try { LiveStreamRelay.end(card.roomId) } catch (_: Exception) {}
                }
            } finally {
                finishing.remove(card.roomId)
            }
        }
    }

    private fun recordLoop(task: RecTask) {
        val card = task.card
        val roomId = card.roomId
        // 备线切换轮转计数：每次取流后换下一条 CDN 线路（对应原版"备线切换"）
        var lineRound = 0

        outer@ while (!task.cancel.get()) {
            // 1. 获取流信息（audioOnly 时优先纯音频流；语音房无视频流，强制 audioOnly）
            val info = BiliLiveApi.getStreamInfo(roomId, card.quality, card.effectiveAudioOnly)
            if (info == null) {
                // 流不可用：查直播状态决定（内存状态可能因接口失败残留"开播"，再直连 API 连续确认）
                when (RoomManager.getLiveStatus(roomId)) {
                    0 -> {
                        Logger.i("Recorder", "[${card.name}] 直播已结束，完成录制")
                        // 用 consume：同一会话只通知一次，避免历史/转封装/m4a 重复
                        notifyLiveEndedIfProduct(task, card.files.toList(), "live_ended")
                        break
                    }
                    // 轮播(2)无流：B站侧 playurl 为空（实测 app-room/web-room 均 EMPTY），
                    // 继续重试只会每2秒刷"获取失败"日志；停止尝试，等真实开播(status 1)后由轮询/开播事件重新拉起
                    2 -> {
                        Logger.w("Recorder", "[${card.name}] 轮播中无可用流，停止录制尝试(等待真实开播)")
                        // 本轮若已录出产物（如开播瞬间拉起、随后转入轮播），必须落历史，
                        // 否则这段文件成为"无人认领"的孤儿（不进历史也不触发转封装）
                        notifyLiveEndedIfProduct(task, card.files.toList(), "live_ended")
                        break
                    }
                    else -> {
                        // 内存显示在播但取不到流：先直连 API 连续确认（残留"开播"缓存时其实就是下播了）
                        if (BiliLiveApi.confirmStopLive(roomId)) {
                            Logger.i("Recorder", "[${card.name}] 直播已结束(确认)，完成录制")
                            notifyLiveEndedIfProduct(task, card.files.toList(), "live_ended")
                            break
                        }
                        // 直播中(1)但取不到流：B 站对付费/私密/权限受限直播的实际行为
                        // 就是「live_status=1 但未购买/无门票用户 playurl=null」（实测 2026-09-07，
                        // all_special_types 从不含 1；原版 C# HLS.cs:365 靠取流失败判 PaidLiveStream）。
                        // 不再每 2 秒无限重试刷日志，明确提示用户并停止本次录制尝试
                        //（开播事件/轮询仍会拉起新任务，购买门票后手动重录即可）。
                        val msg = if (!AccountManager.isLoggedIn()) {
                            "直播中但无可用流（可能是付费直播，需登录后拖动/购买门票）"
                        } else {
                            "直播中但无可用流（可能是付费直播或权限受限，无门票无法录制）"
                        }
                        Logger.w("Recorder", "[${card.name}] $msg")
                        card.lastError = msg
                        notifyError(roomId, msg)
                        break
                    }
                }
            }
            if (info.isPaid && !AccountManager.isLoggedIn()) {
                // 仅作 future 兜底：B 站若恢复 special_types=1 付费标记时未登录拦截
                Logger.w("Recorder", "[${card.name}] 付费直播且未登录，跳过")
                card.lastError = "付费直播需要登录"
                notifyError(roomId, "付费直播需要登录")
                break
            }

            // 2. 选择模式
            // 仅录音频时纯音频只在 FLV(http_stream) 形态生效（实测 media_type=1 对 HLS ts/fmp4 不过滤视频轨），
            // 故 audioOnly 强制 FLV 优先，避免 auto/hls 模式误拉 HLS 混合流白耗流量；无 FLV 时才退回 HLS 录混合流+抽轨
            val mode = when {
                card.effectiveAudioOnly && info.flvUrl.isNotEmpty() -> "flv"
                recordMode == "flv" -> "flv"
                recordMode == "hls" -> "hls"
                else -> if (info.hlsUrl.isNotEmpty()) "hls" else "flv"
            }

            // 3. 备线切换：CDN 线路优先，PCDN 线路(裸IP节点,需 App UA 指纹)追加在最后仅作兜底
            val primary = if (mode == "hls") {
                info.hlsLines.ifEmpty { listOf(info.hlsUrl) }
            } else {
                info.flvLines.ifEmpty { listOf(info.flvUrl) }
            }
            val pcdnLines = if (mode == "hls") info.hlsPcdnLines else info.flvPcdnLines
            // 必须过滤空串：primary 用 ifEmpty{listOf(url)} 补位时，若 url 本身为空（该形态无 CDN 线路、
            // 只有 PCDN），"lines" 里会混进空串，被 lineRound 轮到时白等一轮 retryDelay，
            // 且 isPcdn 按 idx>=primary.size 判定会与真实线路错位（PCDN 被当 CDN 用浏览器指纹 → 403）
            val lines = (primary + pcdnLines).filter { it.isNotBlank() }
            if (lines.isEmpty()) {
                Logger.w("Recorder", "[${card.name}] ${mode.uppercase()} 无可用的非空线路")
                card.lastError = "无可用直播线路"
                break
            }
            val idx = lineRound % lines.size
            val lineUrl = lines.getOrElse(idx) { lines.first() }
            lineRound++
            // 按内容判定而非按下标推算：下标口径在过滤空串后不再可靠
            val isPcdn = lineUrl in pcdnLines
            Logger.i("Recorder", "[${card.name.ifEmpty { card.roomId.toString() }}] 使用线路 ${idx + 1}/${lines.size} (${mode.uppercase()}${if (isPcdn) " PCDN" else ""})")

            // 段边界迁移：上一分片已关闭(无打开句柄)，强制迁移遗留占位目录（名字补全后一个分片内归位）。
            // 仅在本会话已有产物时执行：零产物（轮播/付费/取流失败）反复进出时迁移没有意义，
            // 且合并同名文件时可能出现"视频进新目录、封面留旧目录"的半合并状态。
            if (task.hadProduct || card.files.isNotEmpty()) {
                RoomManager.migratePlaceholderFolder(card, force = true)
            }

            val result = if (mode == "hls") {
                if (lineUrl.isEmpty()) {
                    Logger.w("Recorder", "[${card.name}] HLS 模式但无 HLS 流")
                    null
                } else hlsSegment(task, card, lineUrl, isPcdn)
            } else {
                if (lineUrl.isEmpty()) {
                    Logger.w("Recorder", "[${card.name}] FLV 模式但无 FLV 流")
                    null
                } else flvSegment(task, card, lineUrl, isPcdn)
            }

            if (task.cancel.get()) {
                Logger.i("Recorder", "[${card.name}] 手动停止录制")
                // 手动停止也触发结束事件（对应原版 RecEndEvent + History 记录）
                // 用"本次会话是否产生过产物"判断，而不是当前 files 是否为空：
                // 最后一段恰因阈值被删除时 files 为空，会导致整场历史/弹幕存档/转封装全部跳过。
                notifyLiveEndedIfProduct(task, card.files.toList(), "stopped")
                break
            }

            if (result == null) {
                // 无流可录（auto 模式下降级）
                if (mode == "hls" && recordMode == "auto" && info.flvUrl.isNotEmpty()) {
                    Logger.i("Recorder", "[${card.name}] HLS 无流，降级到 FLV 模式")
                    val r2 = flvSegment(task, card, info.flvUrl)
                    if (task.cancel.get()) break
                    if (r2 == null) {
                        if (RoomManager.getLiveStatus(roomId) == 0) {
                            notifyLiveEndedIfProduct(task, card.files.toList(), "live_ended")
                            break
                        }
                        if (!retryDelay(task, 3000)) break
                    }
                    continue
                }
                if (RoomManager.getLiveStatus(roomId) == 0 || BiliLiveApi.confirmStopLive(roomId)) {
                    notifyLiveEndedIfProduct(task, card.files.toList(), "live_ended")
                    break
                }
                // 下播前节流：15 秒再检测（原版防刷屏）
                if (!retryDelay(task, 15000)) break
                continue
            }

            when (result) {
                "retry" -> {
                    if (!retryDelay(task, 2000)) break
                }
                "retry_exhausted" -> {
                    // 4xx 不能无限换线：404（流不存在/被拒）换线必然同样失败，
                    // 原实现 lines.size>1 就 continue → 线路 1→2→1→2 无限循环，
                    // 每轮新建 0 字节文件再删，日志刷屏且永远不触发"结束"
                    val http = task.lastHttpCode
                    if (http in 400..499) {
                        task.httpFailCount++
                        val giveUp = http == 404 || task.httpFailCount >= 3
                        if (giveUp) {
                            val hint = if (http == 404) "取流被拒 HTTP 404（可能直播已结束或当前网络被 B 站风控）"
                                       else "取流被拒 HTTP $http（可能被 B 站风控/防盗链拦截）"
                            Logger.w("Recorder", "[${card.name}] $hint，结束本次录制")
                            try { RoomManager.pushToast("[${card.name}] $hint", "err") } catch (_: Exception) {}
                            notifyLiveEndedIfProduct(task, card.files.toList(), "stream_$http")
                            break
                        }
                        Logger.w("Recorder", "[${card.name}] 取流 HTTP $http（第 ${task.httpFailCount} 次），换线重试")
                    }
                    // 备线切换：还有未尝试的线路则换线重试，否则结束（原版多条 url_info 备线）
                    if (lines.size > 1) {
                        Logger.w("Recorder", "[${card.name}] 当前线路异常，切换备线重试")
                        if (!retryDelay(task, 2000)) break
                        continue
                    }
                    Logger.w("Recorder", "[${card.name}] 重试耗尽，结束本次录制")
                    notifyLiveEndedIfProduct(task, card.files.toList(), "retry_exhausted")
                    break
                }
                "live_ended" -> {
                    Logger.i("Recorder", "[${card.name}] 直播已结束，完成录制")
                    notifyLiveEndedIfProduct(task, card.files.toList(), "live_ended")
                    break
                }
                "cut" -> {
                    // 分割完成，继续下一段
                    Logger.i("Recorder", "[${card.name}] 分段完成，开始下一段")
                    continue
                }
                else -> {
                    Logger.i("Recorder", "[${card.name}] 段落结束: $result")
                    continue
                }
            }
        }

        card.recState = "idle"
        card.recSpeed = 0
        notifyStateChange(card.roomId, "idle", card.recFile)
    }

    private fun retryDelay(task: RecTask, ms: Long): Boolean {
        return try {
            Thread.sleep(ms)
            !task.cancel.get()
        } catch (_: InterruptedException) {
            false
        }
    }

    // ============ 文件命名与分割检查 ============

    /**
     * 生成录制文件路径：{输出目录}/{主播名}/{yyyy-MM-dd}/{文件名}.{ext}
     * 文件名：默认 "HH-mm-ss_{标题}_original"，或按全局自定义格式（关键字替换，对应原版 KeyCharacterReplacement）
     * 支持关键字：{ROOMID} {NAME} {TITLE} {DATE}(yyyy_MM_dd) {TIME}(HH_mm_ss) {YYYY} {YY} {MM} {DD} {HH} {mm} {SS} {FFF}
     */
    private fun newSegmentFile(card: RoomCard, ext: String): String {
        var name = card.name.trim()
        // 名字未就绪(占位)时同步拉一次详情：彻底避免产生 Room<id>/房间 <id> 占位目录（失败才 fallback）
        if (name.isEmpty() || name.startsWith("房间 ") || name.startsWith("Room")) {
            try {
                val d = BiliLiveApi.getRoomDetail(card.roomId)
                if (d != null && d.uploader.isNotBlank()) {
                    card.name = d.uploader
                    if (card.title.isBlank()) card.title = d.title
                    if (card.cover.isBlank()) card.cover = d.cover
                }
            } catch (_: Exception) {}
        }
        val dir = File(outputRoot, sanitize(card.dirName()) +
                File.separator + SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date()))
        dir.mkdirs()
        val now = Date()
        val fmt = RoomManager.settings.fileNameFormat
        val fileName = if (fmt.isNotBlank()) {
            sanitize(replaceKeywords(fmt, card, now))
        } else {
            val title = sanitize(card.title.ifEmpty { "Live" }).take(40)
            SimpleDateFormat("HH-mm-ss", Locale.CHINA).format(now) + "_" + title + "_original"
        }
        return File(dir, "$fileName.$ext").absolutePath
    }

    /** 文件名关键字替换（对应原版 KeyCharacterReplacement.ReplaceKeyword） */
    private fun replaceKeywords(text: String, card: RoomCard, now: Date): String {
        val d = SimpleDateFormat("yyyy", Locale.CHINA).format(now)
        val yy = SimpleDateFormat("yy", Locale.CHINA).format(now)
        val MM = SimpleDateFormat("MM", Locale.CHINA).format(now)
        val DD = SimpleDateFormat("dd", Locale.CHINA).format(now)
        val HH = SimpleDateFormat("HH", Locale.CHINA).format(now)
        val mm = SimpleDateFormat("mm", Locale.CHINA).format(now)
        val SS = SimpleDateFormat("ss", Locale.CHINA).format(now)
        val FFF = SimpleDateFormat("SSS", Locale.CHINA).format(now)
        return text
            .replace("{ROOMID}", card.roomId.toString())
            .replace("{NAME}", card.name)
            .replace("{TITLE}", card.title)
            .replace("{DATE}", "${d}_${MM}_$DD")
            .replace("{TIME}", "${HH}_${mm}_$SS")
            .replace("{YYYY}", d).replace("{yyyy}", d)
            .replace("{YY}", yy).replace("{yy}", yy)
            .replace("{MM}", MM)
            .replace("{DD}", DD).replace("{dd}", DD)
            .replace("{HH}", HH)
            .replace("{mm}", mm)
            .replace("{SS}", SS).replace("{ss}", SS)
            .replace("{FFF}", FFF).replace("{fff}", FFF)
    }

    /** 保存封面（可选，每段开始时） */
    private fun saveCoverIfNeeded(card: RoomCard, file: String) {
        if (!saveCover || card.cover.isEmpty()) return
        try {
            val coverFile = File(file.substringBeforeLast('.') + "_cover.jpg")
            if (coverFile.exists()) return
            Thread({
                try {
                    val bytes = Http.getBytes(card.cover, referer = "https://live.bilibili.com/")
                    // 同目录已存在相同大小的封面（同一直播多段/换标题）→ 不重复落盘，避免一录播一堆封面
                    val dup = coverFile.parentFile?.listFiles { f ->
                        f.name.endsWith("_cover.jpg") && f.length() == bytes.size.toLong()
                    }?.isNotEmpty() == true
                    if (dup) return@Thread
                    coverFile.writeBytes(bytes)
                } catch (_: Exception) {}
            }, "Cover-${card.roomId}").also { it.isDaemon = true; it.start() }
        } catch (_: Exception) {}
    }

    /** 分割检查：返回 true 表示需要切分 */
    private fun shouldCut(card: RoomCard, segStartLiveTime: Long, segStartTitle: String, elapsedSec: Long, bytes: Long): Boolean {
        // 标题变化
        if (splitByTitle && segStartTitle.isNotEmpty() && segStartTitle != (RoomManager.getRoom(card.roomId)?.title ?: segStartTitle)) {
            Logger.i("Recorder", "[${card.name}] 检测到标题变化，进行切割处理")
            return true
        }
        // 主播重推流（live_time 变化）
        if (segStartLiveTime != 0L && segStartLiveTime != card.liveTime) {
            Logger.i("Recorder", "[${card.name}] 检测到主播重推流，进行切割处理")
            return true
        }
        // 时长分割（房间级优先）
        val cutSec = if (card.cutSeconds > 0) card.cutSeconds else splitSeconds
        if (cutSec > 0 && elapsedSec > cutSec) {
            Logger.i("Recorder", "[${card.name}] 触发时间分割")
            return true
        }
        // 大小分割（房间级优先）
        val cutSize = if (card.cutSizeMB > 0) card.cutSizeMB else splitSizeMB
        if (cutSize > 0 && bytes > cutSize * 1024 * 1024) {
            Logger.i("Recorder", "[${card.name}] 触发大小分割")
            return true
        }
        return false
    }

    /** 收尾检查：无效小文件直接删除（连 FLV 头都不完整，必然无法播放）；过小文件按阈值删除 */
    private fun finalizeSegment(card: RoomCard, file: String): Boolean {
        val f = File(file)
        if (!f.exists()) return false
        // 硬下限：小于 1KB 不可能是有效录制（FLV 头 9 字节 + 至少一个 tag），403/断流空文件在此清理
        if (f.length() < 1024) {
            Logger.w("Recorder", "[${card.name}] 文件无效(<1KB)，自动删除: $file")
            f.delete()
            card.files.remove(file)
            return false
        }
        val threshold = minFileSizeMB * 1024 * 1024
        if (threshold > 0 && f.length() < threshold) {
            Logger.w("Recorder", "[${card.name}] 文件小于 ${minFileSizeMB}MB，自动删除: $file")
            f.delete()
            card.files.remove(file)
            return false
        }
        return true
    }

    // ============ FLV 尾部收尾 ============

    /**
     * 停止录制时 FLV 可能截断在半个 tag 内，多数播放器（尤其 Android 系统播放器）打不开。
     * 从文件头顺序解析 FLV tag（type + dataSize + data + prevTagSize），找到最后一个完整 tag
     * 的结束位置并截断——只有逐 tag 校验全部通过才截断，绝不猜测尾部（避免误伤整个文件）。
     */
    private fun fixFlvTail(file: File) {
        try {
            java.io.RandomAccessFile(file, "rw").use { raf ->
                val len = raf.length()
                if (len < 13) return@use
                raf.seek(0)
                val head = ByteArray(9)
                raf.readFully(head)
                if (head[0] != 'F'.code.toByte() || head[1] != 'L'.code.toByte() || head[2] != 'V'.code.toByte()) return@use
                // FLV 头 9 字节 + prevTagSize0 4 字节后开始 tag 序列
                var pos = 13L
                var lastGood = 0L
                while (pos + 11 <= len) {
                    raf.seek(pos)
                    // 低 5 位才是 tag type（高 2 位是 Filter/保留位），必须掩码后判断；
                    // 与 alignToLastCompleteTag 保持一致，避免两处判定分叉
                    val type = raf.readUnsignedByte() and 0x1F
                    val dataSize = ((raf.readUnsignedByte().toLong() shl 16) or
                        (raf.readUnsignedByte().toLong() shl 8) or raf.readUnsignedByte().toLong())
                    if (type != 8 && type != 9 && type != 18) break  // 非法类型：不是 tag 边界，停止
                    val tagEnd = pos + 11 + dataSize
                    if (tagEnd + 4 > len) break  // data 或 prevTagSize 被截断
                    raf.seek(tagEnd)
                    if (readIntBE(raf) != 11L + dataSize) break  // prevTagSize 不匹配：边界破坏
                    lastGood = tagEnd + 4
                    pos = tagEnd + 4
                }
                // 仅在确有截断（且至少解析出一个完整 tag）时截断
                if (lastGood > 0 && lastGood < len) {
                    raf.setLength(lastGood)
                    Logger.i("Recorder", "FLV 尾部收尾: 截断到最后一个完整 tag (${lastGood}/${len} 字节)")
                }
            }
        } catch (e: Exception) {
            Logger.w("Recorder", "fixFlvTail 异常: ${e.message}")
        }
    }

    private fun readIntBE(raf: java.io.RandomAccessFile): Long =
        ((raf.readUnsignedByte().toLong() shl 24) or (raf.readUnsignedByte().toLong() shl 16) or
            (raf.readUnsignedByte().toLong() shl 8) or raf.readUnsignedByte().toLong())

    /**
     * 把文件尾部对齐到最后一个完整 FLV tag，返回对齐后的字节数。
     *
     * 断流时会话可能在 tag 中途被截断，磁盘尾部留下半个 tag。若不先对齐就续写，
     * 文件序列变成 [完整tag][半个tag][FLV头][新tag]...，收尾的 fixFlvTail 会在半个 tag
     * 处 break 并把其后所有数据（含重连后新录的全部内容）截掉——静默丢数据。
     */
    private fun alignToLastCompleteTag(f: File): Long {
        val len = f.length()
        if (len <= 13) return len
        try {
            java.io.RandomAccessFile(f, "r").use { raf ->
                // 跳过 9 字节 FLV 头 + 4 字节 prevTagSize0
                var pos = 13L
                var lastGood = 13L
                while (pos + 11 <= len) {
                    raf.seek(pos)
                    val type = raf.readUnsignedByte() and 0x1F
                    if (type != 8 && type != 9 && type != 18) break  // 非法 tag 类型：到此为止
                    val size = readIntBE(raf)
                    val tagEnd = pos + 11 + size + 4
                    if (tagEnd > len) break  // 本 tag 不完整
                    lastGood = tagEnd
                    pos = tagEnd
                }
                if (lastGood < len) {
                    Logger.w("Recorder", "续写前对齐尾部: 截除 ${len - lastGood} 字节不完整 tag")
                }
                return lastGood
            }
        } catch (e: Exception) {
            Logger.w("Recorder", "对齐 FLV 尾部失败: ${e.message}")
            return len
        }
    }

    /**
     * append 续写重连后跳过服务器重复发送的 FLV 头(9 字节 FLV 头 + 4 字节 prevTagSize0)，
     * 避免文件中段插入 FLV 头破坏 FLV tag 序列。探测读 13 字节；若不是 FLV 头则写回，不丢字节。
     */
    private fun skipReconnectFlvHeader(input: java.io.InputStream, fos: FileOutputStream) {
        val probe = ByteArray(13)
        var n = 0
        try {
            while (n < 13) {
                val r = input.read(probe, n, 13 - n)
                if (r < 0) break
                n += r
            }
        } catch (e: Exception) {
            if (n > 0) fos.write(probe, 0, n)  // 探测异常：写回已读数据，避免丢字节
            return
        }
        val isFlvHeader = n >= 3 && probe[0] == 'F'.code.toByte() &&
            probe[1] == 'L'.code.toByte() && probe[2] == 'V'.code.toByte()
        if (!isFlvHeader && n > 0) fos.write(probe, 0, n)
    }

    /**
     * 段收尾（FLV 先修尾部；仅录音频时提取 m4a）。
     * 文件已被外部删除时清理 card.files 记录，不留幽灵条目。
     * @return 是否有产物留下（供调用方判断是否触发结束事件）
     */
    private fun finishSegment(card: RoomCard, file: String): Boolean {
        // 段一旦进入收尾，句柄必然已关闭；解除"打开中"标记，允许后续目录迁移
        markSegmentClosed(card.roomId)
        if (!File(file).exists()) {
            card.files.remove(file)
            card.recFile = ""
            return false
        }
        if (file.endsWith(".flv")) fixFlvTail(File(file))
        if (!finalizeSegment(card, file)) {
            // 文件被阈值/小文件规则删除：必须清 recFile，
            // 否则 isFileBeingRecorded 对该房间旧路径恒为 true（幽灵），
            // 修复/删除/批量扫描全部被拒，且不会再被复位
            if (card.recFile == file) card.recFile = ""
            return false
        }
        val finalized = afterSegmentFinalized(card, file)
        if (finalized.isNotEmpty()) {
            markHadProduct(card.roomId)
            notifySegmentEnd(card.roomId, finalized)
        }
        return true
    }

    /**
     * 段定稿后处理（仅录音频模式）：把音视频文件提取为纯音频 m4a。
     * 成功返回新的 m4a 路径并替换 card.files 里的旧项；失败时无效小文件直接清理（403/断流
     * 残留的空 flv 提取必然失败，留着就是"录完格式是 flv 但没视频流"的垃圾文件），
     * 较大的文件保留供手动修复。
     * @return 新 m4a 路径；失败且已清理时返回空串；失败但保留原文件时返回原路径
     */
    private fun afterSegmentFinalized(card: RoomCard, file: String): String {
        if (!card.effectiveAudioOnly) return file
        val m4a = FFmpegRemux.extractAudio(file, card.title, card.name)
        if (m4a != null) {
            val idx = card.files.indexOf(file)
            if (idx >= 0) card.files[idx] = m4a
            // 段已定稿，m4a 不是"正在写入"的文件；置空避免 isFileBeingRecorded 误伤修复/删除
            card.recFile = ""
            return m4a
        }
        // 提取失败：无效小文件（<256KB）直接清理，大文件保留待人工修复
        val f = File(file)
        if (f.exists() && f.length() < 256 * 1024) {
            Logger.w("Recorder", "[${card.name}] 音频提取失败且文件无效，删除: ${f.name} (${f.length()}B)")
            f.delete()
            card.files.remove(file)
            if (card.recFile == file) card.recFile = ""
            return ""
        }
        Logger.w("Recorder", "[${card.name}] 音频提取失败，保留原文件待修复: ${f.name}")
        return file
    }

    // ============ FLV 录制（移植 FLV.cs） ============

    /** @return "retry"/"retry_exhausted"/"live_ended"/"cut"/null(无流) */
    private fun flvSegment(task: RecTask, card: RoomCard, flvUrl: String, pcdn: Boolean = false): String? {
        task.streamUrl = flvUrl  // 记录当前线路(换线重调时更新),供 Listen 听直播选不同 host 错开
        val roomId = card.roomId
        val file = newSegmentFile(card, "flv")
        card.recFile = file
        card.files.add(file)
        card.recMode = "flv"
        // 标记"该房间有打开的分段文件"：此期间禁止迁移录制目录，
        // 否则 rename 后句柄继续写旧 inode，收尾时路径已不存在 → 整段丢失
        markSegmentOpen(card.roomId)
        // 登记本房间的录制流中继（有听直播接入后才恢复缓冲）
        LiveStreamRelay.begin(card.roomId)
        saveCoverIfNeeded(card, file)
        Logger.i("Recorder", "[${card.name}] [FLV] 开始录制: $file")

        val maxRetries = 3
        val segStartLiveTime = card.liveTime
        val segStartTitle = card.title
        val stopWatch = StopWatch()
        var bytesForThisSegment = 0L

        // 外层循环：断流重连（flvAppendOnReconnect 开=原版 Append 同一文件续写；关=断流切新文件）
        while (!task.cancel.get()) {
            var broken = false
            var httpCode = 0  // 0=网络断流/EOF;4xx=地址被拒/过期
            // 续写前把尾部对齐到最后一个完整 tag：上一次连接可能在 tag 中途断开，
            // 直接续写会留下"半个 tag + 新 FLV 头"，收尾时 fixFlvTail 从半个 tag 处
            // 截断，把重连后录的全部数据一起丢掉。仅 append 模式需要。
            if (flvAppendOnReconnect && java.io.File(file).length() > 0) {
                val aligned = alignToLastCompleteTag(java.io.File(file))
                if (aligned < java.io.File(file).length()) {
                    try { java.io.RandomAccessFile(file, "rw").use { it.setLength(aligned) } } catch (_: Exception) {}
                    // 截断会让内存计数偏大，按实际文件长度校准
                    bytesForThisSegment = aligned
                }
            }
            try {
                FileOutputStream(file, true).use { fos ->
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL(flvUrl).openConnection() as HttpURLConnection).apply {
                            instanceFollowRedirects = true
                            connectTimeout = 15000
                            readTimeout = 30000
                            // PCDN 节点(裸IP)走 upsig 网关：仅认 App UA 且不能带浏览器 Referer；CDN 线路保持浏览器指纹
                            setRequestProperty("User-Agent", if (pcdn) Http.appUserAgent else Http.userAgent)
                            setRequestProperty("Accept", "*/*")
                            if (!pcdn) setRequestProperty("Referer", "https://www.bilibili.com/")
                            if (Http.cookie.isNotEmpty()) setRequestProperty("Cookie", Http.cookie)
                        }
                        task.conn = conn  // 供 stop() 断开以打断阻塞读流
                        val code = conn.responseCode
                        if (code !in 200..399) {
                            Logger.w("Recorder", "[${card.name}] [FLV] 流 HTTP $code")
                            httpCode = code
                            broken = true
                            return@use
                        }
                        val input = conn.inputStream
                        // 断流重连续写同一文件(append)时，B 站会重新发送 FLV 头(9+4 字节)。
                        // 若直接写文件会把 FLV 头插到文件中段，fixFlvTail 逐 tag 校验时在 'F'(0x46)
                        // 处中断，整段后续数据被判为损坏截除(实测 1.9GB 只留 895MB 丢 30 分钟)。
                        if (flvAppendOnReconnect && java.io.File(file).length() > 0) skipReconnectFlvHeader(input, fos)
                        val buf = ByteArray(81920)
                        while (!task.cancel.get()) {
                            if (shouldCut(card, segStartLiveTime, segStartTitle, stopWatch.elapsedSec(), bytesForThisSegment)) {
                                // 切分：当前文件收尾（按时长/大小/标题分割始终切新文件，同原版）
                                stopWatch.stop()
                                finishSegment(card, file)
                                return "cut"
                            }
                            val read = try {
                                input.read(buf)
                            } catch (e: Exception) {
                                Logger.w("Recorder", "[${card.name}] [FLV] 读流异常: ${e.message}")
                                broken = true
                                break
                            }
                            if (read < 0) {
                                broken = true
                                break
                            }
                            fos.write(buf, 0, read)
                            // 同批字节投递给录制流中继（无收听者时内部早退，开销仅一次 map 查找）
                            LiveStreamRelay.feed(roomId, buf, 0, read)
                            bytesForThisSegment += read
                            // 成功收到数据说明本次连接健康：重置连续失败计数。
                            // 原实现 retryCount 永不清零，一场长直播抖 3 次后之后每次断流都直接
                            // retry_exhausted（换线也不重置），表现为"直播还在却不再录制"。
                            if (task.retryCount != 0) task.retryCount = 0
                            if (task.httpFailCount != 0) task.httpFailCount = 0
                            if (task.lastHttpCode != 0) task.lastHttpCode = 0
                            stopWatch.add(read)
                            card.recSize += read
                            card.recSpeed = stopWatch.speed()
                            notifyProgress(roomId, card.recSize, card.recSpeed)
                        }
                    } finally {
                        try { conn?.disconnect() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Logger.w("Recorder", "[${card.name}] [FLV] 写文件异常: ${e.message}")
                broken = true
            }

            if (task.cancel.get()) {
                stopWatch.stop()
                finishSegment(card, file)
                return "stopped"
            }
            if (!broken) {
                // 正常退出（无断流无 cancel）：外层只会在 cancel 时走到，防御性收尾
                stopWatch.stop()
                finishSegment(card, file)
                return "stopped"
            }
            // HTTP 4xx（常见 403 防盗链/地址过期）：重试同一条线路没有意义，立即收尾让外层换备线
            if (httpCode in 400..499) {
                task.lastHttpCode = httpCode
                stopWatch.stop()
                finishSegment(card, file)
                return "retry_exhausted"
            }
            // 断流/连接异常：按真实直播状态决定去向
            if (RoomManager.getLiveStatus(roomId) == 0) {
                stopWatch.stop()
                finishSegment(card, file)
                return "live_ended"
            }
            task.retryCount++
            if (task.retryCount >= maxRetries) {
                stopWatch.stop()
                finishSegment(card, file)
                return "retry_exhausted"
            }
            val delayMs = (Math.pow(2.0, task.retryCount.toDouble()) * 1000).toInt()
            Logger.i("Recorder", "[${card.name}] [FLV] 流意外中断，${delayMs}ms后第${task.retryCount}次重试")
            if (!retryDelay(task, delayMs.toLong())) {
                stopWatch.stop()
                finishSegment(card, file)
                return "stopped"
            }
            if (!flvAppendOnReconnect) {
                // 分段模式：断流即收尾切段，recordLoop 重新取流后开新文件
                stopWatch.stop()
                finishSegment(card, file)
                return "cut"
            }
            // 原版 Append：同一文件续写（append 模式天然从断点继续），继续重连
            Logger.i("Recorder", "[${card.name}] [FLV] 重连后继续写入同一文件: ${file.substringAfterLast('/')}")
        }
        stopWatch.stop()
        finishSegment(card, file)
        return "stopped"
    }

    // ============ HLS 录制（移植 HLS.cs） ============

    /** @return "retry"/"retry_exhausted"/"live_ended"/"cut"/null(无流) */
    private fun hlsSegment(task: RecTask, card: RoomCard, hlsUrl: String, pcdn: Boolean = false): String? {
        val roomId = card.roomId
        var file = newSegmentFile(card, "mp4")
        card.recFile = file
        card.files.add(file)
        card.recMode = "hls"
        markSegmentOpen(card.roomId)
        // HLS 不喂中继数据（中继只支持 FLV 字节流），但必须显式结束该房间可能残留的中继会话：
        // 否则上一场 FLV 录制留下的 rooms[roomId]（ended=false）会让听直播 attach 到
        // 上一场的过期缓冲，用户"听到上一场的声音"。
        LiveStreamRelay.end(card.roomId)
        saveCoverIfNeeded(card, file)
        Logger.i("Recorder", "[${card.name}] [HLS] 开始录制: $file")

        val segStartLiveTime = card.liveTime
        val segStartTitle = card.title
        val stopWatch = StopWatch()
        var bytesForThisSegment = 0L
        var currentLocation = -1L
        var initWritten = false  // init segment 每文件只拼一次（提升到 while 外，避免重复 moov 损坏拼接文件）
        var m3u8Url = hlsUrl
        var consecutiveFailures = 0  // 连续失败计数（403/网络）：达到上限收尾换备线，避免同线路无限重试
        // 无新分片的空闲轮次：下播瞬间 m3u8 可能仍返回旧列表（无新分片），
        // 原实现会无限 sleep(1500)+continue，既不收尾也不落历史（FLV 有 30s readTimeout 兜底，
        // HLS 这段没有任何超时）。超过阈值就按直播状态分流。
        var idleRounds = 0

        try {
            FileOutputStream(file, true).use { fos ->
                while (!task.cancel.get()) {
                    if (shouldCut(card, segStartLiveTime, segStartTitle, stopWatch.elapsedSec(), bytesForThisSegment)) {
                        stopWatch.stop()
                        if (finalizeSegment(card, file)) {
                            // HLS 段定稿同样要标记"本会话有产物"，否则整场 HLS 录制
                            // 结束时 hadProduct=false → 历史/转封装/m4a 全部被跳过
                            markHadProduct(roomId)
                            notifySegmentEnd(roomId, afterSegmentFinalized(card, file))
                        }
                        return "cut"
                    }
                    // 拉取 m3u8（PCDN 线路走 App 指纹：无 Referer + App UA）
                    val m3u8Text = try {
                        Http.get(m3u8Url,
                            referer = if (pcdn) "" else "https://live.bilibili.com/",
                            ua = if (pcdn) Http.appUserAgent else Http.userAgent)
                    } catch (e: Exception) {
                        Logger.w("Recorder", "[${card.name}] [HLS] 拉取 m3u8 失败: ${e.message}")
                        consecutiveFailures++
                        if (consecutiveFailures >= 5) {
                            Logger.w("Recorder", "[${card.name}] [HLS] 连续失败 ${consecutiveFailures} 次，收尾换备线")
                            finishSegment(card, file)
                            return "retry_exhausted"
                        }
                        Thread.sleep(1000)
                        continue
                    }
                    if (m3u8Text.isBlank()) {
                        Thread.sleep(1000)
                        continue
                    }
                    // 二级 m3u8 处理（原版 Senior_M3U8_Analysis）
                    if (m3u8Text.contains("index.m3u8?")) {
                        val line = m3u8Text.lineSequence().firstOrNull { it.contains("index.m3u8?") }
                        if (line != null) {
                            m3u8Url = line.trim()
                            continue
                        }
                    }
                    // master playlist（多码率）：本身没有分片，必须取第一个变体的 URI 再解析。
                    // 不处理时会一直得到空分片列表 → 空转到 idle 阈值收尾 → 重取仍是 master，反复切段
                    if (!m3u8Text.contains("#EXTINF") && m3u8Text.contains("#EXT-X-STREAM-INF")) {
                        val ls = m3u8Text.lines().map { it.trim() }
                        val mi = ls.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
                        val variant = ls.getOrNull(mi + 1)
                        if (!variant.isNullOrEmpty() && !variant.startsWith("#")) {
                            m3u8Url = if (variant.startsWith("http")) variant
                                       else buildSegmentUrl(m3u8Url, variant, "m3u8")
                            Logger.i("Recorder", "[${card.name}] [HLS] 解析 master playlist，切换到 ${m3u8Url.take(80)}…")
                            continue
                        }
                    }
                    // 解析分片
                    val segments = parseM3u8(m3u8Text)
                    if (segments.isEnd && currentLocation < 0 && segments.items.isEmpty()) {
                        // 一开始就 ENDLIST：没有流。必须清掉刚创建的 0 字节文件与 files 记录，
                        // 否则每次重试都留一个空 mp4 并累进 card.files（历史 fileCount 注水）
                        Logger.w("Recorder", "[${card.name}] [HLS] 首轮即 ENDLIST，无分片")
                        try { java.io.File(file).delete() } catch (_: Exception) {}
                        card.files.remove(file)
                        card.recFile = ""
                        return null
                    }
                    // 增量下载
                    var downloadedAny = false
                    for (seg in segments.items) {
                        if (task.cancel.get()) break
                        if (seg.index > currentLocation || currentLocation < 0) {
                            // 每个文件只拼一次 init segment（EXT-X-MAP），否则重复 moov 会让拼接文件损坏
                            if (!initWritten && segments.mapUri.isNotEmpty()) {
                                val initUrl = buildSegmentUrl(m3u8Url, segments.mapUri, "mp4")
                                val initStart = fos.channel.position()
                                var okInit = false
                                // 无 init 的文件缺 moov 必坏：重试 3 次，仍失败则放弃本段（外层切线/重试），不留坏文件
                                repeat(3) {
                                    if (task.cancel.get()) return@repeat
                                    okInit = downloadSegment(initUrl, fos, stopWatch, task.cancel, pcdn) { n ->
                                        bytesForThisSegment += n
                                        card.recSize += n
                                        card.recSpeed = stopWatch.speed()
                                        notifyProgress(roomId, card.recSize, card.recSpeed)
                                    }
                                    if (okInit) return@repeat
                                    try { fos.channel.truncate(initStart) } catch (_: Exception) {}
                                    Logger.w("Recorder", "[${card.name}] [HLS] init segment 下载失败，重试中: $initUrl")
                                    Thread.sleep(1500)
                                }
                                initWritten = okInit
                                if (!okInit) {
                                    Logger.w("Recorder", "[${card.name}] [HLS] init segment 重试耗尽，放弃本段")
                                    // 不留 0 字节/残缺文件在磁盘上
                                    try { java.io.File(file).delete() } catch (_: Exception) {}
                                    card.files.remove(file)
                                    card.recFile = ""
                                    return null
                                }
                                Logger.i("Recorder", "[${card.name}] [HLS] init segment 已拼接")
                            }
                            val segUrl = buildSegmentUrl(m3u8Url, seg.fileName, seg.ext)
                            val segStart = fos.channel.position()
                            val ok = downloadSegment(segUrl, fos, stopWatch, task.cancel, pcdn) { n ->
                                bytesForThisSegment += n
                                card.recSize += n
                                card.recSpeed = stopWatch.speed()
                                notifyProgress(roomId, card.recSize, card.recSpeed)
                            }
                            if (!ok) {
                                // 分片下载失败：回退已写字节，刷新 m3u8 再试（原版 host 刷新机制）
                                try { fos.channel.truncate(segStart) } catch (_: Exception) {}
                                consecutiveFailures++
                                if (consecutiveFailures >= 5) {
                                    Logger.w("Recorder", "[${card.name}] [HLS] 连续失败 ${consecutiveFailures} 次（可能 403/线路异常），收尾换备线")
                                    finishSegment(card, file)
                                    return "retry_exhausted"
                                }
                                Thread.sleep(500)
                                break
                            }
                            consecutiveFailures = 0
                            idleRounds = 0
                            currentLocation = seg.index
                            downloadedAny = true
                        }
                    }
                    if (task.cancel.get()) break
                    if (segments.isEnd) {
                        // 收到 ENDLIST，收尾
                        if (!downloadedAny && bytesForThisSegment == 0L && currentLocation < 0) {
                            // ENDLIST 且一个分片都没下载到：清掉空的半成品，避免累积 0 字节 mp4
                            try { java.io.File(file).delete() } catch (_: Exception) {}
                            card.files.remove(file)
                            card.recFile = ""
                            return null
                        }
                        stopWatch.stop()
                        if (finalizeSegment(card, file)) {
                            markHadProduct(roomId)
                            notifySegmentEnd(roomId, afterSegmentFinalized(card, file))
                        }
                        return "cut"  // 下播由外层 live_status 判定；这里切段让外层重新取流
                    }
                    if (!downloadedAny) {
                        // 没有新分片：稍等再拉 m3u8。累计超过约 30 秒仍无新分片，
                        // 说明流已停（下播/线路无数据），收尾并按直播状态分流，避免无限空转。
                        idleRounds++
                        if (idleRounds >= 20) {
                            Logger.w("Recorder", "[${card.name}] [HLS] 连续 ${idleRounds} 轮无新分片，收尾")
                            stopWatch.stop()
                            if (finalizeSegment(card, file)) {
                                markHadProduct(roomId)
                                notifySegmentEnd(roomId, afterSegmentFinalized(card, file))
                            }
                            return if (RoomManager.getLiveStatus(roomId) != 0) "retry" else "live_ended"
                        }
                        Thread.sleep(1500)
                        continue
                    }
                    Thread.sleep(500)
                }
            }
        } catch (e: Exception) {
            Logger.w("Recorder", "[${card.name}] [HLS] 异常: ${e.message}")
        } finally {
            // 兜底：段体内有 4 处提前 return null（初始化失败/一开始就 ENDLIST/无分片失败重试耗尽），
            // 它们绕过了 finishSegment 里的 markSegmentClosed。不在这里释放的话，
            // 该房间会被永久标记为"有打开的分段文件"→ 目录再也不能迁移、录好的文件不能修复/删除。
            markSegmentClosed(card.roomId)
        }

        // 收尾（含仅录音频时的 m4a 提取；文件被外部删除则清理记录，不留幽灵条目）
        finishSegment(card, file)
        if (task.cancel.get()) return "stopped"
        // 异常/断流后按真实直播状态分流：仍开播则换新文件继续录，不能一律当"直播已结束"
        // （否则文件被修复/删除等异常打断后，录制会永久中断且轮询不会自动重启）
        return if (RoomManager.getLiveStatus(roomId) != 0) "retry" else "live_ended"
    }

    private class M3u8Result(val items: List<M3u8Segment>, val isEnd: Boolean, val mapUri: String = "")
    private data class M3u8Segment(val index: Long, val fileName: String, val ext: String)

    /** 解析 m3u8：#EXTINF 行后跟分片文件名（数字.fmp4 格式）；提取 EXT-X-MAP init segment */
    private fun parseM3u8(text: String): M3u8Result {
        val items = mutableListOf<M3u8Segment>()
        var isEnd = false
        var mapUri = ""
        val lines = text.split("\n").map { it.trim() }
        // 分片序号必须严格递增：原实现直接用文件名里的数字，遇到非数字名
        // （seg_00001.ts / PCDN 线路的随机名）全部得到 -1，
        // 下载循环的 `seg.index > currentLocation || currentLocation < 0` 恒真
        // → 每轮把全部分片重复下载一遍，文件无限膨胀
        var lastIdx = -1L
        fun nextIndex(parsed: Long?): Long {
            val v = if (parsed != null && parsed > lastIdx) parsed else lastIdx + 1
            lastIdx = v
            return v
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line == "#EXT-X-ENDLIST" -> isEnd = true
                line.startsWith("#EXT-X-MAP") -> {
                    // fmp4 init segment：必须拼在文件开头，否则拼接文件缺 moov 无法解析
                    Regex("URI=\"([^\"]+)\"").find(line)?.let { mapUri = it.groupValues[1] }
                }
                line.startsWith("#EXTINF") -> {
                    // 下一行是分片名
                    val name = lines.getOrNull(i + 1)?.trim() ?: ""
                    if (name.isNotEmpty() && !name.startsWith("#")) {
                        val idx = nextIndex(name.substringBefore('.').toLongOrNull())
                        val ext = name.substringAfterLast('.', "fmp4")
                        items.add(M3u8Segment(idx, name, ext))
                        i++
                    }
                }
                else -> {
                    // 直接文件名行（部分 m3u8 无 EXTINF）
                    if (line.isNotEmpty() && !line.startsWith("#") &&
                        line.first().isDigit() && !items.any { it.fileName == line }) {
                        val idx = nextIndex(line.substringBefore('.').toLongOrNull())
                        val ext = line.substringAfterLast('.', "fmp4")
                        items.add(M3u8Segment(idx, line, ext))
                    }
                }
            }
            i++
        }
        return M3u8Result(items, isEnd, mapUri)
    }

    /** 拼接分片 URL：m3u8 URL 去掉文件名部分 + 分片名 + 原 query */
    private fun buildSegmentUrl(m3u8Url: String, fileName: String, ext: String): String {
        // fileName 可能已是完整文件名(带扩展名,如 init.mp4)；ext 仅在裸名时补充，否则会拼出双后缀 404
        val query = m3u8Url.substringAfter('?', "")
        val base = m3u8Url.substringBefore('?')
        val basePath = base.substringBeforeLast('/')
        var url = if (fileName.contains('.')) "$basePath/$fileName" else "$basePath/$fileName.$ext"
        if (query.isNotEmpty()) url += "?$query"
        return url
    }

    /** 下载单个分片到 fos，返回是否成功 */
    private fun downloadSegment(url: String, fos: FileOutputStream, stopWatch: StopWatch, cancel: java.util.concurrent.atomic.AtomicBoolean, pcdn: Boolean = false, onBytes: (Int) -> Unit): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10000
                readTimeout = 20000
                // PCDN 节点(裸IP)走 upsig 网关：仅认 App UA 且不能带浏览器 Referer；CDN 线路保持浏览器指纹
                setRequestProperty("User-Agent", if (pcdn) Http.appUserAgent else Http.userAgent)
                if (!pcdn) setRequestProperty("Referer", "https://live.bilibili.com/")
                if (Http.cookie.isNotEmpty()) setRequestProperty("Cookie", Http.cookie)
            }
            val code = conn.responseCode
            if (code !in 200..399) return false
            val input = conn.inputStream
            val buf = ByteArray(81920)
            while (!cancel.get()) {  // 停止时立即中断，避免半个分片写入损坏文件尾部
                val read = try {
                    input.read(buf)
                } catch (e: Exception) {
                    return false
                }
                if (read < 0) break
                fos.write(buf, 0, read)
                stopWatch.add(read)
                onBytes(read)
            }
            !cancel.get()
        } catch (e: Exception) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "Live" }
        // 单段文件名上限 255 字节（f2fs/ext4）：{NAME}_{TIME}_{TITLE} 展开后中文标题
        // 很容易叠加到超长，createNewFile 抛 ENAMETOOLONG 会让整段录制失败。
        // 按 UTF-8 字节截到 180（给时间戳/扩展名留余量），不切断多字节字符
        if (cleaned.toByteArray(Charsets.UTF_8).size <= 180) return cleaned
        val sb = StringBuilder()
        var bytes = 0
        for (c in cleaned) {
            val b = c.toString().toByteArray(Charsets.UTF_8).size
            if (bytes + b > 180) break
            sb.append(c); bytes += b
        }
        return sb.toString().trim().ifEmpty { "Live" }
    }
}

/** 简易测速器 */
class StopWatch {
    private var total = 0L
    private var lastTime = System.currentTimeMillis()
    private var lastBytes = 0L
    private var curSpeed = 0L
    @Volatile private var running = true
    private val startTime = System.currentTimeMillis()

    fun add(bytes: Int) {
        if (!running) return
        total += bytes
        val now = System.currentTimeMillis()
        if (now - lastTime >= 1000) {
            curSpeed = (total - lastBytes) * 1000 / (now - lastTime)
            lastTime = now
            lastBytes = total
        }
    }

    fun elapsedSec(): Long = (System.currentTimeMillis() - startTime) / 1000
    val bytes: Long get() = total
    fun speed(): Long = curSpeed
    fun stop() { running = false }
}
