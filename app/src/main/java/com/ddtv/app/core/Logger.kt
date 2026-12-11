package com.ddtv.app.core

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * 轻量日志：内存环形缓冲 + 监听器推送到 UI（移植 DDTV Core/LogModule/log.cs 思路）
 * seq 为全局自增序号，调试服务器用它做增量拉取/长轮询（实时检测）。
 *
 * 日志保存（BBDownAndroid 同款能力）：
 *  - 每条日志追加写入应用私有目录 logs/ddtv_YYYYMMDD.log（按天轮转，保留最近 7 天），
 *    重启不丢，DebugServer/设置页可导出、分享、查看。
 *  - 崩溃日志（CrashHandler）写在同目录 crash_*.txt。
 */
object Logger {

    data class LogLine(val roomId: Long, val level: String, val msg: String, val time: Long = System.currentTimeMillis(), val seq: Long = 0)

    interface Listener {
        fun onLog(line: LogLine)
    }

    @Volatile var listener: Listener? = null

    private val buffer = ConcurrentLinkedQueue<LogLine>()
    private val seqGen = AtomicLong(0)

    private const val MAX_BUFFER = 500
    private const val KEEP_DAYS = 7

    @Volatile private var appContext: Context? = null
    private val fileLock = Any()
    /** writer 线程已出队、尚未落盘的批次：flush() 需要它，否则崩溃时会丢最后一批日志 */
    private val batchLock = Any()
    @Volatile private var inflightBatch: List<LogLine>? = null
    /** 跨天检测的当前文件名日期。writer 线程与 CrashHandler.flush 都会读写，必须 volatile。 */
    @Volatile private var currentDay = ""

    /** 初始化文件日志上下文（MainActivity.onCreate 调用；未调用时仅内存日志） */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** 日志文件目录（外部私有目录，无需存储权限） */
    fun logDir(): File? = appContext?.getExternalFilesDir(null)?.let { File(it, "logs") }

    /** 单条日志最大字符数（保留尾部，避免超大输出占满内存与磁盘） */
    private const val MAX_MSG_LEN = 4000

    private fun push(roomId: Long, level: String, msg: String) {
        // 单条消息上限：日志队列 500 条，若每条可达数十 MB（如整段 FFmpeg 输出/JSON），
        // 内存会被瞬间吃满；截断不影响排查（关键错误总在末尾，保留尾部）。
        val safeMsg = if (msg.length > MAX_MSG_LEN) "…(已截断 ${msg.length - MAX_MSG_LEN} 字)…" + msg.takeLast(MAX_MSG_LEN) else msg
        val line = LogLine(roomId, level, safeMsg, System.currentTimeMillis(), seqGen.incrementAndGet())
        buffer.add(line)
        while (buffer.size > MAX_BUFFER) buffer.poll()
        listener?.onLog(line)
        if (level == "error" || level == "warn") {
            android.util.Log.w("DDTV", "[$roomId][$level] $msg")
        } else {
            android.util.Log.i("DDTV", "[$roomId] $msg")
        }
        enqueueFile(line)
    }

    // ============ 异步文件写入 ============
    // 原来在 push() 里同步 appendText：弹幕高频路径（onMessage 线程）每条日志都要
    // 开关一次文件 + 两次 SimpleDateFormat，弹幕风暴时明显卡顿。
    // 改为单消费者线程 + 批量写：入队永不阻塞调用方；线程攒齐或超时后一次写盘。
    private val fileQueue = ConcurrentLinkedQueue<LogLine>()
    @Volatile private var writerThread: Thread? = null

    private fun enqueueFile(line: LogLine) {
        if (appContext == null) return
        fileQueue.add(line)
        // 上限保护：异常场景下（写盘持续失败）不让队列无限增长
        if (fileQueue.size > 5000) repeat(1000) { fileQueue.poll() ?: return@repeat }
        if (writerThread?.isAlive != true) {
            synchronized(this) {
                if (writerThread?.isAlive != true) {
                    writerThread = Thread({ writerLoop() }, "LogWriter").apply { isDaemon = true; start() }
                }
            }
        }
    }

    private fun writerLoop() {
        while (true) {
            try {
                val first = fileQueue.poll()
                if (first == null) { Thread.sleep(200); continue }
                // 攒批：一次写盘处理尽可能多的日志（写一半时新到的留给下一轮）
                val batch = ArrayList<LogLine>(64)
                batch.add(first)
                while (batch.size < 200) { batch.add(fileQueue.poll() ?: break) }
                synchronized(batchLock) { inflightBatch = batch }
                appendBatchToFile(batch)
                synchronized(batchLock) { if (inflightBatch === batch) inflightBatch = null }
            } catch (_: InterruptedException) {
                return
            } catch (_: Exception) {
                try { Thread.sleep(500) } catch (_: InterruptedException) { return }
            }
        }
    }

    /** 进程退出/需要立刻落盘时调用（如 CrashHandler） */
    fun flush() {
        // writer 线程取出的批次已经离开 fileQueue，只看队列会漏掉它手里那批
        // —— 崩溃现场最关键的几条恰好就在其中（进程被杀时队列里通常已经空了）。
        val extra = synchronized(batchLock) { inflightBatch.also { inflightBatch = null } }
        val pending = ArrayList<LogLine>()
        if (extra != null) pending.addAll(extra)  // 更早的批次排在前面
        while (true) { pending.add(fileQueue.poll() ?: break) }
        if (pending.isNotEmpty()) appendBatchToFile(pending)
    }

    private fun appendBatchToFile(lines: List<LogLine>) {
        val ctx = appContext ?: return
        try {
            // getExternalFilesDir 在 CE 存储未解锁（开机早期）/SD 卡拔出时返回 null，
            // 直接 File(null, "logs") 会抛 NPE 并被外层 catch 吞掉 → 日志静默全丢。
            val baseDir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val dir = File(baseDir, "logs").apply { mkdirs() }
            synchronized(fileLock) {
                val sb = StringBuilder()
                // 必须在锁内读取：flush() 与 writer 线程并发时，锁外快照会各自判断"跨天"，
                // 导致两边都切文件、各自 append，日志文件被交错写坏（崩溃现场最关键的几条恰在此刻）
                var day = currentDay
                for (line in lines) {
                    val d = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date(line.time))
                    if (d != day) {
                        // 跨天：先把已攒的写掉，再切文件
                        if (sb.isNotEmpty()) { flushBuf(dir, day, sb) }
                        day = d
                        currentDay = d
                        cleanupOldFiles(dir)
                    }
                    val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA).format(Date(line.time))
                    sb.append('[').append(time).append("][").append(line.level).append("][").append(line.roomId).append("] ").append(line.msg).append('\n')
                }
                if (sb.isNotEmpty()) flushBuf(dir, day, sb)
            }
        } catch (_: Exception) {}
    }

    private fun flushBuf(dir: File, day: String, sb: StringBuilder) {
        try {
            File(dir, "ddtv_$day.log").appendText(sb.toString(), Charsets.UTF_8)
        } catch (_: Exception) {}
        sb.setLength(0)
    }

    /** 清理超过保留天数的旧日志文件 */
    private fun cleanupOldFiles(dir: File) {
        try {
            val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24 * 3600 * 1000L
            dir.listFiles { f -> f.name.startsWith("ddtv_") && f.name.endsWith(".log") }
                ?.forEach { f -> if (f.lastModified() < cutoff) f.delete() }
        } catch (_: Exception) {}
    }

    fun d(roomId: Long, msg: String) = push(roomId, "debug", msg)
    fun d(tag: String, msg: String) = push(0, "debug", "[$tag] $msg")
    fun i(roomId: Long, msg: String) = push(roomId, "info", msg)
    fun i(tag: String, msg: String) = push(0, "info", "[$tag] $msg")
    fun w(roomId: Long, msg: String) = push(roomId, "warn", msg)
    fun w(tag: String, msg: String) = push(0, "warn", "[$tag] $msg")
    fun e(roomId: Long, msg: String) = push(roomId, "error", msg)
    fun e(tag: String, msg: String) = push(0, "error", "[$tag] $msg")

    /** 错误 + 完整堆栈（异常链一并写入，崩溃排查用） */
    fun e(tag: String, msg: String, throwable: Throwable) {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        pw.println(msg)
        pw.println("  异常类型: ${throwable.javaClass.name}")
        pw.println("  异常消息: ${throwable.message}")
        pw.println("  堆栈跟踪:")
        throwable.printStackTrace(pw)
        var cause = throwable.cause
        var depth = 0
        while (cause != null && depth < 10) {
            depth++
            pw.println("  Caused by ($depth): ${cause.javaClass.name}: ${cause.message}")
            cause.printStackTrace(pw)
            cause = cause.cause
        }
        push(0, "error", "[$tag] ${sw.toString().trim()}")
    }

    // limit 来自 JS/DebugServer，负数会让 takeLast 抛 IllegalArgumentException
    fun recent(limit: Int = 200): List<LogLine> = buffer.toList().takeLast(limit.coerceIn(0, 1000))

    /** 当前最大序号（增量拉取水位） */
    fun maxSeq(): Long = seqGen.get()

    /** 取 seq 之后的日志（增量，调试服务器长轮询用） */
    fun since(seq: Long): List<LogLine> = buffer.toList().filter { it.seq > seq }

    /** 清空内存日志（文件日志保留，供导出/回溯） */
    fun clear() {
        buffer.clear()
    }

    /** 当前日志条数 */
    fun getCount(): Int = buffer.size

    /** 全部内存日志（导出用，带房间号） */
    fun getAll(): String {
        return buffer.toList().joinToString("\n") { l ->
            val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA).format(Date(l.time))
            "[$time][${l.level}][${l.roomId}] ${l.msg}"
        }
    }

    /** 当日日志文件（DebugServer 下载/查看用）；无则 null */
    fun currentLogFile(): File? {
        val dir = logDir() ?: return null
        val day = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date())
        val f = File(dir, "ddtv_$day.log")
        return if (f.exists()) f else null
    }

    /** 导出内存日志到文件（带文件头，BBDown 同款） */
    fun exportToFile(targetFile: File) {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        pw.println("====== DDTV 调试日志 ======")
        pw.println("导出时间: ${Date()}")
        pw.println("日志条数: ${getCount()}")
        pw.println("==========================================")
        pw.println()
        pw.println(getAll())
        pw.flush()
        targetFile.writeText(sw.toString(), Charsets.UTF_8)
    }
}
