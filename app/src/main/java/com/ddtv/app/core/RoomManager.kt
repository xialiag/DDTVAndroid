package com.ddtv.app.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 房间管理器：房间 CRUD + 批量状态轮询（移植 DDTV DetectRoom.cs / room.cs get_status_info_by_uids）
 * 特性：
 *  - 按 UID 批量查询（get_status_info_by_uids），一次请求更新所有房间
 *  - 重入保护：上一轮未结束则跳过本轮（防网络卡顿雪崩）
 *  - 启动后首轮：已开播且自动录制的房间强制触发录制（IsFirst 兜底）
 *  - 开播 → 自动录制 + 弹幕 + 小心心；下播 → 停止录制
 */
object RoomManager {

    interface Listener {
        fun onRoomsChanged()
        fun onRoomUpdate(roomId: Long)
        fun onLiveStart(roomId: Long)
        fun onLiveEnd(roomId: Long)
        fun onDanmakuEvent(item: DanmakuItem)
        fun onDanmakuStatus(roomId: Long, connected: Boolean, msg: String)
        fun onLog(roomId: Long, level: String, msg: String)
        fun onHeartbeatLog(msg: String)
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

    /** 多监听器注册（MainActivity 推 UI、LiveService 推通知，互不覆盖） */
    fun addListener(l: Listener) {
        synchronized(listeners) { listeners.add(l) }
    }

    fun removeListener(l: Listener) {
        synchronized(listeners) { listeners.remove(l) }
    }

    private fun notifyRoomsChanged() = synchronized(listeners) { listeners.toList() }.forEach { it.onRoomsChanged() }
    private fun notifyRoomUpdate(roomId: Long) = synchronized(listeners) { listeners.toList() }.forEach { it.onRoomUpdate(roomId) }
    private fun notifyLiveStart(roomId: Long) = synchronized(listeners) { listeners.toList() }.forEach { it.onLiveStart(roomId) }
    private fun notifyLiveEnd(roomId: Long) = synchronized(listeners) { listeners.toList() }.forEach { it.onLiveEnd(roomId) }
    private fun notifyDanmaku(item: DanmakuItem) = synchronized(listeners) { listeners.toList() }.forEach { it.onDanmakuEvent(item) }
    private fun notifyDanmakuStatus(roomId: Long, connected: Boolean, msg: String) = synchronized(listeners) { listeners.toList() }.forEach { it.onDanmakuStatus(roomId, connected, msg) }
    private fun notifyLog(roomId: Long, level: String, msg: String) = synchronized(listeners) { listeners.toList() }.forEach { it.onLog(roomId, level, msg) }
    private fun notifyHeartbeat(msg: String) = synchronized(listeners) { listeners.toList() }.forEach { it.onHeartbeatLog(msg) }

    private val rooms = ConcurrentHashMap<Long, RoomCard>()
    private val danmakuClients = ConcurrentHashMap<Long, DanmakuClient>()
    /** 弹幕"放弃重试"冷却：DanmakuClient 报「连接失败，点击重试」时记时刻，
     *  避免轮询补位每 15s 重建一个内部又要重试 3 次的 client（成倍的风控压力）。 */
    private val danmakuCooldown = ConcurrentHashMap<Long, Long>()
    private const val DANMAKU_COOLDOWN_MS = 5 * 60 * 1000L
    private val lock = Any()

    /** 录制历史（对应原版 Detect.histories，内存 + prefs 持久化，最多保留 100 条） */
    private val historyItems = mutableListOf<HistoryItem>()

    @Volatile var settings = AppSettings()

    /** 应用级 context（FileProvider URI 生成等） */
    @Volatile private var appContext: Context? = null

    @Volatile private var pollThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val pollingNow = AtomicBoolean(false)
    @Volatile private var isFirstRound = true

    private lateinit var prefs: SharedPreferences

    /** 应用私有录制目录 */
    @Volatile var outputDir: java.io.File = java.io.File("")

    private val inited = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var initAt = System.currentTimeMillis()

    private val initLock = Any()

    /**
     * 幂等初始化：LiveService/BootReceiver 冷启动路径（无 Activity）也会调。
     *
     * 关键：只有**初始化成功**才置 inited。原实现先 CAS 置位再干活，一旦首次调用
     * 中途抛异常（如 CE 未解锁导致目录操作失败），后续所有调用都被跳过 →
     * rooms 永久为空 → 状态栏"0 个直播间"、开播不触发录制，且无法自愈。
     */
    fun init(context: Context) {
        if (inited.get()) return
        synchronized(initLock) {
            if (inited.get()) return
            try {
                doInit(context)
                inited.set(true)
            } catch (e: Exception) {
                // 允许下次（Activity 启动 / 下一轮服务重建）重试
                Logger.e("Room", "初始化失败，将在下次启动重试: ${e.message}")
            }
        }
    }

    private fun doInit(context: Context) {
        prefs = context.getSharedPreferences("ddtv_settings", Context.MODE_PRIVATE)
        appContext = context.applicationContext
        // 优先恢复用户选择的录制目录，无效则回退应用私有目录。
        // 回退必须留痕：「配置说 A、实际写 B」的静默漂移会让用户以为设置页的路径生效了。
        val saved = prefs.getString("output_dir", "") ?: ""
        // getExternalFilesDir 在 CE 未解锁（开机早期）/SD 卡不可用时返回 null：
        // 直接 File(null, "DDTV") 会退化成相对路径 "DDTV"（当前工作目录不可写），
        // 后续录制全部失败且报错隐蔽。必须回退到内部私有目录。
        val externalBase = context.getExternalFilesDir(null) ?: context.filesDir
        val fallback = java.io.File(externalBase, "DDTV").apply { mkdirs() }
        outputDir = if (saved.isNotEmpty()) {
            val want = java.io.File(saved)
            want.takeIf { it.isDirectory || it.mkdirs() } ?: run {
                val hasManage = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
                    android.os.Environment.isExternalStorageManager()
                Logger.w("Room", if (hasManage)
                    "录制目录不可用，已回退私有目录: $saved -> ${fallback.absolutePath}"
                else
                    "录制目录无写入权限（需「所有文件访问」），已回退私有目录: $saved -> ${fallback.absolutePath}")
                fallback
            }
        } else fallback
        loadSettings()
        // 一次性迁移（0.7.85）：0.7.79 及更早的"设置整体替换"缺陷会把一批开关
        // 静默写成 false 并持久化。其中 keep_alive_job 关闭后，进程被系统杀掉
        // 就不会再有 JobScheduler 兜底拉起 —— 用户感知就是"后台莫名其妙没了、
        // 录制中断、重新打开状态栏是旧的"。检测到曾被写坏就恢复默认并留痕。
        try {
            if (!prefs.getBoolean("migrated_keepalive_v85", false)) {
                prefs.edit().putBoolean("migrated_keepalive_v85", true).apply()
                if (!settings.keepAliveJob) {
                    settings = settings.copy(keepAliveJob = true)
                    prefs.edit().putBoolean("keep_alive_job", true).apply()
                    Logger.w("Room", "检测到后台保活曾被旧版本的设置缺陷关闭，已恢复为开启（可在设置中关闭）")
                }
            }
        } catch (_: Exception) {}
        loadRooms()
        // 启动清理：迁移上次会话遗留的占位目录（名字已持久化的房间），避免 Room<id> 目录堆积
        try { rooms.values.forEach { migratePlaceholderFolder(it) } } catch (_: Exception) {}
        loadHistories()
        LiveRecorder.outputRoot = outputDir
        LiveRecorder.applySettings(settings)
        // 保活兜底开关即时生效：关→取消 Job；开→重新注册
        appContext?.let { if (settings.keepAliveJob) KeepAlive.schedule(it) else KeepAlive.cancel(it) }
    }

    /**
     * 切换录制目录（设置页文字输入后回调）。
     * @return 错误信息（空 = 成功）
     */
    fun setOutputDir(path: String): String? {
        val dir = java.io.File(path)
        if (!dir.exists() && !dir.mkdirs()) {
            // 区分权限问题：Android 11+ 无「所有文件访问」授权时公共目录创建必然失败
            val hasManage = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
                android.os.Environment.isExternalStorageManager()
            return if (!hasManage)
                "无写入权限：Android 11+ 需先授权「所有文件访问」才能创建该目录"
            else "目录创建失败: $path"
        }
        if (!dir.isDirectory) return "不是目录: $path"
        if (!dir.canWrite()) return "目录不可写: $path"
        outputDir = dir
        LiveRecorder.outputRoot = dir
        prefs.edit().putString("output_dir", dir.absolutePath).apply()
        Logger.i("Room", "录制目录已切换: ${dir.absolutePath}")
        return null
    }

    // ============ 房间 CRUD ============

    fun getRooms(): List<RoomCard> = rooms.values.sortedBy { it.roomId }

    fun getRoom(roomId: Long): RoomCard? = rooms[roomId]

    fun getLiveStatus(roomId: Long): Int = rooms[roomId]?.liveStatus ?: 0

    /**
     * 异步添加房间（桥层调用，避免网络请求阻塞 WebView JS 线程）。
     * 立即返回 (code, msg)：1=已入队受理；-1=参数非法。实际结果经 rooms_changed/toast 事件回推。
     */
    fun addRoomAsync(input: String): Pair<Int, String> {
        val id = input.trim()
        if (id.isEmpty() || !id.all { it.isDigit() }) return -1 to "无法解析房间号/短号/UID"
        Thread({
            try {
                when (addRoom(id)) {
                    1 -> { notifyRoomsChanged(); Logger.i("Room", "房间添加成功: $id") }
                    0 -> pushToast("房间已存在")
                    else -> pushToast("无法解析房间号/短号/UID")
                }
            } catch (e: Exception) {
                pushToast("添加失败: ${e.message}")
            }
        }, "AddRoom").apply { isDaemon = true; start() }
        return 1 to "正在添加…"
    }

    /** 推送一条 toast 事件给 JS（UI 失败反馈；此前这类提示只进日志，用户看不到） */
    fun pushToast(msg: String, level: String = "warn") {
        toastListener?.invoke(msg, level)
    }

    @Volatile var toastListener: ((String, String) -> Unit)? = null

    fun addRoom(input: String): Int {
        val id = input.trim()
        if (!id.all { it.isDigit() }) return -1
        // 20 位以上的纯数字串会让 toLong 抛 NumberFormatException（未经 catch 的调用链直接崩）
        val num = id.toLongOrNull() ?: return -1
        // 网络请求（roomInit / uid→roomId）放到锁外：原实现整段持 lock，弱网时
        // 阻塞 removeRoom/updateRoom/批量导入等所有房间操作。
        val already = rooms.values.find { it.roomId == num || (it.shortId != 0L && it.shortId == num) }
        if (already != null) return 0
        val info = BiliLiveApi.roomInit(num)
        if (info == null) {
            val roomIdByUid = BiliLiveApi.getRoomIdByUid(num) ?: return -1
            val info2 = BiliLiveApi.roomInit(roomIdByUid) ?: return -1
            val (code, card) = synchronized(lock) { addCardLocked(info2, num) }
            card?.let { finalizeAddedCard(it) }
            return code
        }
        val (code, card) = synchronized(lock) { addCardLocked(info, num) }
        card?.let { finalizeAddedCard(it) }
        return code
    }
    /**
     * 建卡（**调用方必须持有 lock**，且这里的实现禁止任何网络请求）。
     * @return (code, 新卡片)；code: 1=成功 0=已存在 -1=数据无效
     */
    private fun addCardLocked(info: JSONObject, inputNum: Long): Pair<Int, RoomCard?> {
        val realRoomId = Json.objLong(info, "room_id", inputNum)
        if (realRoomId == 0L) return -1 to null
        if (rooms.containsKey(realRoomId)) return 0 to null
        val card = RoomCard(
            roomId = realRoomId,
            shortId = Json.objLong(info, "short_id", 0),
            uid = Json.objLong(info, "uid", 0),
            liveStatus = Json.objInt(info, "live_status", 0),
            name = "房间 $realRoomId",
            autoRecord = settings.autoRecordDefault,
            quality = settings.defaultQuality,
            danmakuOpen = settings.danmakuDefault,
        )
        rooms[realRoomId] = card
        saveRooms()
        return 1 to card
    }

    /**
     * 补全详情并启动弹幕/录制（**必须在锁外调用**）。
     * 原实现把 getRoomDetail（网络，最长 30s）放在 lock 内，弱网时会阻塞
     * removeRoom/updateRoom/轮询等所有房间操作；且锁内同步分发监听器在多线程下有死锁面。
     */
    private fun finalizeAddedCard(card: RoomCard) {
        // 锁定期间的网络补全可能耗时几十秒；这段时间里用户可能已把该房间删掉。
        // 不校验就会把卡 saveRooms() 写回 prefs（删了又复活），并 ensureRecording
        // 起一个没人管的孤儿录制线程（不在 rooms 里，轮询安全网也扫不到）。
        if (rooms[card.roomId] !== card) {
            Logger.i("Room", "房间 ${card.roomId} 已在补全期间被移除，跳过后续启动")
            return
        }
        // 补全主播名/标题（room_init 不含名字；不取的话录制目录会先用"房间 X"占位）
        // 失败也不阻塞添加：名字会在轮询/手动刷新时补上，占位目录随后自动迁移
        try {
            val detail = BiliLiveApi.getRoomDetail(card.roomId)
            if (detail != null) {
                // 名字绝不允许空（空名会导致录制目录变 Room<id>）：detail 拿不到就用占位，轮询补全后自动迁移
                card.name = detail.uploader.ifEmpty { "房间 ${card.roomId}" }
                card.title = detail.title
                card.cover = detail.cover
                card.areaName = detail.area
                card.areaId = detail.areaId
                card.popularity = detail.online
                // 再次校验：getRoomDetail 期间房间也可能被删
                if (rooms[card.roomId] === card) {
                    saveRooms()
                    notifyRoomsChanged()
                }
            }
        } catch (_: Exception) {}
        // 启停前最后确认一次
        if (rooms[card.roomId] !== card) return
        // 添加时已真实开播(status=1) → 立即启动弹幕/录制，不等下一轮轮询；
        // 轮播(2)不录制不连弹幕，等真实开播
        // 并把 liveStatusPrev 置为已开播，避免首轮轮询重复触发"开播了"事件
        if (card.liveStatus == 1) {
            card.liveStatusPrev = true
            ensureDanmaku(card)
            if (card.autoRecord) ensureRecording(card)
            if (heartbeatAllowed()) WatchHeartbeat.register(card.roomId, card.uid)
        }
    }

    /**
     * 从搜索结果直接建卡（名字/头像/标题已知，无需 room_init 补全，也不会有“房间 xxx”占位期）
     */
    fun addRoomFromSearch(u: SearchLiveUser): Int {
        if (u.roomId <= 0) return -1
        // 锁内只建卡 + 落盘；通知与启停动作（会同步回调监听器/起线程）放到锁外，
        // 避免"持 lock 分发事件"与订阅者回问 RoomManager 构成死锁面。
        val card = synchronized(lock) {
            if (rooms.containsKey(u.roomId)) return 0
            val c = RoomCard(
                roomId = u.roomId,
                shortId = u.shortId,
                uid = u.uid,
                name = u.uname.ifEmpty { "房间 ${u.roomId}" },
                face = u.face,
                title = u.title,
                liveStatus = u.liveStatus,
                popularity = u.online,
                autoRecord = settings.autoRecordDefault,
                quality = settings.defaultQuality,
                danmakuOpen = settings.danmakuDefault,
            )
            rooms[u.roomId] = c
            saveRooms()
            c
        }
        notifyRoomsChanged()
        // 添加时已真实开播(status=1) → 立即启动弹幕/录制，不等下一轮轮询；轮播(2)不录制
        if (card.liveStatus == 1) {
            card.liveStatusPrev = true
            ensureDanmaku(card)
            if (card.autoRecord) ensureRecording(card)
            if (heartbeatAllowed()) WatchHeartbeat.register(card.roomId, card.uid)
        }
        return 1
    }

    /** 批量添加（关注导入用） */
    fun addRoomsBatch(uidList: List<Long>): Int {
        // 并行解析 uid→房间信息（网络请求不持锁）：勾选多个在播 UP 时逐个 roomInit 会串行等待
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(4, maxOf(uidList.size, 1)))
        val resolved = java.util.concurrent.ConcurrentLinkedQueue<Triple<Long, Long, JSONObject>>()
        uidList.forEach { uid ->
            if (uid <= 0) return@forEach
            pool.execute {
                try {
                    val roomId = BiliLiveApi.getRoomIdByUid(uid) ?: return@execute
                    val info = BiliLiveApi.roomInit(roomId) ?: return@execute
                    resolved.add(Triple(uid, roomId, info))
                } catch (_: Exception) {}
            }
        }
        pool.shutdown()
        try { pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        // 串行落地卡片（保持 uid 去重）：锁内只建卡，网络补全在锁外
        val newCards = ArrayList<RoomCard>()
        resolved.forEach { (uid, roomId, info) ->
            synchronized(lock) {
                if (rooms.values.any { it.uid == uid }) return@forEach
                val (code, card) = addCardLocked(info, roomId)
                if (code == 1 && card != null) newCards.add(card)
            }
        }
        newCards.forEach { finalizeAddedCard(it) }
        if (newCards.isNotEmpty()) {
            saveRooms()
            notifyRoomsChanged()
        }
        return newCards.size
    }

    /**
     * 批量添加（关注导入用，带房间号版本）。
     * 直播中的关注在拉取时已带 roomId（jump_url 提取），直接使用避免再调
     * x/relation/stat 转换（该接口在风控下易失败，导致"正在开播导入失败"）。
     * roomId 为 0 的仍走 uid 转换兜底。
     * 并行解析（网络请求不持锁），完成后串行落地卡片。
     */
    fun addRoomsBatchWithRoomIds(items: List<Pair<Long, Long>>): Int {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(4, maxOf(items.size, 1)))
        val resolved = java.util.concurrent.ConcurrentLinkedQueue<Triple<Long, Long, JSONObject>>()
        items.forEach { (uid, roomId) ->
            if (uid <= 0) return@forEach
            pool.execute {
                try {
                    val rid = if (roomId > 0) roomId else (BiliLiveApi.getRoomIdByUid(uid) ?: return@execute)
                    val info = BiliLiveApi.roomInit(rid) ?: return@execute
                    resolved.add(Triple(uid, rid, info))
                } catch (_: Exception) {}
            }
        }
        pool.shutdown()
        try { pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        val newCards = ArrayList<RoomCard>()
        resolved.forEach { (uid, rid, info) ->
            synchronized(lock) {
                if (rooms.values.any { it.uid == uid }) return@forEach
                val (code, card) = addCardLocked(info, rid)
                if (code == 1 && card != null) newCards.add(card)
            }
        }
        newCards.forEach { finalizeAddedCard(it) }
        if (newCards.isNotEmpty()) {
            saveRooms()
            notifyRoomsChanged()
        }
        return newCards.size
    }

    /** 批量刷新房间详细信息（标题/主播名/封面等），并更新直播状态（单个房间手动刷新用） */
    fun refreshRoomInfo(roomId: Long) {
        try {
            val card = rooms[roomId] ?: return
            val info = BiliLiveApi.roomInit(roomId) ?: return
            applyRoomInit(card, info)
            // 拉详情（标题/封面/主播名）
            val nameBefore = card.name
            try {
                val detail = BiliLiveApi.getRoomDetail(roomId)
                if (detail != null) {
                    card.title = detail.title
                    card.cover = detail.cover
                    card.name = detail.uploader.ifEmpty { card.name.ifEmpty { "房间 ${card.roomId}" } }
                    card.areaName = detail.area
                    card.areaId = detail.areaId
                    card.popularity = detail.online
                }
            } catch (_: Exception) {}
            if (card.name != nameBefore) saveRooms()  // 轮询/刷新补上的名字要持久化，否则重启又回占位
            migratePlaceholderFolder(card)
            notifyRoomUpdate(roomId)
        } catch (e: Exception) {
            Logger.w("Room", "刷新房间 $roomId 失败: ${e.message}")
        }
    }

    /** 将 room_init 数据应用到卡片（不触发事件） */
    private fun applyRoomInit(card: RoomCard, info: JSONObject) {
        card.liveStatus = Json.objInt(info, "live_status", card.liveStatus)
        card.liveTime = Json.objLong(info, "live_time", card.liveTime)
        card.uid = Json.objLong(info, "uid", card.uid)
        card.shortId = Json.objLong(info, "short_id", card.shortId)
    }

    /** 将 get_status_info_by_uids 的数据应用到卡片 */
    private fun applyStatusInfo(card: RoomCard, data: JSONObject) {
        val nameBefore = card.name
        card.liveStatus = Json.objInt(data, "live_status", card.liveStatus)
        card.liveTime = Json.objLong(data, "live_time", card.liveTime)
        card.title = Json.obj(data, "title", card.title)
        card.uid = Json.objLong(data, "uid", card.uid)
        card.shortId = Json.objLong(data, "short_id", card.shortId)
        card.popularity = Json.objLong(data, "online", card.popularity)
        card.areaName = Json.obj(data, "area_v2_name", card.areaName)
        // 电台/聊天室分区识别（实测 2026-09-07 get_status_info_by_uids 带 area_v2_id；
        // 192=聊天电台 190=唱见电台 817=男声电台 818=交友 819=点唱 820=兴趣 943=找人玩）。
        // 仅作 UI 提示与首次识别默认值（audioOnly=true 省流量），不强制——用户可随时关闭
        val wasVoice = card.voiceRoom
        card.voiceRoom = isVoiceArea(Json.objInt(data, "area_v2_id", 0).toLong())
        var audioOnlyDefaulted = false
        if (card.voiceRoom && !wasVoice && !card.audioOnly) {
            card.audioOnly = true
            audioOnlyDefaulted = true
        }
        card.name = Json.obj(data, "uname", "").ifEmpty { card.name }
        card.face = Json.obj(data, "face", card.face)
        card.cover = Json.obj(data, "cover_from_user", card.cover).ifEmpty { Json.obj(data, "keyframe", card.cover) }
        if (audioOnlyDefaulted) {
            // 让用户知道这次静默切换：纯音频会少录整段视频（电台分区通常无视频流，
            // 但分区内确有个别有视频），不提示的话用户只会觉得"录出来的文件没画面"。
            notifyLog(card.roomId, "info", "检测到语音分区(${card.areaName})，已默认开启「仅录音频」（可在房间设置关闭）")
            Logger.i("Room", "[${card.name}] 语音分区自动开启仅录音频")
        }
        if (card.name != nameBefore || audioOnlyDefaulted) saveRooms()  // 轮询补上的主播名/默认值必须持久化，否则重启又回占位目录
        migratePlaceholderFolder(card)
    }

    /** 语音直播间判定：B 站电台/聊天室分区（area_v2_id，实测 2026-09-07）。
     *  这类房间只有音频流，只能强制「仅录音频」；playurl 的 all_special_types 为 32(电台)/71(聊天室)。 */
    private fun isVoiceArea(areaId: Long): Boolean = areaId in setOf(190L, 192L, 817L, 818L, 819L, 820L, 943L)

    /** 把“房间 <id>/Room<id>”占位目录迁移为真实主播名目录；目标已存在时合并内容
     *  force=true：由录制器在段边界调用（上一个分片已关闭，无打开句柄，可安全迁移），绕过录制中保护
     *
     *  占位名（空/"房间 X"/"RoomX"）时无法迁移（没有真名可迁），只把历史遗留的
     *  “房间 <id>”目录归一化为 Room<id> 统一形态，等真名刷出后的下一次调用再迁移。
     *  目录命名（RoomCard.dirName()）保证新录制目录只可能是真名或 Room<id>。 */
    fun migratePlaceholderFolder(card: RoomCard, force: Boolean = false) {
        val root = outputDir
        if (!root.isDirectory) return
        // 守卫改为"是否仍有打开的分段文件"：force=true 只表示"可跨段迁移"，
        // 不能绕过句柄检查。否则 rename 走目录后，正在写的句柄仍指向旧 inode，
        // 段收尾时路径已不存在 → 整段录制丢失（fixFlvTail/阈值/音频提取全部跳过）。
        if (LiveRecorder.hasOpenSegment(card.roomId)) return
        if (!force && LiveRecorder.isRecording(card.roomId)) return
        val name = card.name.trim()
        if (name.isEmpty() || name.startsWith("房间 ") || name.startsWith("Room")) {
            val ph = java.io.File(root, "房间 ${card.roomId}")
            val roomDir = java.io.File(root, "Room${card.roomId}")
            if (ph.isDirectory && !roomDir.exists() && ph.renameTo(roomDir)) {
                Logger.i("Room", "占位目录归一化: ${ph.name} → ${roomDir.name}")
            }
            return
        }
        val target = java.io.File(root, sanitizeFileName(name))
        listOf("房间 ${card.roomId}", "Room${card.roomId}").forEach { old ->
            val oldDir = java.io.File(root, old)
            if (!oldDir.isDirectory) return@forEach
            try {
                if (!target.exists()) {
                    if (oldDir.renameTo(target)) {
                        Logger.i("Room", "录制目录已改名: $old → ${target.name}")
                    }
                } else {
                    // 目标已存在（名字就绪后录过新段）：把占位目录内容合并进目标，同名文件保留目标
                    // 合并后清掉移空的子目录，否则旧目录永远非空、空壳残留（历史 bug：日期目录同名时子文件
                    // 移走但空目录不删，Room<id> 一直留着）
                    oldDir.listFiles()?.forEach { child ->
                        val dest = java.io.File(target, child.name)
                        if (child.isDirectory) {
                            if (!dest.exists()) {
                                child.renameTo(dest)
                            } else {
                                child.listFiles()?.forEach { f ->
                                    val d2 = java.io.File(dest, f.name)
                                    if (!d2.exists()) f.renameTo(d2)
                                }
                                if (child.listFiles()?.isEmpty() == true && child.delete()) {
                                    Logger.d("Room", "合并后清理空子目录: $old/${child.name}")
                                }
                            }
                        } else {
                            if (!dest.exists()) child.renameTo(dest)
                        }
                    }
                    if (oldDir.listFiles()?.isEmpty() == true && oldDir.delete()) {
                        Logger.i("Room", "录制目录已合并: $old → ${target.name}")
                    } else {
                        Logger.w("Room", "占位目录合并未清空，留待下次迁移: $old → ${target.name}")
                    }
                }
            } catch (_: Exception) {}
        }
    }

    fun removeRoom(roomId: Long) {
        // 锁内只做内存移除与快照：saveDanmakuFile 会读整份 jsonl 并写 json+多份 CSV，
        // 原先放在锁内会让弹幕量大的直播"删房间"持锁数百 ms~数秒，
        // addRoom/updateRoom/轮询全部排队，且 removeRoom 由同步桥调用 → WebView 一起卡住。
        val card = synchronized(lock) {
            danmakuBuffer.remove(roomId)  // 清理弹幕缓冲，释放内存
            liveDanmakuCount.remove(roomId)
            roomInitFallbackAt.remove(roomId)
            liveDanmakuCapped.remove(roomId)
            liveDanmakuFiles.remove(roomId)?.let { try { it.delete() } catch (_: Exception) {} }
            danmakuCooldown.remove(roomId)  // 否则重新添加该房间时冷却会错误生效
            danmakuStatus.remove(roomId)
            rooms.remove(roomId)
        } ?: return
        // 锁外：停线程、持久化房间表（这两步快，保持同步以让 UI 立刻响应）
        try { stopRecording(card) } catch (_: Exception) {}
        try { stopDanmaku(roomId) } catch (_: Exception) {}
        try { WatchHeartbeat.unregister(roomId) } catch (_: Exception) {}
        try { LiveRecorder.forgetRoom(roomId) } catch (_: Exception) {}
        saveRooms()
        notifyRoomsChanged()
        // 弹幕存档写盘（读整份 jsonl + 写 json + 4 份 CSV）放到后台：
        // removeRoom 由同步桥调用，terminate 在 JS 线程执行会让 WebView 冻结数百 ms~数秒（ANR）。
        Thread({
            try { saveDanmakuFile(card) } catch (_: Exception) {}
        }, "RemoveRoomSave-$roomId").apply { isDaemon = true; start() }
    }

    fun updateRoom(roomId: Long, block: (RoomCard) -> Unit) {
        val card = rooms[roomId] ?: return
        try {
            block(card)
        } catch (e: Exception) {
            // block 内的副作用（如 ensureDanmaku 建连接）可能抛异常：
            // 此时不能跳过 saveRooms，否则内存已改一半而磁盘仍旧值，重启后"设置回退"
            Logger.w("Room", "updateRoom 回调异常 room=$roomId: ${e.message}")
        }
        // 复核存在性：block 期间该房间可能已被 removeRoom 摘除，
        // 此时再 saveRooms 会把已删房间写回 prefs（重启后"删掉的房间又出现"）
        if (rooms[roomId] !== card) return
        saveRooms()
        notifyRoomUpdate(roomId)
    }

    // ============ 轮询检测（移植 DetectRoom.RoomLoopDetection） ============

    private val pollLock = Any()
    /**
     * 单房间 room_init 兜底的最小间隔。批量接口失败后原实现对"每个房间每一轮"都兜底一次，
     * 17 个房间 × 15 秒 = 68 次/分钟，直接把 IP 打进 B 站 412，之后连批量接口也永久失败
     * （雪崩）。限到每房间 1 次/分钟：兜底请求量降 4 倍，仍能保证 1 分钟内状态收敛。
     */
    private val roomInitFallbackAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private const val FALLBACK_MIN_INTERVAL_MS = 60_000L
    /** 上次自动降频提示的目标间隔（避免每轮刷日志） */
    @Volatile private var lastAutoThrottleNote = 0L

    /** 轮询健康：最近一次"至少一个房间状态成功更新"的时刻与连续失败轮数（0 起） */
    @Volatile private var pollLastOkAt = 0L
    @Volatile private var pollFailStreak = 0

    /** 轮询是否已"明显陈旧"：连续 2 轮无任何状态更新，或距上次成功超过 3 个间隔。
     *  接口 4xx/断网时前端不能把"状态未知"显示成"0 个直播间"——用户会以为房间被删了。 */
    fun pollHealthJson(): String {
        val now = System.currentTimeMillis()
        val interval = (settings.pollInterval.coerceIn(5, 3600)) * 1000L
        val stale = pollFailStreak >= 2 ||
            (pollLastOkAt > 0 && now - pollLastOkAt > interval * 3) ||
            (pollLastOkAt == 0L && now - initAt > interval * 3)
        return org.json.JSONObject().apply {
            put("stale", stale)
            put("lastOkAt", pollLastOkAt)
            put("failStreak", pollFailStreak)
        }.toString()
    }

    fun startPolling() {
        synchronized(pollLock) {
            if (running.getAndSet(true)) return
            // 与 stopPolling 共用 pollLock：防止 stop 先置 false 后被 start 覆盖
            // 新线程句柄时，stop 的 interrupt 打到新线程 → 轮询永久死亡且 running=true
            val t = Thread({
            Logger.i("Room", "轮询检测启动，间隔 ${settings.pollInterval}s，首轮强制触发已开播房间")
            while (running.get()) {
                // 重入保护：上一轮未结束则跳过本轮
                if (pollingNow.compareAndSet(false, true)) {
                    // pollOnce 返回是否"至少成功更新了一个房间"：全失败时累加 streak，
                    // 供前端把状态栏从"0 个直播间"改成"状态获取失败"
                    var anyOk = false
                    try {
                        anyOk = pollOnce()
                    } catch (e: Exception) {
                        Logger.w("Room", "轮询异常: ${e.message}")
                    } finally {
                        if (anyOk) { pollLastOkAt = System.currentTimeMillis(); pollFailStreak = 0 }
                        else pollFailStreak++
                        pollingNow.set(false)
                        isFirstRound = false
                    }
                }
                try {
                    // 连续失败退避：接口被风控时按原间隔继续打只会让 IP 越陷越深。
                    // 失败 >=3 轮后间隔放大 4 倍（上限 5 分钟），恢复成功即回到正常间隔
                    val base = settings.pollInterval.coerceIn(5, 3600)
                    // 房间多时自动降频：批量状态查询是 1 次/轮，但"每分钟请求数"里
                    // 轮询本身仍随间隔线性增长。>10 房间至少 30s、>20 房间至少 60s，
                    // 把稳态请求量压在 B 站安全区间（用户手动设更小也按此下限走）
                    val roomCount = rooms.size
                    val autoMin = if (!settings.autoThrottle) 0L else when {
                        roomCount > 20 -> 60L
                        roomCount > 10 -> 30L
                        else -> 0L
                    }
                    val baseEff = maxOf(base.toLong(), autoMin)
                    if (autoMin > base.toLong() && lastAutoThrottleNote != autoMin) {
                        lastAutoThrottleNote = autoMin
                        Logger.i("Room", "监控 $roomCount 个房间，轮询自动降频到 ${autoMin}s（可在设置调整）")
                    }
                    val eff = if (pollFailStreak >= 3) minOf(baseEff * 4, 300L) else baseEff
                    if (eff != baseEff) Logger.w("Room", "轮询连续失败 ${pollFailStreak} 轮，退避到 ${eff}s")
                    // 抖动 ±15%：严格等间隔的请求序列是很强的机器人特征
                    val jitter = 0.85 + java.util.Random().nextDouble() * 0.3
                    Thread.sleep((eff * 1000L * jitter).toLong())
                } catch (_: InterruptedException) { break }
            }
            }, "RoomPoll").also { it.isDaemon = true; it.start() }
            pollThread = t
        }
    }

    fun stopPolling() {
        synchronized(pollLock) {
            running.set(false)
            // 先取本地句柄再置 null：两步都在锁内，杜绝 interrupt 打到新线程
            pollThread?.interrupt()
            pollThread = null
        }
    }

    private fun pollOnce(): Boolean {
        val list = getRooms()
        if (list.isEmpty()) return true   // 无房间不算失败
        var anyUpdated = false
        // 批量查询（按 UID）
        val statusMap = BiliLiveApi.getStatusInfoByUids(list.map { it.uid })
        list.forEach { card ->
            // 逐房间隔离：单个房间的监听器回调/兜底请求抛异常时，
            // 不能中断本轮对其它房间的状态更新（否则后面的房间全被跳过，状态半提交）
            try {
            val data = statusMap[card.uid]
            if (data != null) {
                applyStatusInfo(card, data)
                anyUpdated = true
                checkLiveTransition(card)
            } else {
                // UID 查询失败（如未登录或接口异常）→ 单房间 room_init 兜底。
                // 两条保护，避免把 IP 打进 412（雪崩）：
                //   1) 只兜底"在播/录制中"房间——未开播房间等批量接口恢复即可，
                //      否则 17 个房间会一起扇出
                //   2) 单房间限频 1 次/分钟
                val important = card.liveStatus != 0 || LiveRecorder.isRecording(card.roomId)
                val now = System.currentTimeMillis()
                val lastTry = roomInitFallbackAt[card.roomId] ?: 0L
                if (important && now - lastTry >= FALLBACK_MIN_INTERVAL_MS) {
                    roomInitFallbackAt[card.roomId] = now
                    try {
                        val info = BiliLiveApi.roomInit(card.roomId)
                        if (info != null) {
                            applyRoomInit(card, info)
                            anyUpdated = true
                            checkLiveTransition(card)
                        }
                    } catch (_: Exception) {}
                }
            }
            notifyRoomUpdate(card.roomId)
            // 安全网：真实直播(status 1)未断但录制意外停止（线程异常、文件被外部删除等）时自动重启；手动停止的房间不打扰。
            // 轮播(2)不自动重启：无流轮播房会无限"获取流失败"循环（有流的轮播由开播事件/状态切换拉起）
            if (card.liveStatus == 1 && card.autoRecord && !LiveRecorder.isRecording(card.roomId) && !card.manualStop) {
                ensureRecording(card)
            }
            // 安全网（弹幕）：开播边沿若因并发上限被跳过，名额释放后不会有第二次机会
            // （liveStatusPrev 已置 true，不会再进开播分支），故每轮补连。
            if (card.liveStatus == 1 && card.danmakuOpen
                && !danmakuClients.containsKey(card.roomId)
                && !inDanmakuCooldown(card.roomId)) {
                ensureDanmaku(card)
            }
            // 安全网（小心心）：会话因连续失败退出后补位。条件内联短路，登录检查放最后。
            if (card.liveStatus == 1 && settings.heartbeatGlobal && !WatchHeartbeat.isActive(card.roomId)
                && !WatchHeartbeat.inCooldown(card.roomId)   // 连续失败后 5 分钟内不重试，避免风暴
                && AccountManager.isLoggedIn()) {            // 登录检查放最后：最重的调用，最少触发
                WatchHeartbeat.register(card.roomId, card.uid)
            }
            } catch (e: Exception) {
                Logger.w("Room", "[${card.name}] 轮询处理异常: ${e.message}")
            }
        }
        return anyUpdated
    }

    /** 开播/下播事件判定（含首轮强制触发）；轮播(2)不算直播：不录制/不连弹幕/不上报心跳 */
    private fun checkLiveTransition(card: RoomCard) {
        val isLive = card.liveStatus == 1
        val wasLive = card.liveStatusPrev
        if (isLive && !wasLive) {
            // 开播（日志经 notifyLog 打一条;不再单独 Logger.i 避免前端/DebugServer 双打）
            card.manualStop = false  // 新一轮直播：清除手动停止标记，恢复自动录制
            notifyLog(card.roomId, "info", "检测到开播: ${card.title}")
            // 首轮（App 刚启动/重启）不推"开播"系统通知：
            // liveStatusPrev 不持久化，重启后所有正在直播的房间都会被判定成"刚刚开播"，
            // 用户会收到一串莫名其妙的开播提醒。仅静默建立状态与录制/弹幕。
            if (!isFirstRound) notifyLiveStart(card.roomId)
            card.liveStatusPrev = true
            if (card.autoRecord) ensureRecording(card)
            ensureDanmaku(card)
            // 小心心：开播即上报（挂机，无需正在听）；总开关关闭时不注册
            if (heartbeatAllowed()) WatchHeartbeat.register(card.roomId, card.uid)
        } else if (!isLive && wasLive) {
            // 下播（日志经 notifyLog 打一条"直播结束";不再单独 Logger.i 避免前端/DebugServer 双打）
            notifyLog(card.roomId, "info", "直播结束")
            card.liveStatusPrev = false
            stopRecording(card)
            stopDanmaku(card.roomId)  // 下播即断开弹幕，避免对已下播房间持续重连/显示"连接中"
            WatchHeartbeat.unregister(card.roomId)  // 下播即停观看心跳，避免多跑一个间隔的 E/X 与残留 session 阻塞再开播的 re-register
            saveDanmakuFile(card)
            notifyLiveEnd(card.roomId)
        }
    }

    /** 记录录制历史（由 LiveRecorder 结束事件统一调用，避免与下播事件重复） */
    fun recordHistory(card: RoomCard, files: List<String>) {
        if (files.isEmpty()) return
        addHistory(card, files)
        migratePlaceholderFolder(card)  // 录制刚结束：立刻迁移占位目录，不等下一轮轮询
        if (card.effectiveAudioOnly) {
            // 仅音频录制结束：立即补提取残留的未提取音频（中断/被杀场景），不等下次启动
            LiveRecorder.extractPendingAudioFiles()
        }
    }

    // ============ 录制历史（对应原版 Detect.histories + HistoryPage） ============

    fun getHistories(): List<HistoryItem> = synchronized(historyItems) { historyItems.toList() }

    /** 删除一条录制历史（index 对应 getHistories 返回顺序） */
    fun deleteHistory(index: Int): Boolean {
        synchronized(historyItems) {
            if (index < 0 || index >= historyItems.size) return false
            historyItems.removeAt(index)
        }
        saveHistories()
        notifyRoomsChanged()
        return true
    }

    /**
     * 批量删除历史（一次性临界区完成，只通知一次）。
     * 桥层原先是"取索引→逐个 deleteHistory"，而 addHistory 会把新条目插到 0，
     * 并发下所有索引整体 +1，导致删错记录。用稳定 id 更彻底，但索引+单次锁已能修掉主要失效。
     */
    fun deleteHistories(indices: List<Int>) {
        synchronized(historyItems) {
            indices.sortedDescending().forEach { i ->
                if (i in historyItems.indices) historyItems.removeAt(i)
            }
        }
        saveHistories()
        notifyRoomsChanged()
    }

    /** 历史封面缓存：name -> (缓存时间, content://URI)，60s 过期；空串=无封面也缓存，避免反复扫盘 */
    private val historyCoverCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()

    /** 某主播录制目录下最新一张 _cover.jpg 的 content:// URI（无则 null） */
    fun latestCoverFor(name: String): String? {
        val now = System.currentTimeMillis()
        historyCoverCache[name]?.let { if (now - it.first < 60000) return it.second.ifEmpty { null } }
        val uri = try {
            val ctx = appContext
            // 历史条目可能存的是占位名（"房间 <id>"），此时实际目录是 Room<id>，从占位名解析 id 兜底
            val dirName = name.trim().let { n ->
                if (n.startsWith("房间 ") || n.startsWith("Room")) {
                    n.removePrefix("房间 ").removePrefix("Room").toLongOrNull()?.let { "Room$it" } ?: n
                } else n
            }
            val dir = java.io.File(outputDir, sanitizeFileName(dirName))
            if (ctx == null || !dir.isDirectory) null
            else {
                var best: java.io.File? = null
                dir.listFiles()?.forEach { day ->
                    if (day.isDirectory) {
                        day.listFiles()?.forEach { f ->
                            if (f.isFile && f.name.endsWith("_cover.jpg") &&
                                (best == null || f.lastModified() > best!!.lastModified())) best = f
                        }
                    }
                }
                best?.let {
                    androidx.core.content.FileProvider.getUriForFile(
                        ctx, "com.ddtv.app.fileprovider", it).toString()
                }
            }
        } catch (_: Exception) { null }
        historyCoverCache[name] = now to (uri ?: "")
        return uri
    }

    private fun addHistory(card: RoomCard, files: List<String>) {
        synchronized(historyItems) {
            historyItems.add(0, HistoryItem(
                name = card.name,
                time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date()),
                title = card.title,
                roomId = card.roomId,
                fileCount = files.size,
            ))
            while (historyItems.size > 100) historyItems.removeAt(historyItems.size - 1)
        }
        saveHistories()
        notifyRoomsChanged()
    }

    private fun saveHistories() {
        try {
            val arr = JSONArray()
            synchronized(historyItems) {
                historyItems.forEach { h ->
                    arr.put(JSONObject().apply {
                        put("name", h.name)
                        put("time", h.time)
                        put("title", h.title)
                        put("roomId", h.roomId)
                        put("fileCount", h.fileCount)
                    })
                }
            }
            prefs.edit().putString("histories", arr.toString()).apply()
        } catch (e: Exception) {
            Logger.w("Room", "保存历史失败: ${e.message}")
        }
    }

    private fun loadHistories() {
        try {
            val raw = prefs.getString("histories", "[]") ?: "[]"
            val arr = JSONArray(raw)
            synchronized(historyItems) {
                historyItems.clear()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    historyItems.add(HistoryItem(
                        name = Json.obj(o, "name"),
                        time = Json.obj(o, "time"),
                        title = Json.obj(o, "title"),
                        roomId = Json.objLong(o, "roomId"),
                        fileCount = Json.objInt(o, "fileCount"),
                    ))
                }
            }
            Logger.i("Room", "加载录制历史 ${historyItems.size} 条")
        } catch (e: Exception) {
            Logger.w("Room", "加载历史失败: ${e.message}")
        }
    }

    // ============ 数据统计（对应原版 DefaultPage/DataPage 统计） ============

    /**
     * 统计数据：监控/直播/录制中房间数、今日录制文件数/大小、存储占用
     */
    // 统计缓存：getStats 由同步桥调用（JS 线程），原来每次都全目录三层 listFiles + 逐文件
    // stat，数据页 5s 轮询一次 → JS 线程反复阻塞（几千个录制文件时数百 ms~秒级）
    @Volatile private var statsJson = ""
    @Volatile private var statsAt = 0L
    @Volatile private var statsBusy = false
    private const val STATS_TTL_MS = 15_000L

    fun getStats(): JSONObject {
        val now = System.currentTimeMillis()
        if (statsJson.isNotEmpty() && now - statsAt < STATS_TTL_MS) {
            return try { JSONObject(statsJson) } catch (_: Exception) { JSONObject() }
        }
        if (!statsBusy) {
            statsBusy = true
            Thread({
                try {
                    val j = computeStats()
                    statsJson = j.toString()
                    statsAt = System.currentTimeMillis()
                } catch (_: Exception) {
                } finally { statsBusy = false }
            }, "Stats").apply { isDaemon = true; start() }
        }
        // 首次无缓存：返回轻量版（房间计数即时，磁盘统计等后台算完）
        return if (statsJson.isNotEmpty()) {
            try { JSONObject(statsJson) } catch (_: Exception) { lightStats() }
        } else lightStats()
    }

    /** 只读内存状态的轻量统计：无磁盘 IO */
    private fun lightStats(): JSONObject {
        val all = getRooms()
        return JSONObject().apply {
            put("monitoring", all.size)
            put("live", all.count { it.liveStatus == 1 || it.liveStatus == 2 })
            put("recording", all.count { it.recState == "recording" })
            put("historyCount", getHistories().size)
            put("todayFiles", 0)
            put("todayBytes", 0L)
            put("totalBytes", 0L)
            put("pending", true)
        }
    }

    /** 全量统计（含磁盘扫描）：只在后台线程调用 */
    private fun computeStats(): JSONObject {
        val all = getRooms()
        val live = all.count { it.liveStatus == 1 || it.liveStatus == 2 }
        val recording = all.count { it.recState == "recording" }
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(java.util.Date())
        var todayFiles = 0
        var todayBytes = 0L
        var totalBytes = 0L
        try {
            val root = outputDir
            if (root.exists()) {
                root.listFiles()?.forEach { liver ->
                    if (liver.isDirectory) {
                        liver.listFiles()?.forEach { day ->
                            if (day.isDirectory) {
                                day.listFiles()?.forEach { f ->
                                    if (f.isFile && (f.name.endsWith(".flv") || f.name.endsWith(".mp4"))) {
                                        totalBytes += f.length()
                                        if (day.name == today) {
                                            todayFiles++
                                            todayBytes += f.length()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return JSONObject().apply {
            put("monitoring", all.size)
            put("live", live)
            put("recording", recording)
            put("historyCount", getHistories().size)
            put("todayFiles", todayFiles)
            put("todayBytes", todayBytes)
            put("totalBytes", totalBytes)
        }
    }

    // ============ 录制调度 ============

    fun ensureRecording(card: RoomCard) {
        if (LiveRecorder.isRecording(card.roomId)) return
        // recState 由录制线程置位：start 失败时不会出现“显示录制中但实际没录”的假状态
        LiveRecorder.start(card)
    }

    fun stopRecording(card: RoomCard) {
        if (LiveRecorder.isRecording(card.roomId)) {
            card.recState = "stopping"
            LiveRecorder.stop(card.roomId)
        }
    }

    // ============ 弹幕调度 ============

    // ============ 小心心闸门 ============
    // 小心心（live-trace E/X 上报）：总开关打开即对在播房间上报（挂机，不需要正在听）。
    fun heartbeatAllowed(): Boolean = settings.heartbeatGlobal

    /** 弹幕是否允许连接：全局总开关 + 房间开关 */
    fun danmakuAllowed(card: RoomCard): Boolean = card.danmakuOpen

    private fun inDanmakuCooldown(roomId: Long): Boolean {
        val t = danmakuCooldown[roomId] ?: return false
        if (System.currentTimeMillis() - t < DANMAKU_COOLDOWN_MS) return true
        danmakuCooldown.remove(roomId)
        return false
    }

    fun ensureDanmaku(card: RoomCard) {
        // 原子创建：check-then-put 之间有窗口时，轮询线程与 UI(setDanmakuOpen) 会各建一个
        // DanmakuClient，后者覆盖前者 in map，成为无法 stop 的孤儿 WS（以本人身份多连一条弹幕）。
        // putIfAbsent 失败即说明已有人连上，直接丢弃本次的新实例。
        if (danmakuClients.containsKey(card.roomId)) return
        if (!danmakuAllowed(card)) {
            if (card.danmakuOpen) Logger.i("Danmaku", "[${card.roomId}] 跳过连弹幕（弹幕总开关关闭）")
            return
        }
        val client = DanmakuClient(card)
        client.listener = object : DanmakuClient.Listener {
            override fun onDanmaku(item: DanmakuItem) {
                RoomManager.onDanmaku(item)
            }
            override fun onStatus(roomId: Long, connected: Boolean, msg: String) {
                RoomManager.onDanmakuStatus(roomId, connected, msg)
            }
        }
        if (danmakuClients.putIfAbsent(card.roomId, client) != null) {
            Logger.i("Danmaku", "[${card.roomId}] 已有弹幕连接，丢弃重复实例")
            return
        }
        client.start()
    }

    fun stopDanmaku(roomId: Long) {
        danmakuClients.remove(roomId)?.stop()
    }

    /** 手动重连弹幕（风控停止自动重试后由 UI 触发） */
    fun retryDanmaku(roomId: Long) {
        val client = danmakuClients[roomId] ?: run {
            val card = rooms[roomId] ?: return
            ensureDanmaku(card)
            return
        }
        client.retry()
    }

    fun stopAllDanmaku() {
        danmakuClients.values.forEach { it.stop() }
        danmakuClients.clear()
    }

    /** 发送弹幕（需登录），返回 (是否成功, 原因)。走 HTTP，不依赖弹幕 WebSocket 是否已连接/已开启 */
    fun sendDanmaku(roomId: Long, text: String): Pair<Boolean, String> {
        if (!rooms.containsKey(roomId)) return (false to "房间不存在")
        return BiliLiveApi.sendDanmaku(roomId, text)
    }

    private fun onDanmaku(item: DanmakuItem) {
        if (item.type == "LIVE_POPULARITY") {
            rooms[item.roomId]?.livePopularity = item.content.toLongOrNull() ?: 0
            notifyRoomUpdate(item.roomId)
        } else {
            // 屏蔽词过滤（对应原版 BarrageBlockWords，仅过滤文本弹幕）
            if (item.type == "DANMU_MSG" && isBarrageBlocked(item.content)) return
            danmakuBuffer.getOrPut(item.roomId) { java.util.concurrent.ConcurrentLinkedDeque() }.let { buf ->
                buf.addLast(item)
                // 弹幕缓冲上限：长直播早期礼物/上舰/SC 易被逐出，提升到 2000 保内容完整
                while (buf.size > 2000) buf.pollFirst()
            }
            appendLiveDanmaku(item)  // 实时流水:每条立即落盘,App 被杀也不丢
            notifyDanmaku(item)
        }
    }

    /** 弹幕屏蔽词判断（| 分隔，对应原版 BarrageBlockWords） */
    fun isBarrageBlocked(text: String): Boolean {
        val cfg = settings.blockBarrage
        if (cfg.isBlank() || text.isBlank()) return false
        return cfg.split('|').any { it.isNotBlank() && text.contains(it) }
    }

    private fun onDanmakuStatus(roomId: Long, connected: Boolean, msg: String) {
        danmakuStatus[roomId] = connected to msg
        if (!connected && msg.contains("点击重试")) danmakuCooldown[roomId] = System.currentTimeMillis()
        else if (connected) danmakuCooldown.remove(roomId)   // 连上即解除冷却
        notifyLog(roomId, if (connected) "info" else "warn", "弹幕: $msg")
        notifyDanmakuStatus(roomId, connected, msg)
    }

    /** 最近一次弹幕连接状态（供 UI 打开面板时主动查询，避免错过一次性事件） */
    private val danmakuStatus = java.util.concurrent.ConcurrentHashMap<Long, Pair<Boolean, String>>()
    fun getDanmakuStatus(roomId: Long): Pair<Boolean, String> = danmakuStatus[roomId] ?: (false to "未连接")
    /** 最近弹幕缓冲（供 UI 拉取） */
    // 值必须是并发容器：写入在弹幕线程、读取在 JS 线程，普通 ArrayList 会 CME/AIOOBE
    val danmakuBuffer = ConcurrentHashMap<Long, java.util.concurrent.ConcurrentLinkedDeque<DanmakuItem>>()
    /** 实时弹幕流水文件(roomId → 当天 danmu_<HH-mm-ss>.jsonl):每条弹幕/礼物即时追加,防 buffer 丢失 */
    private val liveDanmakuFiles = ConcurrentHashMap<Long, java.io.File>()
    /**
     * 每房间本场已落盘弹幕条数。长直播（热门房 50~100 条/秒 × 6 小时）能到百万级，
     * saveDanmakuFile 是"整文件读入 → 建 List → 建 JSONArray → 4 份 CSV 过滤副本"，
     * 百万条时峰值数百 MB 必 OOM。到上限后停止追加并留日志（已录部分照常存档）。
     */
    private val liveDanmakuCount = ConcurrentHashMap<Long, Int>()
    private const val MAX_LIVE_DANMAKU = 100_000
    private val liveDanmakuCapped = ConcurrentHashMap<Long, Boolean>()

    /** 弹幕/礼物到达即追加写实时流水(每行一条 JSON);仅录制会话内落盘——未录制时只看弹幕不存档。
     *  写入失败静默不影响主流程 */
    fun appendLiveDanmaku(item: DanmakuItem) {
        // 未录制不落盘：导入监控/只看弹幕面板时不应产生 danmu_*.jsonl(礼物同此规则)
        if (!LiveRecorder.isRecording(item.roomId)) return
        val n = liveDanmakuCount.getOrDefault(item.roomId, 0)
        if (n >= MAX_LIVE_DANMAKU) {
            if (liveDanmakuCapped.putIfAbsent(item.roomId, true) == null) {
                Logger.w("Room", "房间 ${item.roomId} 弹幕落盘已达上限 $MAX_LIVE_DANMAKU 条，后续不再记录（不影响面板显示）")
                notifyLog(item.roomId, "warn", "弹幕落盘已达上限（$MAX_LIVE_DANMAKU 条），后续弹幕不再写入存档")
            }
            return
        }
        try {
            val f = liveDanmakuFiles.getOrPut(item.roomId) {
                val card = rooms[item.roomId]
                val dir = java.io.File(outputDir, sanitizeFileName(card?.dirName() ?: "房间 ${item.roomId}") +
                    java.io.File.separator + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(java.util.Date()))
                dir.mkdirs()
                val stamp = java.text.SimpleDateFormat("HH-mm-ss", java.util.Locale.CHINA).format(java.util.Date())
                java.io.File(dir, "danmu_$stamp.jsonl")
            }
            val line = org.json.JSONObject().apply {
                put("roomId", item.roomId)
                put("time", item.time); put("type", item.type); put("user", item.user); put("uid", item.uid)
                put("content", item.content); put("color", item.color); put("extra", item.extra)
            }.toString()
            f.appendText(line + "\n")
            liveDanmakuCount[item.roomId] = n + 1
        } catch (_: Exception) {}
    }

    /** 读实时流水文件,还原弹幕条目 */
    private fun readJsonlDanmaku(f: java.io.File): List<DanmakuItem> {
        val out = mutableListOf<DanmakuItem>()
        try {
            f.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                try {
                    val o = org.json.JSONObject(line)
                    out.add(DanmakuItem(
                        roomId = o.optLong("roomId", 0),
                        type = o.optString("type", "DANMU_MSG"),
                        user = o.optString("user", ""),
                        uid = o.optLong("uid", 0),
                        content = o.optString("content", ""),
                        time = o.optLong("time", System.currentTimeMillis()),
                        color = o.optInt("color", 0),
                        extra = o.optString("extra", ""),
                    ))
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        return out
    }

    /**
     * 启动补弹幕存档:异常退出(被杀/崩溃)残留的 danmu_*.jsonl(实时流水)无对应 .json,
     * 读回生成正式 json 存档(保留原始流水数据)。
     */
    fun recoverDanmakuJsonl() {
        Thread({
            try {
                var n = 0
                outputDir.walkTopDown().forEach { f ->
                    if (!f.isFile || !f.name.endsWith(".jsonl")) return@forEach
                    val json = java.io.File(f.absolutePath.removeSuffix(".jsonl") + ".json")
                    if (json.exists()) { return@forEach }
                    val items = readJsonlDanmaku(f)
                    if (items.isEmpty()) { try { f.delete() } catch (_: Exception) {}; return@forEach }
                    val arr = org.json.JSONArray()
                    items.forEach { it ->
                        arr.put(org.json.JSONObject().apply {
                            put("time", it.time); put("type", it.type); put("user", it.user); put("uid", it.uid)
                            put("content", it.content); put("color", it.color); put("extra", it.extra)
                        })
                    }
                    val roomId = items.first().roomId
                    val card = rooms[roomId]
                    json.writeText("""{"roomId":$roomId,"name":"${card?.name ?: "房间 $roomId"}","count":${items.size},"items":${arr.toString(2)}}""")
                    try { f.delete() } catch (_: Exception) {}
                    n++
                }
                if (n > 0) Logger.i("Room", "启动补弹幕存档: $n 个(异常退出残留)")
            } catch (_: Exception) {}
        }, "DanmakuRecover").apply { isDaemon = true; start() }
    }

    /**
     * 保存弹幕存档（对应原版 DDTV Danmu.SaveDanmu）
     * 写入 {输出目录}/{主播}/{日期}/danmu_{HH-mm-ss}.json
     */
    @Synchronized  // 下播/录制结束可能并发调用同一房间，序列化避免重复写同名文件
    fun saveDanmakuFile(card: RoomCard) {
        // 仅录制会话产生的弹幕存档：实时流水文件只在录制中创建(见 appendLiveDanmaku)。
        // 未录制房间只有内存缓冲(供面板查看)，不落盘——覆盖"导入监控未开录制"及下播/删房等非录制触发点。
        val liveF = liveDanmakuFiles[card.roomId]
        if (liveF == null || !liveF.exists()) return
        // 流水文件仅在录制会话内写入，是本次录制的权威数据；缓冲可能含录制开始前的监听期弹幕，故只认流水。
        // 流水为空 = 本次录制期间无弹幕，不落盘（避免把监听期缓冲误存成录制存档）
        val items: List<DanmakuItem> = readJsonlDanmaku(liveF)
        if (items.isEmpty()) {
            try { liveF.delete() } catch (_: Exception) {}
            liveDanmakuFiles.remove(card.roomId)
            liveDanmakuCount.remove(card.roomId)
            liveDanmakuCapped.remove(card.roomId)
            return
        }
        try {
            val dir = java.io.File(outputDir, sanitizeFileName(card.dirName()) +
                    java.io.File.separator + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).format(java.util.Date()))
            dir.mkdirs()
            val stamp = java.text.SimpleDateFormat("HH-mm-ss", java.util.Locale.CHINA).format(java.util.Date())
            val base = java.io.File(dir, "danmu_$stamp")
            // 1) 全量 JSON（保留原格式）
            val arr = JSONArray()
            items.forEach { it ->
                arr.put(JSONObject().apply {
                    put("time", it.time)
                    put("type", it.type)
                    put("user", it.user)
                    put("uid", it.uid)
                    put("content", it.content)
                    put("color", it.color)
                    put("extra", it.extra)
                })
            }
            // 带 .json 后缀(此前写成无后缀文件,与 files 记录/字幕扫描不一致)
            // 必须用 JSONObject 序列化：主播名可能含引号/反斜杠/换行，
            // 手工拼接会产出非法 JSON → DanmakuExport/recoverDanmakuJsonl 解析失败，
            // 用户表现为"明明录满屏弹幕，导出字幕却一条没有"
            val doc = org.json.JSONObject().apply {
                put("roomId", card.roomId)
                put("name", card.name)
                put("count", arr.length())
                put("items", arr)
            }
            java.io.File(base.absolutePath + ".json").writeText(doc.toString(2), Charsets.UTF_8)

            // 2) 分类 CSV（对齐原版 Danmu.SaveDanmu / SevaGift / SevaGuardBuy / SC）
            fun fmtTime(t: Long) = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(t))
            fun esc(v: String) = v.replace(",", "，").replace("\r", " ").replace("\n", " ")
            fun writeCsv(suffix: String, header: String, rows: List<DanmakuItem>) {
                if (rows.isEmpty()) return
                val sb = StringBuilder(header)
                rows.forEach { t ->
                    sb.append("\r\n").append(fmtTime(t.time)).append(",").append(esc(t.user)).append(",").append(t.uid).append(",").append(esc(t.content))
                    if (t.extra.isNotEmpty()) sb.append(",").append(esc(t.extra))
                }
                java.io.File(base.absolutePath + suffix).writeText(sb.toString(), Charsets.UTF_8)
            }
            val gifts = items.filter { it.type == "SEND_GIFT" }
            val guards = items.filter { it.type == "GUARD_BUY" || it.type == "GUARD_RENEW" }
            val scs = items.filter { it.type == "SUPER_CHAT_MESSAGE" }
            writeCsv("_弹幕.csv", "时间,昵称,Uid,弹幕内容", items.filter { it.type == "DANMU_MSG" })
            writeCsv("_礼物.csv", "时间,送礼人昵称,送礼人Uid,礼物名称,礼物数量,礼物单价,时间戳", gifts)
            writeCsv("_上舰.csv", "时间,昵称,Uid,类型,内容", guards)
            writeCsv("_SC.csv", "时间,昵称,Uid,内容,价格", scs)
            val files = listOf(base.name + ".json") + listOf("_弹幕.csv", "_礼物.csv", "_上舰.csv", "_SC.csv").map { base.name + it }.filter { java.io.File(dir, base.name + it).exists() }
            // 结束后自动转字幕(.srt)：设置"结束自动转字幕"开关开启时生成，与 danmu json 同名
            if (RoomManager.settings.danmakuSrt) {
                DanmakuExport.saveForAuto(items, base, RoomManager.settings.danmakuSubFormat)?.let { sub ->
                    Logger.i("Room", "[${card.name}] 字幕已生成: ${sub.name}")
                    notifyLog(card.roomId, "info", "字幕已生成: ${sub.name}")
                }
            }
            Logger.i("Room", "[${card.name}] 弹幕存档: ${files.joinToString()} (弹幕${items.count { it.type == "DANMU_MSG" }}条/礼物${gifts.size}个/上舰${guards.size}次/SC${scs.size}条)")
            notifyLog(card.roomId, "info", "弹幕存档: ${files.joinToString()}")
            // 实时流水已并入正式存档,清理;异常退出未走此分支的 jsonl 由启动补档兜底
            try { liveF?.delete() } catch (_: Exception) {}
            liveDanmakuFiles.remove(card.roomId)
            liveDanmakuCount.remove(card.roomId)
            liveDanmakuCapped.remove(card.roomId)
        } catch (e: Exception) {
            Logger.w("Room", "弹幕存档失败: ${e.message}")
        }
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "Live" }
        // 目录名同样受 255 字节限制：主播名异常长时截断，避免 mkdirs 失败后
        // 整场录制写不进去（目录建不出来的错误还很隐蔽）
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

    fun getRecentDanmaku(roomId: Long, limit: Int = 100): List<DanmakuItem> {
        val dq = danmakuBuffer[roomId] ?: return emptyList()
        // limit 来自 JS，可能为负数/超大：负数会让 ArrayList(容量) 与 takeLast 直接抛异常
        val n = limit.coerceIn(0, 2000)
        if (n == 0) return emptyList()
        // 从尾部取 n 条（保持时间正序）
        val out = ArrayList<DanmakuItem>(n)
        val it = dq.descendingIterator()
        while (it.hasNext() && out.size < n) out.add(it.next())
        out.reverse()
        return out
    }

    // ============ 持久化 ============

    fun loadSettings() {
        settings = AppSettings(
            // 兜底：旧版本/异常 prefs 可能是负数或超大值，直接喂给 Thread.sleep 会杀死轮询线程
            pollInterval = prefs.getInt("poll_interval", 15).coerceIn(5, 3600),
            recordMode = prefs.getString("record_mode", "auto") ?: "auto",
            defaultQuality = prefs.getInt("quality_default", 10000),
            autoRecordDefault = prefs.getBoolean("auto_record_default", true),
            splitByTitle = prefs.getBoolean("split_by_title", false),
            autoThrottle = prefs.getBoolean("auto_throttle", true),
            splitSeconds = prefs.getLong("split_seconds", 0),
            splitSizeMB = prefs.getLong("split_size_mb", 0),
            minFileSizeMB = prefs.getLong("min_file_size_mb", 0),
            remuxAfterLive = prefs.getBoolean("remux_after_live", true),
            // 迁移：旧版单一开关 watch_heartbeat / heartbeat_global 都映射到新总开关，老用户不丢设置
            heartbeatGlobal = prefs.getBoolean("heartbeat_global",
                prefs.getBoolean("watch_heartbeat", false)),
            danmakuDefault = prefs.getBoolean("danmaku_default", false),
            saveCover = prefs.getBoolean("save_cover", true),
            remindLive = prefs.getBoolean("remind_live", true),
            blockBarrage = prefs.getString("block_barrage", "") ?: "",
            fileNameFormat = prefs.getString("file_name_format", "") ?: "",
            repairDeleteSource = prefs.getBoolean("repair_delete_source", true),
            flvAppendOnReconnect = prefs.getBoolean("flv_append_on_reconnect", true),
            debugServer = prefs.getBoolean("debug_server", false),
            keepScreenOn = prefs.getBoolean("keep_screen_on", false),
            keepAliveJob = prefs.getBoolean("keep_alive_job", true),
            updateRepo = prefs.getString("update_repo", "xialiag/DDTVAndroid")?.takeIf { it.isNotBlank() } ?: "xialiag/DDTVAndroid",
            autoUpdate = prefs.getBoolean("auto_update", true),
            autoStart = prefs.getBoolean("auto_start", true),
            danmakuSrt = prefs.getBoolean("danmaku_srt", false),
            danmakuSubFormat = prefs.getString("danmaku_sub_format", "srt") ?: "srt",
            subSpeed = prefs.getString("sub_speed", "normal") ?: "normal",
            subFontSize = prefs.getInt("sub_font_size", 26),
            subTracks = prefs.getInt("sub_tracks", 6),
            subShowName = prefs.getBoolean("sub_show_name", true),
            subContentAll = prefs.getBoolean("sub_content_all", true),
            subWhiteColor = prefs.getBoolean("sub_white_color", false),
            subFont = prefs.getString("sub_font", "") ?: "",
        )
    }

    @Synchronized
    fun saveSettings() {
        prefs.edit()
            .putInt("poll_interval", settings.pollInterval)
            .putString("record_mode", settings.recordMode)
            .putInt("quality_default", settings.defaultQuality)
            .putBoolean("auto_record_default", settings.autoRecordDefault)
            .putBoolean("split_by_title", settings.splitByTitle)
            .putBoolean("auto_throttle", settings.autoThrottle)
            .putLong("split_seconds", settings.splitSeconds)
            .putLong("split_size_mb", settings.splitSizeMB)
            .putLong("min_file_size_mb", settings.minFileSizeMB)
            .putBoolean("remux_after_live", settings.remuxAfterLive)
            .putBoolean("heartbeat_global", settings.heartbeatGlobal)
            .putBoolean("danmaku_default", settings.danmakuDefault)
            .putBoolean("save_cover", settings.saveCover)
            .putBoolean("remind_live", settings.remindLive)
            .putString("block_barrage", settings.blockBarrage)
            .putString("file_name_format", settings.fileNameFormat)
            .putBoolean("repair_delete_source", settings.repairDeleteSource)
            .putBoolean("flv_append_on_reconnect", settings.flvAppendOnReconnect)
            .putBoolean("debug_server", settings.debugServer)
            .putBoolean("keep_screen_on", settings.keepScreenOn)
            .putBoolean("keep_alive_job", settings.keepAliveJob)
            .putString("update_repo", settings.updateRepo)
            .putBoolean("auto_update", settings.autoUpdate)
            .putBoolean("auto_start", settings.autoStart)
            .putBoolean("danmaku_srt", settings.danmakuSrt)
            .putString("danmaku_sub_format", settings.danmakuSubFormat)
            .putString("sub_speed", settings.subSpeed)
            .putInt("sub_font_size", settings.subFontSize)
            .putInt("sub_tracks", settings.subTracks)
            .putBoolean("sub_show_name", settings.subShowName)
            .putBoolean("sub_content_all", settings.subContentAll)
            .putBoolean("sub_white_color", settings.subWhiteColor)
            .putString("sub_font", settings.subFont)
            .apply()
        LiveRecorder.applySettings(settings)
        // 小心心即时生效：总闸关闭 → 停所有会话；总闸开启 → 为所有在播房间补注册
        if (!settings.heartbeatGlobal) {
            WatchHeartbeat.stopAll()
        } else {
            // 总闸重新打开：为所有在播房间补注册（挂机语义）
            rooms.values.forEach { c ->
                if (c.liveStatus == 1) WatchHeartbeat.register(c.roomId, c.uid)
            }
        }
        // 弹幕默认值变化不影响已加房间（只影响新建房间）
    }

    @Synchronized
    fun saveRooms() {
        try {
            val arr = JSONArray()
            rooms.values.forEach { card ->
                arr.put(JSONObject().apply {
                    put("roomId", card.roomId)
                    put("shortId", card.shortId)
                    put("uid", card.uid)
                    // 展示信息一并持久化：否则进程重启后列表回退“房间 xxx”占位，要等轮询才补回名字/封面
                    put("name", card.name)
                    put("face", card.face)
                    put("sign", card.sign)
                    put("title", card.title)
                    put("cover", card.cover)
                    put("areaId", card.areaId)
                    put("areaName", card.areaName)
                    put("popularity", card.popularity)
                    put("liveStatus", card.liveStatus)
                    put("autoRecord", card.autoRecord)
                    put("quality", card.quality)
                    put("danmakuOpen", card.danmakuOpen)
                    put("remind", card.remind)
                    put("audioOnly", card.audioOnly)
                    put("voiceRoom", card.voiceRoom)
                    put("cutSeconds", card.cutSeconds)
                    put("cutSizeMB", card.cutSizeMB)
                })
            }
            prefs.edit().putString("rooms", arr.toString()).apply()
        } catch (e: Exception) {
            Logger.w("Room", "保存房间失败: ${e.message}")
        }
    }

    private fun loadRooms() {
        try {
            val raw = prefs.getString("rooms", "[]") ?: "[]"
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val card = RoomCard(
                    roomId = Json.objLong(o, "roomId"),
                    shortId = Json.objLong(o, "shortId"),
                    uid = Json.objLong(o, "uid"),
                    name = Json.obj(o, "name").ifEmpty { "房间 ${Json.objLong(o, "roomId")}" },
                    face = Json.obj(o, "face"),
                    sign = Json.obj(o, "sign"),
                    title = Json.obj(o, "title"),
                    cover = Json.obj(o, "cover"),
                    areaId = Json.objLong(o, "areaId"),
                    areaName = Json.obj(o, "areaName"),
                    popularity = Json.objLong(o, "popularity"),
                    liveStatus = Json.objInt(o, "liveStatus", 0),
                    autoRecord = Json.objBool(o, "autoRecord", true),
                    quality = Json.objInt(o, "quality", 10000),
                    danmakuOpen = Json.objBool(o, "danmakuOpen", false),
                    remind = Json.objBool(o, "remind", true),
                    audioOnly = Json.objBool(o, "audioOnly", false),
                    voiceRoom = Json.objBool(o, "voiceRoom", false),
                    cutSeconds = Json.objLong(o, "cutSeconds", 0),
                    cutSizeMB = Json.objLong(o, "cutSizeMB", 0),
                    // liveStatusPrev 是会话内开播/下播边沿检测变量,不跨会话携带:
                    // 若从持久化 liveStatus==1 推断,App 退出期间直播结束 → 重启后首轮轮询
                    // 会误报"直播结束"(用户视角:该直播间从未开播)。冷启动一律视为"之前未播"。
                    liveStatusPrev = false,
                )
                rooms[card.roomId] = card
            }
            Logger.i("Room", "加载房间 ${rooms.size} 个")
        } catch (e: Exception) {
            Logger.w("Room", "加载房间失败: ${e.message}")
        }
    }
}
