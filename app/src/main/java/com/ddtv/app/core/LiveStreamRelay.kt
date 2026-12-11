package com.ddtv.app.core

import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 录制流中继：把录制线程写入磁盘的同一条 FLV 字节流，实时分发给本地监听播放器。
 *
 * 定位：「录制」与「听直播」是两个独立功能，本类只是在两者**同时启用**时
 * 让听直播复用录制那一路流，省去重复向 B 站取流（省带宽、避风控、时间轴同步）。
 *
 * 设计要点：
 * 1. **录制侧绝不阻塞**：录制读流线程每读到一块就 [feed]，内部只做「拷贝 + 入队」；
 *    队列超限丢弃最旧数据，播放端自行追赶，永不反压录制。
 * 2. **保留 FLV 头**：缓存本段首个数据块的 FLV 头（9 字节 + prevTagSize0），
 *    播放端接入时先补发头，保证解码器可初始化。
 * 3. **关键帧对齐**：接入时从「最近一个视频关键帧 tag 的起始偏移」开始吐数据，
 *    否则 ExoPlayer 会黑屏或直接报错。用单调游标增量解析，只扫新到的字节。
 * 4. **绝对偏移寻址**：缓冲用 [startAbs, endAbs) 的滚动窗口，出队只移动 startAbs，
 *    读取按绝对偏移切片，避免每次全量拼接。
 *
 * 仅支持 FLV(http_stream) 形态；HLS 是分片+init segment，无法按字节流直吐。
 */
object LiveStreamRelay {

    /** 单个 FLV tag 的合理上限：超过视为数据错位，跳过当前字节重新同步 */
    private const val MAX_TAG_SIZE = 4 * 1024 * 1024

    /**
     * 单房间缓冲上限（约 40 秒 @1.2Mbps）。
     * 太小：监听刚点下、播放器还没连上就丢掉首包 → 要等下一个关键帧；
     * 太大：多房间同时录制会显著抬升内存（每个房间独立缓冲）。
     */
    private const val MAX_BUFFER_BYTES = 6 * 1024 * 1024

    class RoomStream {
        /** 有序块 + 各块起始绝对偏移 */
        val chunks = ArrayDeque<ByteArray>()
        val chunkStarts = ArrayDeque<Long>()
        var startAbs = 0L      // 缓冲中最早字节的绝对偏移
        var endAbs = 0L        // 已写入的绝对偏移（下一个字节的位置）

        var flvHeader: ByteArray? = null
        /** AVC sequence header（SPS/PPS）的完整 tag 字节：解码器必须先拿到才能解任何帧 */
        var avcSeqTag: ByteArray? = null
        /** AAC sequence header（AudioSpecificConfig）：音频解码同样需要，否则 ExoPlayer 抛 NPE */
        var aacSeqTag: ByteArray? = null
        /** 活跃读者：既用于"不淘汰仍被读取的数据"，也用于判断房间是否还需保留缓冲 */
        val activeReaders = java.util.concurrent.CopyOnWriteArrayList<Reader>()
        /** 录制已结束：让连接的播放器尽快收尾，而不是干等到 readTimeout */
        var ended = false

        /** 增量解析游标（绝对偏移），只前进不后退 */
        var parsePos = 0L
        /** 最近一个关键帧 tag 的起始绝对偏移，-1 = 尚未遇到 */
        var lastKeyframeAbs = -1L

        /** 解析用的尾部残留（跨块的不完整 tag） */
        var pending = ByteArray(0)
        var pendingAbs = 0L

        /** 窗口内已解析到的音频 tag 起点（升序），用于"只要声音"时的安全起播点 */
        val audioTagStarts = ArrayDeque<Long>()
    }

    private val rooms = ConcurrentHashMap<Long, RoomStream>()
    private val lock = Any()

    fun begin(roomId: Long) {
        synchronized(lock) {
            val old = rooms[roomId]
            // 已结束的残留对象一律重建，避免带着上一段的 ended/seq header/
            // 关键帧偏移进入新分段（分辨率或编码参数可能已经变化）
            if (old == null || old.ended) rooms[roomId] = RoomStream()
        }
    }

    fun end(roomId: Long) {
        synchronized(lock) {
            val s = rooms[roomId] ?: return
            s.ended = true
            // 有读者时保留对象：让播放端把窗口内已缓冲的数据吐完再收尾。
            // 立即 remove 会让 poll 立刻读到空数组，server 以为"无数据+已结束"
            // 就断开连接，用户听到的是"戛然而止"（丢掉最多 6MB ≈ 40 秒音频）。
            // 无读者时可以直接移除（begin() 会重建，避免 ended 状态残留）。
            if (s.activeReaders.isEmpty()) rooms.remove(roomId)
        }
    }

    fun hasData(roomId: Long): Boolean = rooms.containsKey(roomId)

    /** 录制是否已结束（该房间的流不会再有新数据） */
    fun isEnded(roomId: Long): Boolean = rooms[roomId]?.ended ?: true

    /**
     * 录制侧热路径：投递刚写入文件的同一批字节。
     * 无播放端时直接返回（不缓冲，避免白占内存）。
     */
    fun feed(roomId: Long, buf: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        synchronized(lock) {
            // 必须在锁内取对象：end()/begin() 会在锁内 remove/replace 同一 key。
            // 若在锁外取，可能拿到已被移除的旧对象，这批字节写进旧对象后
            // 新对象永远收不到数据 → 录着录着听直播就坏（且无 FLV 头）。
            val s = rooms[roomId] ?: return
            if (s.ended) return
            // 注意：这里必须继续拷贝，即使暂时没有收听者。
            // 淘汰逻辑会把缓冲压在 MAX_BUFFER_BYTES 以下，所以"缓冲已满"几乎永不成立；
            // 而跳过拷贝会让窗口停在旧数据上，用户"先点收听后播放器连上"时
            // 拿到的是几秒前的字节，起播延迟反而更大。
            // （相比旧实现已经有收益：这段代码在锁内、且房间不存在时直接 return，不分配。）
            val copy = ByteArray(len)
            System.arraycopy(buf, off, copy, 0, len)
            if (s.flvHeader == null && len >= 13 &&
                copy[0] == 'F'.code.toByte() && copy[1] == 'L'.code.toByte() && copy[2] == 'V'.code.toByte()) {
                s.flvHeader = copy.copyOf(13)
            }
            // 注意顺序：fresh 的绝对起点必须先取（= 当前 endAbs），再累加 endAbs，
            // 否则解析出的关键帧偏移会全部错位（单测已覆盖 byte-by-byte / 跨块 / 单块三种情况）
            val freshAbs = s.endAbs
            s.chunks.addLast(copy)
            s.chunkStarts.addLast(freshAbs)
            s.endAbs = freshAbs + len
            // 只按容量淘汰。不要"因为出现更新的关键帧就丢旧数据"——
            // 那会让正在缓冲的读者（ExoPlayer 会预读几十秒）突然落后、频繁重连。
            while (s.chunks.size > 1) {
                val firstSize = s.chunks.first().size
                val overSize = s.endAbs - s.startAbs > MAX_BUFFER_BYTES
                val minReaderOffset = s.activeReaders.minOfOrNull { it.offset } ?: Long.MAX_VALUE
                // 读者保护必须带硬上限，否则会退化成"永不淘汰"：
                // 读者通常紧跟写入端（readerLag 只有几十 KB），若判据是
                // `if (!overSize || protectReader) break`，protectReader 恒真 → 永远 break，
                // 缓冲随录制时长无界增长（单房间可持续涨到数百 MB）。
                val readerLag = if (minReaderOffset == Long.MAX_VALUE) 0L else (s.endAbs - minReaderOffset)
                val hardCap = MAX_BUFFER_BYTES * 2
                val beyondHardCap = s.endAbs - s.startAbs > hardCap
                val protectReader = minReaderOffset != Long.MAX_VALUE &&
                        readerLag < MAX_BUFFER_BYTES / 2 && !beyondHardCap
                // 注意：不要为"包含关键帧的块"设永久保护（关键帧会被新 IDR 取代，
                // 死守会导致 startAbs 永不前进）。起播点由 attach() 的音频 tag 优先逻辑保证。
                if (!overSize || protectReader) break
                s.startAbs += firstSize
                s.chunks.removeFirst()
                s.chunkStarts.removeFirst()
            }
            // 若缓冲已不含任何关键帧（关键帧被大小上限淘汰出去），
            // 则新播放端只能从 startAbs 起播——此时把 lastKeyframeAbs 归位，
            // 避免 attach 到一个已不在窗口内的偏移（会得到空切片）
            if (s.lastKeyframeAbs >= 0 && s.lastKeyframeAbs < s.startAbs) {
                s.lastKeyframeAbs = -1
            }
            parseTags(s, copy, freshAbs)
        }
    }

    /** 增量解析 FLV tag，记录最近关键帧的绝对偏移 */
    private fun parseTags(s: RoomStream, fresh: ByteArray, freshAbs: Long) {
        // 拼上上一轮未解析完的残留
        val data: ByteArray
        val baseAbs: Long
        if (s.pending.isNotEmpty()) {
            data = ByteArray(s.pending.size + fresh.size)
            System.arraycopy(s.pending, 0, data, 0, s.pending.size)
            System.arraycopy(fresh, 0, data, s.pending.size, fresh.size)
            baseAbs = s.pendingAbs
        } else {
            data = fresh
            baseAbs = freshAbs
        }
        var pos = 0
        // 流首部的 FLV 头（9 字节 header + 4 字节 prevTagSize0）不是 tag，
        // 若不跳过，"F"(0x46) 处 type 判定失败会逐字节扫，导致后续 tag 全部错位、关键帧识别不到
        // 跳 FLV 流头（9 字节 header + 4 字节 prevTagSize0）。
        // 不能只用 baseAbs==0 作为条件：分段录制（"cut"/按大小/按时长分割）时会**建立新连接**，
        // B 站会重新下发 FLV 头，而 relay 的绝对偏移不是 0 —— 不跳过就会把
        // 'F' 当 tag type 逐字节扫，之后所有 tag 全部错位（监听端超时/无声）。
        // 用 version 字节(==1) 降低"数据流中恰好出现 FLV 三字节"的误判概率。
        if (data.size >= 13 &&
            data[0] == 'F'.code.toByte() && data[1] == 'L'.code.toByte() &&
            data[2] == 'V'.code.toByte() && data[3].toInt() == 1) {
            pos = 13
        }
        while (pos + 11 <= data.size) {
            val type = data[pos].toInt() and 0x1F
            if (type != 8 && type != 9 && type != 18) { pos++; continue }
            val size = ((data[pos + 1].toInt() and 0xFF) shl 16) or
                    ((data[pos + 2].toInt() and 0xFF) shl 8) or
                    (data[pos + 3].toInt() and 0xFF)
            // 防御损坏数据：规范里 tag 的 dataSize 上限 0xFFFFFF(16MB)，但真实流单 tag
            // 极少超过 1MB。异常 size 会让 pending 永远等不到齐、无限吞数据，
            // 所以超过阈值就当成错位，跳一个字节重新同步。
            if (size > MAX_TAG_SIZE) { pos++; continue }
            val tagEnd = pos + 11 + size + 4
            if (tagEnd > data.size) break   // 数据未到齐，留到下一轮
            if (type == 8 && size >= 2) {
                // 音频 tag：[0] 高4位=SoundFormat(10=AAC)，[1]=AACPacketType(0=sequence header)
                val soundFormat = (data[pos + 11].toInt() and 0xF0) shr 4
                val aacPacketType = data[pos + 12].toInt() and 0xFF
                if (soundFormat == 10 && aacPacketType == 0) {
                    s.aacSeqTag = data.copyOfRange(pos, tagEnd)
                }
                // 记录音频 tag 起点：只要声音时从这里起播最安全（视频轨本就被禁用，
                // 无需等视频关键帧；游戏直播关键帧间隔可能很长，等不到会 503）
                s.audioTagStarts.addLast(baseAbs + pos)
                while (s.audioTagStarts.isNotEmpty() && s.audioTagStarts.first() < s.startAbs) {
                    s.audioTagStarts.removeFirst()
                }
                while (s.audioTagStarts.size > 512) s.audioTagStarts.removeFirst()
            }
            if (type == 9 && size >= 2) {
                // 视频 tag 首字节高 4 位 = 帧类型，1 = 关键帧
                val frameType = (data[pos + 11].toInt() and 0xF0) shr 4
                // 第二字节 = AVCPacketType：0 = sequence header（SPS/PPS），1 = NALU
                val avcPacketType = data[pos + 12].toInt() and 0xFF
                if (avcPacketType == 0) {
                    // 保存整条 tag（含 11 字节 tag 头 + payload + 4 字节 prevTagSize），
                    // 播放端起播前必须先补发它，否则解码器报 "No start code is found"
                    s.avcSeqTag = data.copyOfRange(pos, tagEnd)
                } else if (frameType == 1) {
                    s.lastKeyframeAbs = baseAbs + pos
                }
            }
            pos = tagEnd
        }
        // 保存未解析完的尾部（带上限：单 tag 不会超过 MAX_TAG_SIZE，
        // 残留超过即说明流已错位，丢掉重新同步 —— 否则每轮都 pending+fresh 全量拷贝）
        if (pos < data.size && data.size - pos <= MAX_TAG_SIZE) {
            s.pending = data.copyOfRange(pos, data.size)
            s.pendingAbs = baseAbs + pos
        } else {
            s.pending = ByteArray(0)
            s.pendingAbs = baseAbs + data.size
        }
    }

    /** 按绝对偏移切片（仅在 [startAbs, endAbs) 内） */
    private fun slice(s: RoomStream, fromAbs: Long): ByteArray {
        val from = fromAbs.coerceAtLeast(s.startAbs).coerceAtMost(s.endAbs)
        if (from >= s.endAbs) return ByteArray(0)
        val out = ByteArrayOutputStream((s.endAbs - from).toInt().coerceAtMost(1 shl 20))
        // 先转数组再按下标访问：ArrayDeque.elementAt 是 O(n)，
        // 循环里嵌套调用会退化成 O(n²)（网络慢、read 返回小片段时 chunk 数可达上千）
        val chunks = s.chunks.toTypedArray()
        val starts = LongArray(s.chunkStarts.size) { s.chunkStarts.elementAt(it) }
        var idx = 0
        var chunkStart = s.startAbs
        for (i in starts.indices) {
            chunkStart = starts[i]
            if (chunkStart + chunks[i].size > from) { idx = i; break }
        }
        var skip = (from - chunkStart).coerceAtLeast(0).toInt()
        for (i in idx until chunks.size) {
            val c = chunks[i]
            val start = if (i == idx) skip else 0
            if (start < c.size) out.write(c, start, c.size - start)
        }
        return out.toByteArray()
    }

    /** 播放端游标 */
    /**
     * 播放端游标。**绑定创建它的 RoomStream**：
     * begin() 在会话重启时会替换 rooms 里的对象，若 poll 每次按 roomId 重新查，
     * 旧读者就会操作到新对象（offset 与 startAbs 完全不匹配 → 读到错位数据或空）。
     * 绑定引用后，poll 发现「rooms 已换成别的对象」即返回 null 让调用方重连。
     */
    class Reader(val roomId: Long, var offset: Long, internal val stream: RoomStream)

    /** 播放端接入：返回「FLV 头 + 关键帧窗口」，并登记到 activeReaders */
    fun attach(roomId: Long): Pair<Reader, ByteArray>? {
        val s = rooms[roomId] ?: return null
        synchronized(lock) {

            // 必须从**关键帧 tag 的起始字节**起播。
            // 绝不能退回 s.startAbs：那是淘汰算法的字节边界，可能落在某个 tag 中间，
            // 从这里切片会让播放器把 tag 头当数据解析（实测出现 type=6、size=500万的乱流，
            // 表现为"播放器就绪但没声音"）。
            // 没有可用关键帧时返回 null，由调用方继续等待下一个关键帧（通常 2~5 秒）。
            // 起播点优先级：
            //  1) 窗口内最早的音频 tag —— 只播声音时最安全，且不必等视频关键帧
            //     （游戏直播 IDR 间隔可能 5~10 秒，死等关键帧会 503 超时）
            //  2) 视频关键帧（有则更好，画面也能解）
            //  3) 都没有则返回 null，让调用方继续等
            val audioStart = s.audioTagStarts.firstOrNull { it in s.startAbs until s.endAbs }
            val kf = s.lastKeyframeAbs
            val kfOk = kf >= s.startAbs && kf < s.endAbs
            val fromAbs = when {
                audioStart != null && (!kfOk || audioStart <= kf) -> audioStart
                kfOk -> kf
                else -> return null
            }
            val body = slice(s, fromAbs)
            val out = ByteArrayOutputStream(body.size + 13 + 64)
            s.flvHeader?.let { out.write(it) }
            // SPS/PPS 必须紧跟 FLV 头：H.264 解码器在解第一个关键帧前需要它。
            // 关键帧对齐只保证"从关键帧 tag 起播"，但 sequence header 是独立 tag，
            // 若它在窗口之外被淘汰，播放器会直接报 Source error / No start code。
            // AVC sequence header 是从流里抓的旧 tag，它的时间戳可能是很久以前（实测差 2 小时）。
            // 若原样补发，播放器时间轴会跳变（FLV ts 乱序）→ 解码失败。
            // 因此把它的时间戳重写为"首个可播放 tag 的时间戳"，保证时间轴单调。
            s.avcSeqTag?.let { seqTag ->
                val rewritten = seqTag.copyOf()
                val baseTs = firstTagTimestamp(s, fromAbs)
                if (rewritten.size >= 11 && baseTs >= 0) {
                    // FLV tag header: [0]=type/flags, [1..3]=dataSize, [4..6]=ts低24位, [7]=ts高8位
                    rewritten[4] = ((baseTs shr 16) and 0xFF).toByte()
                    rewritten[5] = ((baseTs shr 8) and 0xFF).toByte()
                    rewritten[6] = (baseTs and 0xFF).toByte()
                    rewritten[7] = ((baseTs shr 24) and 0xFF).toByte()
                }
                out.write(rewritten)
            }
            // AAC sequence header（AudioSpecificConfig）同样要补，且时间戳对齐首个可播放 tag。
            // 缺它时 FlvExtractor 的 AudioTagPayloadReader 拿不到格式 → SampleQueue NPE。
            s.aacSeqTag?.let { seqTag ->
                val rewritten = seqTag.copyOf()
                val baseTs = firstTagTimestamp(s, fromAbs)
                if (rewritten.size >= 11 && baseTs >= 0) {
                    rewritten[4] = ((baseTs shr 16) and 0xFF).toByte()
                    rewritten[5] = ((baseTs shr 8) and 0xFF).toByte()
                    rewritten[6] = (baseTs and 0xFF).toByte()
                    rewritten[7] = ((baseTs shr 24) and 0xFF).toByte()
                }
                out.write(rewritten)
            }
            out.write(body)
            val r = Reader(roomId, s.endAbs, s)
            s.activeReaders.add(r)
            return r to out.toByteArray()
        }
    }

    /** 读取 [fromAbs] 处 FLV tag 的时间戳（毫秒）；读不到返回 -1 */
    private fun firstTagTimestamp(s: RoomStream, fromAbs: Long): Long {
        return try {
            val head = slice(s, fromAbs)
            if (head.size < 11) return -1
            val lo = (head[4].toLong() and 0xFF) shl 16 or
                    ((head[5].toLong() and 0xFF) shl 8) or
                    (head[6].toLong() and 0xFF)
            val hi = (head[7].toLong() and 0xFF) shl 24
            lo or hi
        } catch (_: Exception) { -1 }
    }

    fun detach(reader: Reader) {
        val roomId = reader.roomId
        val s = reader.stream
        // 录制状态在锁外读取：relay.lock 内反向取 LiveRecorder.running 锁是唯一一条
        // relay→running 边，一旦将来有人在 running 锁内调 relay 就会成环。
        // 这里只做「锁外探测 + 锁内校验」，语义不变（真的移除了才关心是否还在录）。
        val stillRecording = LiveRecorder.isRecordingRoom(roomId)
        synchronized(lock) {
            s.activeReaders.remove(reader)
            // 只在该对象仍是当前会话时才回收房间（已被 begin 替换的旧对象随 GC 消失）
            if (rooms[roomId] === s && s.activeReaders.isEmpty() && !stillRecording) rooms.remove(roomId)
        }
    }

    /**
     * 播放端轮询新数据；无新数据返回空数组。
     *
     * 关键：若读者落后于缓冲窗口（被淘汰的数据已不存在），**不能静默跳过**——
     * 跳过会让 FLV tag 链出现空洞，解码器报 "Invalid NAL unit size" / "Packet mismatch"。
     * 此时返回 [RESYNC] 标记，让上层断开并重新 attach（从新关键帧重新起播）。
     */
    fun poll(r: Reader): ByteArray? {
        val s = r.stream
        var lagged = 0L
        val result: ByteArray? = synchronized(lock) {
            // 会话已被重建（begin 替换）或房间已删除：该读者属于上一代，让其重连
            if (rooms[r.roomId] !== s) return null
            if (r.offset < s.startAbs) {
                // 读者落后太多：要读的数据已被淘汰。直接跳过会在 FLV tag 链中留下空洞，
                // 解码器报 "Invalid NAL unit size"/"Packet mismatch" → 画面卡死。
                // 返回 null 让调用方断开并重新 attach（从新关键帧重新起播）。
                lagged = s.startAbs - r.offset
                null
            } else if (r.offset >= s.endAbs) {
                ByteArray(0)
            } else {
                val data = slice(s, r.offset)
                r.offset = s.endAbs
                data
            }
        }
        // 日志放到锁外：Logger 会落到文件锁+磁盘写，持 relay 全局锁做 IO
        // 会让同一房间的录制侧 feed() 与所有读者一起停摆
        if (lagged > 0) Logger.w("Relay", "读者落后缓冲窗口（$lagged 字节），触发重连")
        return result
    }
}
