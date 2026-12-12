package com.ddtv.app.core

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 录制流中继的本地 HTTP 端点：`http://127.0.0.1:<port>/live?roomId=<id>`
 *
 * 只监听回环，不对局域网暴露（这是播放器内部通道，不是调试接口）。
 * 响应为 `video/x-flv` 的**持久 chunked 流**：持续从 [LiveStreamRelay] 拉新数据写出。
 */
object LiveStreamServer {

    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false
    private val activeConns = java.util.concurrent.atomic.AtomicInteger(0)
    /** 活动连接：stop() 时逐个 close。Socket 没有写超时，对端不读时 writeChunk 会
     *  永久阻塞，只能靠主动关闭来打断 */
    private val connections = java.util.Collections.synchronizedSet(HashSet<java.net.Socket>())
    /** 连接全部断开后多久自动关闭端口（重连窗口内保持可用，避免频繁起停） */
    private const val IDLE_CLOSE_MS = 60_000L
    @Volatile var port: Int = 0
        private set
    @Volatile private var idleSince = 0L

    /** 单连接最长存活（防止僵尸连接堆积） */
    private const val MAX_CONN_MS = 6 * 3600 * 1000L
    /** 无数据时的轮询间隔 */
    private const val POLL_MS = 40L
    /**
     * 首包等待：录制刚开始、还没写满一个关键帧时，播放端会先等到有数据再吐。
     * 超过该时间仍无数据则返回 503，让播放器快速失败重试而不是永远挂着。
     */
    private const val FIRST_DATA_TIMEOUT_MS = 15000L

    fun ensureStarted(): Int = synchronized(this) {
        if (running && port > 0) return port
        val ss = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        port = ss.localPort
        server = ss
        running = true
        Thread({
            while (running) {
                val sock = try { ss.accept() } catch (_: Exception) { break }
                activeConns.incrementAndGet()
                connections.add(sock)
                Thread({
                    try { handle(sock) } finally {
                        activeConns.decrementAndGet()
                        connections.remove(sock)
                    }
                }, "LiveStreamConn").apply { isDaemon = true; start() }
            }
        }, "LiveStreamServer").apply { isDaemon = true; start() }
        // 空闲自关：收听完 60s 内无连接就释放端口（下次 urlFor 会重新拉起）
        Thread({
            while (running) {
                try { Thread.sleep(15_000) } catch (_: InterruptedException) { break }
                if (running && activeConns.get() == 0) {
                    idleSince = if (idleSince == 0L) System.currentTimeMillis() else idleSince
                    if (System.currentTimeMillis() - idleSince >= IDLE_CLOSE_MS) {
                        Logger.i("Relay", "中继端点空闲超时，关闭端口")
                        stop()
                        break
                    }
                } else {
                    idleSince = 0L
                }
            }
        }, "LiveStreamIdle").apply { isDaemon = true; start() }
        Logger.i("Relay", "中继端点已启动: http://127.0.0.1:$port/live")
        port
    }

    fun stop() = synchronized(this) {
        // 与 ensureStarted 互斥：否则并发下可能出现 "running=false 但 server 已重建"
        // 或 port 被读写交错，导致 urlFor() 返回 0 端口
        running = false
        try { server?.close() } catch (_: Exception) {}
        server = null
        port = 0
        idleSince = 0L
        try {
            connections.toList().forEach { c -> try { c.close() } catch (_: Exception) {} }
            connections.clear()
        } catch (_: Exception) {}
    }

    /** 播放地址 */
    fun urlFor(roomId: Long): String = "http://127.0.0.1:${ensureStarted()}/live?roomId=$roomId"

    private fun handle(sock: Socket) {
        var reader: LiveStreamRelay.Reader? = null
        var lastRecCheckAt = 0L
        try {
            // 握手阶段只需要几毫秒：给 5 秒足够（ServerSocket backlog=4，
            // 半开连接若卡 30 秒会占满 accept 队列，正常收听请求排不进来）
            sock.soTimeout = 5_000
            val head = readRequestHead(sock) ?: return
            sock.soTimeout = 30_000
            val firstLine = head.lineSequence().firstOrNull() ?: return
            val path = firstLine.split(" ").getOrNull(1) ?: "/"
            if (!path.startsWith("/live")) {
                respondError(sock, 404, "not found")
                return
            }
            val roomId = path.substringAfter("roomId=", "").substringBefore('&').toLongOrNull() ?: 0L
            if (roomId <= 0L) { respondError(sock, 400, "roomId required"); return }

            val attached = waitForStream(roomId)
            if (attached == null) { respondError(sock, 503, "该房间当前无录制流"); return }
            // stop() 可能刚在 waitForStream 期间发生：此时 socket 已被关闭，
            // 再写 200 响应头会抛 IOException（客户端看到"连接重置"而非明确状态）
            if (!running) { LiveStreamRelay.detach(attached.first); return }
            reader = attached.first
            val initial = attached.second

            val out = sock.getOutputStream()
            // 无 Content-Length：持续输出，用 connection close 界定结束
            out.write((
                "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/x-flv\r\n" +
                "Cache-Control: no-store\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n" +
                "Access-Control-Allow-Origin: *\r\n\r\n").toByteArray(Charsets.UTF_8))
            writeChunk(out, initial)
            out.flush()

            val deadline = System.currentTimeMillis() + MAX_CONN_MS
            while (running && !sock.isClosed && System.currentTimeMillis() < deadline) {
                val data = LiveStreamRelay.poll(reader)
                if (data == null) {
                    // 读者落后于缓冲窗口：主动断开，让播放器重连并从新关键帧起播
                    Logger.w("Relay", "缓冲区已淘汰该读者的数据，断开以便重连")
                    break
                }
                if (data.isNotEmpty()) {
                    writeChunk(out, data)
                    out.flush()
                } else {
                    // 录制已结束且无新数据 → 立即收尾（主动发 0-length chunk，
                    // 避免播放器干等 readTimeout 十几秒才报错重连）
                    if (LiveStreamRelay.isEnded(roomId)) {
                        Logger.i("Relay", "录制已结束，关闭监听连接 room=$roomId")
                        break
                    }
                    // isRecordingRoom 要拿录制线程的 running 锁：40ms 一次 × N 房间会与
                    // 录制热路径争用。这里节流到 1 秒一次（isEnded 已覆盖正常收尾）。
                    val now = System.currentTimeMillis()
                    if (now - lastRecCheckAt >= 1000L) {
                        lastRecCheckAt = now
                        if (!LiveRecorder.isRecordingRoom(roomId)) {
                            Logger.i("Relay", "录制已停止，关闭监听连接 room=$roomId")
                            break
                        }
                    }
                    Thread.sleep(POLL_MS)
                }
            }
            endChunked(out)
        } catch (_: Exception) {
            // 客户端断开/超时：正常路径
        } finally {
            reader?.let { LiveStreamRelay.detach(it) }
            try { sock.close() } catch (_: Exception) {}
        }
    }

    /**
     * 写一个 chunked 分块：`<hex 长度>\r\n<data>\r\n`。
     * 必须用 chunked：HTTP/1.1 响应既无 Content-Length 又无 Transfer-Encoding 是非法响应，
     * ExoPlayer/OkHttp 解析长度时会在 Loader 内抛 NullPointerException。
     */
    private fun writeChunk(out: java.io.OutputStream, data: ByteArray) {
        if (data.isEmpty()) return
        out.write(java.lang.Long.toHexString(data.size.toLong()).toByteArray(Charsets.US_ASCII))
        out.write(CRLF)
        out.write(data)
        out.write(CRLF)
    }

    private val CRLF = "\r\n".toByteArray(Charsets.US_ASCII)

    /** 正常结束 chunked 流（0 长度块） */
    private fun endChunked(out: java.io.OutputStream) {
        try {
            out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
        } catch (_: Exception) {}
    }

    /**
     * 等到该房间确实有可播放数据（或超时）。
     * 必须等到 endAbs > 0：relay 只在有读者后才开始缓冲，过早 attach 会拿到空 body，
     * ExoPlayer 首包等不到会在 readTimeout 后重试（表现为"点了没反应，十几秒后才出声"）。
     */
    private fun waitForStream(roomId: Long): Pair<LiveStreamRelay.Reader, ByteArray>? {
        val deadline = System.currentTimeMillis() + FIRST_DATA_TIMEOUT_MS
        while (running && System.currentTimeMillis() < deadline) {
            if (!LiveRecorder.isRecordingRoom(roomId)) {
                // 录制已停：如果还有残留缓冲就吐完，否则直接失败
                if (!LiveStreamRelay.hasData(roomId)) return null
            }
            val attached = LiveStreamRelay.attach(roomId)
            if (attached != null) {
                if (attached.second.isNotEmpty()) return attached
                // 空初始体：退回读者计数，等有数据再试，避免占用配额
                LiveStreamRelay.detach(attached.first)
            }
            // 250ms 一次：waitForStream 里要拿录制线程的 running 锁，100ms 高频争用
            Thread.sleep(250)
        }
        return null
    }

    private fun readRequestHead(sock: Socket): String? {
        val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
        val sb = StringBuilder()
        var lines = 0
        while (lines < 40) {
            val l = reader.readLine() ?: break
            if (l.isEmpty()) break
            sb.append(l).append('\n')
            lines++
        }
        return if (sb.isEmpty()) null else sb.toString()
    }

    private fun respondError(sock: Socket, code: Int, msg: String) {
        try {
            val body = msg.toByteArray(Charsets.UTF_8)
            sock.getOutputStream().use { out ->
                out.write(("HTTP/1.1 $code Error\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8))
                out.write(body)
            }
        } catch (_: Exception) {}
    }
}
