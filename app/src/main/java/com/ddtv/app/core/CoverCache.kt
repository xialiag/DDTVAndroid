package com.ddtv.app.core

/**
 * 封面图片磁盘缓存：
 * - 网络封面/头像（房间 cover/face）→ cacheDir/covers/<md5(url)>.img，WebView 经 FileProvider 加载
 * - 音频嵌入封面（m4a 元数据 embeddedPicture）→ 同目录 <md5(路径|mtime)>.img，0 字节 = 无封面负缓存
 * 目标：录制文件列表/房间列表秒出封面，不依赖网络重复拉取；失败 30s 内不重试。
 */
object CoverCache {
    @Volatile private var dir: java.io.File? = null
    private val inflight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val negative = java.util.concurrent.ConcurrentHashMap<String, Long>()  // key -> 失败时间戳

    /** 缓存目录总字节上限：录制的嵌入封面按 (路径|mtime) 建键，文件改名/修复后旧键永不复用，
     *  不设上限会长期增长到数百 MB（cacheDir 系统不主动清）。 */
    private const val MAX_CACHE_BYTES = 50L * 1024 * 1024
    /** 负缓存条目上限：避免失败 URL 无限累积 */
    private const val MAX_NEGATIVE = 500
    @Volatile private var lastTrimAt = 0L

    private val inited = java.util.concurrent.atomic.AtomicBoolean(false)
    private val initLock = Any()

    fun init(context: android.content.Context) {
        if (inited.get()) return
        synchronized(initLock) {
            if (inited.get()) return
            try {
                dir = java.io.File(context.cacheDir, "covers").apply { mkdirs() }
                inited.set(true)
            } catch (e: Exception) {
                Logger.e("Cover", "缓存目录初始化失败: ${e.message}")
            }
        }
    }

    private fun md5(s: String): String {
        return try {
            val d = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray())
            d.joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            s.hashCode().toString()
        }
    }

    /** 缓存文件路径（不存在也会返回，调用方自行判断） */
    fun cacheFile(key: String): java.io.File? {
        val d = dir ?: return null
        return java.io.File(d, md5(key) + ".img")
    }

    /** 命中的网络封面缓存文件，未命中返回 null（不发起下载） */
    fun cachedFile(url: String): java.io.File? {
        if (url.isBlank() || !url.startsWith("http")) return null
        val f = cacheFile(url) ?: return null
        return if (f.exists() && f.length() > 0) f else null
    }

    /** 原子写缓存文件（temp + rename，避免 WebView 读到半截文件） */
    fun writeCache(key: String, bytes: ByteArray): java.io.File? {
        val f = cacheFile(key) ?: return null
        trimIfNeeded()
        return try {
            val tmp = java.io.File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(bytes)
            if (tmp.renameTo(f) || f.exists()) f else null
        } catch (_: Exception) { null }
    }

    /** 超过上限时按最后修改时间淘汰最旧的一半（最多每 5 分钟检查一次） */
    private fun trimIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastTrimAt < 5 * 60 * 1000L) return
        lastTrimAt = now
        val d = dir ?: return
        try {
            // 负缓存淘汰必须在磁盘容量判断之前：绝大多数时候总大小远低于上限，
            // 原来放在 `if (total <= MAX_CACHE_BYTES) return` 之后等于永不执行，
            // 失败 URL（每次刷新都换签名参数）会无限累积。
            if (negative.size > MAX_NEGATIVE) {
                negative.entries.sortedBy { it.value }.take(negative.size - MAX_NEGATIVE)
                    .forEach { negative.remove(it.key) }
            }
            val files = d.listFiles()?.filter { it.isFile } ?: return
            var total = files.sumOf { it.length() }
            if (total <= MAX_CACHE_BYTES) return
            // 保留最近 10 分钟写入的文件：刚缓存好就被删会让正在加载的 <img content://>
            // 直接显示裂图（WebView 拿到 URI 后异步读，删除窗口足够踩中）
            val protectAfter = now - 10 * 60 * 1000L
            files.sortedBy { it.lastModified() }.forEach { f ->
                if (total <= MAX_CACHE_BYTES) return@forEach
                if (f.lastModified() >= protectAfter) return@forEach
                total -= f.length()
                f.delete()
            }
        } catch (_: Exception) {}
    }

    /** 异步下载并缓存网络图片；完成回调 onDone(File?)；并发去重 + 失败负缓存 */
    fun cacheAsync(url: String, onDone: ((java.io.File?) -> Unit)? = null) {
        if (url.isBlank() || !url.startsWith("http")) return
        if (cachedFile(url) != null) return
        val now = System.currentTimeMillis()
        if (now - (negative[url] ?: 0) < 30_000) return
        if (!inflight.add(url)) return
        Thread({
            try {
                val bytes = Http.getBytes(url, referer = "https://www.bilibili.com/", timeoutMs = 15000)
                // 回调移到 try 外：onDone 是外部 lambda，它自己抛异常不应被当成
                //「下载失败」写进负缓存 30 秒（会让封面整整半分钟拿不到）
                val result = if (bytes.isNotEmpty()) writeCache(url, bytes) else null
                try { onDone?.invoke(result) } catch (e: Exception) { Logger.w("Cover", "封面回调异常: ${e.message}") }
            } catch (e: Exception) {
                negative[url] = System.currentTimeMillis()
                try { onDone?.invoke(null) } catch (_: Exception) {}
            } finally {
                inflight.remove(url)
            }
        }, "CoverCache").apply { isDaemon = true; start() }
    }

    /** 缓存文件 → content:// URI（WebView 可加载） */
    fun uriFor(context: android.content.Context, f: java.io.File): String? {
        return try {
            androidx.core.content.FileProvider.getUriForFile(context, "com.ddtv.app.fileprovider", f).toString()
        } catch (_: Exception) { null }
    }
}
