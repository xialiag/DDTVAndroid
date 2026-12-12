package com.ddtv.app.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource

/**
 * 应用内"在线听直播"播放器（不依赖 Service）。
 *
 * 背景：部分机型(实测 Android 13)对 startForegroundService/startService 创建独立服务会**静默拦截**
 * (调用正常但不创建,无异常无日志)，而同一进程内录制服务(LiveService)却正常。
 * 因此听直播用**进程内 ExoPlayer**(仅需 Context)，完全绕开服务创建；进程保活由录制服务+WakeLock 承担。
 *
 * 并发安全：所有操作以 seq(操作序号)为准——停止/暂停/失败会递增 seq，
 * 在途的取流线程与播放器构建检测到 seq 过期即放弃，保证任一时刻只有一个活跃播放器。
 */
@UnstableApi
object ListenPlayer {

    @Volatile var listener: ((roomId: Long, playing: Boolean, label: String) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var appCtx: Context? = null
    private var player: ExoPlayer? = null
    @Volatile private var currentRoomId = 0L
    @Volatile private var playing = false
    private var reconnectCount = 0
    private var paused = false
    /** 操作序号：停止/暂停/失败/重建均递增，过期的取流与构建直接放弃 */
    @Volatile private var seq = 0L

    /**
     * 中继降级标志：复用录制流失败（中继尚无数据/录制正在换线）时置位，
     * 下次起播直接走独立取流 —— 否则两次重连都撞 503 后直接报错，
     * 而 B 站侧直播其实还在、独立取流能正常播。
     * 用户主动停止时清除；READY 成功后也清除。
     */
    @Volatile private var relayFallback = false

    fun init(context: Context) {
        appCtx = context.applicationContext
        ListenNotify.init(context)
    }

    fun activeRoom(): Long = currentRoomId
    fun isPlaying(): Boolean = playing

    /** 开始收听；统一主线程调度(@JavascriptInterface 回调在 WebView 线程,ExoPlayer 操作必须在主线程) */
    fun start(roomId: Long) { mainHandler.post { doStart(roomId) } }

    private fun doStart(roomId: Long) {
        val ctx = appCtx ?: return
        Logger.i("Listen", "[player] start room=$roomId 录制中=${LiveRecorder.isRecordingRoom(roomId)}")
        // 媒体音量为 0 时播放器照常输出但用户听不到（真机实测：AudioTrack 帧数正常增长，
        // 用户判断"没声音"）。这里主动检查并提示，避免误判为功能故障。
        warnIfMuted(ctx, roomId)
        paused = false
        if (currentRoomId == roomId && player != null) {
            playing = true
            notify(roomId, true, "正在收听")
            return
        }
        val s = ++seq
        releasePlayer()
        // 立即回推"连接中"：取流/建播放器可能要几秒，期间前端若停在"切换中…"
        // 或"已暂停"会让用户以为卡死。这里先给出明确进度。
        currentRoomId = roomId
        playing = false
        notify(roomId, false, "连接中…")
        // 该房间正在录制时，听直播复用录制那一路流（本地中继）：
        // 不再向 B 站单独取流 —— 省一次风控请求、省带宽，且与录制内容完全同步。
        // 注意这是两个独立功能的叠加，未录制时走下方原有独立取流路径。
        // 注意：relay 只在"已有读者"时才缓冲（省内存），因此这里不能判 hasData，
        // 只需确认正在录制且当前是 FLV 形态（relay 只支持 FLV 字节流）。
        if (LiveRecorder.isRecordingRoom(roomId) && LiveRecorder.isFlvRecording(roomId)) {
            Thread({
                val url = try {
                    LiveStreamServer.urlFor(roomId)
                } catch (e: Exception) {
                    if (s == seq) finishError(roomId, "启动本地播放端点失败: ${e.message}")
                    return@Thread
                }
                Logger.i("Listen", "[player] room=$roomId 复用录制流: $url")
                mainHandler.post { if (s == seq) prepareAndPlay(roomId, s, url, isHls = false, isPcdn = false) }
            }, "ListenRelay").apply { isDaemon = true; start() }
            return
        }
        val qn = RoomManager.getRoom(roomId)?.quality ?: 150
        Thread({
            try {
                var info = BiliLiveApi.getStreamInfo(roomId, qn = qn, audioOnly = true)
                if (info == null) {
                    Logger.w("Listen", "纯音频流获取失败，回退常规流")
                    info = BiliLiveApi.getStreamInfo(roomId, qn = qn, audioOnly = false)
                }
                if (s != seq) return@Thread  // 已停止/切换,放弃
                if (info == null) { finishError(roomId, "获取直播流失败"); return@Thread }
                if (info.hlsUrl.isEmpty() && info.flvUrl.isEmpty()) { finishError(roomId, "该直播暂无可用线路"); return@Thread }
                // 按 CDN host 真实错开:录制中选与录制当前线路不同 host 的 FLV;FLV 优先,HLS 兜底
                val recHost = if (LiveRecorder.isRecordingRoom(roomId)) LiveRecorder.currentStreamHost(roomId) else null
                fun hostOf(u: String): String? = Regex("""^https?://([^/]+)""").find(u)?.groupValues?.get(1)
                fun pickLine(lines: List<String>, exclude: String?): String? =
                    lines.firstOrNull { hostOf(it) != exclude } ?: lines.firstOrNull()
                val flv = pickLine(info.flvLines, recHost)
                val hls = pickLine(info.hlsLines, recHost)
                // CDN 线路全空时才用 PCDN(裸IP) 兜底;PCDN 走 upsig 防盗链,需 App UA + 无 Referer(与录制侧一致)
                val flvP = if (flv == null && hls == null) pickLine(info.flvPcdnLines, recHost) else null
                val hlsP = if (flv == null && hls == null && flvP == null) pickLine(info.hlsPcdnLines, recHost) else null
                val url: String
                val isHls: Boolean
                val isPcdn: Boolean
                if (flv != null) { url = flv; isHls = false; isPcdn = false }
                else if (hls != null) { url = hls; isHls = true; isPcdn = false }
                else if (flvP != null) { url = flvP; isHls = false; isPcdn = true }
                else if (hlsP != null) { url = hlsP; isHls = true; isPcdn = true }
                else { finishError(roomId, "该直播暂无可用线路"); return@Thread }
                Logger.i("Listen", "[player] room=$roomId 选线=${if (isHls) "HLS" else "FLV"}${if (isPcdn) " PCDN" else ""} url=${url.take(120)} (flv=${info.flvLines.size}条/${info.flvPcdnLines.size}pc hls=${info.hlsLines.size}条/${info.hlsPcdnLines.size}pc 录制节点=${recHost ?: "无"})")
                Logger.i("Listen", "[player] 构建播放器 url=${url.take(90)} isHls=$isHls pcdn=$isPcdn")
                mainHandler.post {
                    if (s != seq) return@post
                    prepareAndPlay(roomId, s, url, isHls, isPcdn)
                }
            } catch (e: Exception) {
                Logger.e("Listen", "[player] 取流异常: ${e.message}")
                if (s == seq) finishError(roomId, "获取直播流失败")
            }
        }, "ListenStream").apply { isDaemon = true; start() }
    }

    /** 媒体音量为 0 时给用户明确提示（否则"有声音输出但听不见"会被当成播放失败） */
    private fun warnIfMuted(ctx: android.content.Context, roomId: Long) {
        try {
            val am = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            val cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            if (cur > 0) return
            Logger.w("Listen", "媒体音量为 0，播放将无声")
            notify(roomId, true, "媒体音量为 0，请调高音量")
            // 弹一条提示（走桥的 toast 通道）
            RoomManager.pushToast("媒体音量为 0，听直播不会有声音", "warn")
        } catch (_: Exception) {}
    }

    private fun prepareAndPlay(roomId: Long, s: Long, url: String, isHls: Boolean, isPcdn: Boolean = false) {
        val ctx = appCtx ?: return
        if (s != seq) return  // 已停止/切换,放弃
        try {
            currentRoomId = roomId
            playing = true
            // PCDN(裸IP) 节点走 upsig 防盗链:仅 B站 App UA + 无 Referer 放行(与录制侧 PCDN 指纹一致)
            val dsFactory = DefaultHttpDataSource.Factory()
            if (isPcdn) {
                dsFactory.setUserAgent(Http.appUserAgent)
            } else {
                val referer = if (isHls) "https://live.bilibili.com/" else "https://www.bilibili.com/"
                dsFactory.setUserAgent(Http.userAgent).setDefaultRequestProperties(mapOf("Referer" to referer))
            }
            val ds = dsFactory
                .setConnectTimeoutMs(20000)
                .setReadTimeoutMs(30000)
            val mediaSource = if (isHls) {
                HlsMediaSource.Factory(ds).createMediaSource(MediaItem.fromUri(url))
            } else {
                ProgressiveMediaSource.Factory(ds).createMediaSource(MediaItem.fromUri(url))
            }
            releasePlayer()
            val ctx2 = ctx
            val p = ExoPlayer.Builder(ctx2).build().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .setUsage(C.USAGE_MEDIA)
                        .build(), true)
                // setDisabledTrackTypes 已弃用，改用逐类型禁用（语义等价）
                trackSelectionParameters = TrackSelectionParameters.Builder(ctx2)
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                    .build()
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        when (state) {
                            Player.STATE_READY -> { reconnectCount = 0; Logger.i("Listen", "[player] 播放就绪(READY) room=$roomId"); notify(roomId, true, "正在收听") }
                            Player.STATE_BUFFERING -> notify(roomId, true, "缓冲中…")
                            Player.STATE_ENDED -> {
                                if (s == seq) {
                                    // 复用中继时，流结束可能只是"录制被停止"，直播本身还在。
                                    // 统一报"直播已结束"会误导用户（也不会再去点听直播）。
                                    val liveStillOn = RoomManager.getRoom(roomId)?.liveStatus == 1
                                    notify(roomId, false, if (liveStillOn) "录制已停止，收听结束" else "直播已结束")
                                    releaseAndClear()
                                }
                            }
                            else -> {}
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        val detail = "code=${error.errorCode} msg=${error.message ?: ""} cause=${error.cause?.javaClass?.simpleName}:${error.cause?.message ?: ""}"
                        Logger.e("Listen", "[player] 播放错误: $detail")
                        if (s != seq) return
                        // 复用录制流且录制已结束 → 不再重连（否则会空等 readTimeout 后反复失败）
                        if (LiveStreamRelay.isEnded(roomId) && !LiveRecorder.isRecordingRoom(roomId)) {
                            val liveStillOn = RoomManager.getRoom(roomId)?.liveStatus == 1
                            notify(roomId, false, if (liveStillOn) "录制已停止，收听结束" else "直播已结束")
                            releaseAndClear()
                            return
                        }
                        if (reconnectCount < 2) {
                            reconnectCount++
                            // 复用录制流的首次失败通常是"中继暂时没数据"（录制正在换线/刚启动）。
                            // 置降级标志：下一次 start() 改走独立取流，避免两次重连都撞 503 后
                            // 直接报错——此时 B 站侧直播其实还在，独立取流能正常播。
                            if (LiveRecorder.isFlvRecording(roomId)) relayFallback = true
                            Logger.w("Listen", "[player] 第 $reconnectCount/2 次重连…${if (relayFallback) "(改走独立取流)" else ""}")
                            notify(roomId, false, "播放出错，尝试重连…")
                            mainHandler.postDelayed({
                                if (s != seq) return@postDelayed
                                releasePlayer()
                                start(roomId)
                            }, reconnectCount * 3000L)
                        } else {
                            finishError(roomId, "播放出错（$detail）".take(64))
                        }
                    }
                    override fun onIsPlayingChanged(pp: Boolean) {
                        Logger.d("Listen", "[player] isPlaying=$pp room=$roomId")
                        if (s == seq) notify(roomId, pp, if (pp) "正在收听" else "缓冲中…")
                    }
                })
                setMediaSource(mediaSource)
                prepare()
                playWhenReady = true
            }
            player = p
        } catch (e: Exception) {
            Logger.e("Listen", "[player] 播放器构建失败: ${e.message}")
            if (s == seq) finishError(roomId, "播放器初始化失败: ${e.message?.take(80) ?: e.javaClass.simpleName}")
        }
    }

    private fun notify(roomId: Long, p: Boolean, label: String) {
        playing = p
        try { listener?.invoke(roomId, p, label) } catch (_: Exception) {}
        // 通知栏跟随播放状态（仿 B 站直播间卡片）
        try { ListenNotify.show(roomId, p, label) } catch (_: Exception) {}
    }

    /** 失败：递增序号使在途取流/重试全部失效，释放并复位(统一主线程释放 player) */
    private fun finishError(roomId: Long, msg: String) {
        mainHandler.post {
            Logger.e("Listen", "[player] 收听失败 room=$roomId: $msg")
            releaseAndClear()
            paused = true
            notify(roomId, false, msg)
        }
    }

    private fun releaseAndClear() {
        // 注意：不在这里清 relayFallback —— 重连路径会经过 releaseAndClear，
        // 清了就失去降级效果。只在用户主动 stop 时清（见 doStop）。
        try { ListenNotify.cancel() } catch (_: Exception) {}
        seq++  // 使所有在途操作失效
        releasePlayer()
        currentRoomId = 0L
        // 重置重连计数：否则用户手动停止再开始（或连续失败后恢复）时，
        // 计数仍停在 2，首次网络抖动就直接放弃，无法自愈。
        reconnectCount = 0
    }

    /** 播放/暂停切换(前端控制器点击)；统一主线程调度 */
    fun toggle() { mainHandler.post { doToggle() } }

    private fun doToggle() {
        val rid = currentRoomId
        if (rid == 0L) {
            // 必须回推状态：前端点击后已把控制条改成"切换中…"，完全依赖事件恢复。
            // 此处静默 return 会让 UI 永久卡在"切换中…"（用户实测现象）。
            Logger.i("Listen", "[player] toggle 未在收听，回推空闲状态")
            notify(0L, false, "")
            return
        }
        val p = player
        // 主动暂停过的才算"暂停中"，其余（播放中/缓冲中/仍在连接）都按"活跃"处理。
        // 原判据 p != null 会把"还在取流、player 尚未创建"误判为暂停中，
        // 于是点一下变成重新取流（用户感受：卡住、没反应、一直在切换）。
        if (!paused) {
            Logger.i("Listen", "[player] 点击暂停(room=$rid, player=${if (p == null) "连接中" else "已就绪"})")
            seq++              // 作废在途取流/构建
            releasePlayer()
            paused = true
            notify(rid, false, "已暂停")
            return
        }
        // 暂停中 → 恢复
        Logger.i("Listen", "[player] 点击恢复(room=$rid)")
        paused = false
        start(rid)
    }

    /** 停止收听(彻底停止)；统一主线程调度 */
    fun stop() { mainHandler.post { doStop() } }

    private fun doStop() {
        Logger.i("Listen", "[player] 停止收听")
        val rid = currentRoomId
        relayFallback = false   // 用户主动停止后，下次听直播重新尝试复用录制流
        releaseAndClear()
        paused = false
        if (rid != 0L) notify(rid, false, "已停止收听")
    }

    private fun releasePlayer() {
        try { player?.release() } catch (_: Exception) {}
        player = null
    }

    /** 状态查询(前端 getListenStatus) */
    fun statusJson(): String {
        val rid = currentRoomId
        if (rid == 0L) return """{"active":false}"""
        val card = RoomManager.getRoom(rid)
        return org.json.JSONObject().apply {
            put("active", true)
            put("playing", playing)
            put("roomId", rid)
            put("name", card?.name ?: "房间 $rid")
            put("title", card?.title ?: "")
        }.toString()
    }
}
