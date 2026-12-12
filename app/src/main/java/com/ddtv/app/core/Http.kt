package com.ddtv.app.core

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/**
 * HTTP 工具（沿用 BBDownAndroid 方案）
 * 支持 gzip/deflate、自动重定向、Cookie/Referer/UA 头
 */
object Http {
    @Volatile var cookie: String = ""
    @Volatile var userAgent: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36 Edg/129.0.0.0"
    /** PCDN 节点要求的 B站 App 指纹（upsig 防盗链网关校验 UA 且不接受浏览器 Referer；实测仅 App UA+无 Referer 放行） */
    @Volatile var appUserAgent: String =
        "Bilibili/8980200 (Android ${android.os.Build.VERSION.RELEASE}; ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}; com.bilibili.app.blue; 8980200) " +
            "Dalvik/2.1.0 (Linux; U; Android ${android.os.Build.VERSION.RELEASE}; Build/${android.os.Build.ID})"

    // ===== 请求频率探针 =====
    // B 站风控按"每分钟请求数"判定；把真实频率暴露出来，才能区分代码问题与
    // 房间数/多设备叠加把量打超（原来只能靠猜）
    private val reqWindowStart = java.util.concurrent.atomic.AtomicLong(0)
    private val reqInWindow = java.util.concurrent.atomic.AtomicInteger(0)
    private val reqLastWindow = java.util.concurrent.atomic.AtomicInteger(0)
    private val reqPeak = java.util.concurrent.atomic.AtomicInteger(0)
    private const val WINDOW_MS = 60_000L

    private val reqPoll = java.util.concurrent.atomic.AtomicInteger(0)
    private val reqHeartbeat = java.util.concurrent.atomic.AtomicInteger(0)
    private val reqOther = java.util.concurrent.atomic.AtomicInteger(0)

    /** 按 URL 粗分类计数：风控排障时能直接看出是轮询多还是心跳多 */
    private fun countRequest(url: String) {
        when {
            url.contains("get_status_info_by_uids") || url.contains("room_init") -> reqPoll.incrementAndGet()
            url.contains("live-trace") || url.contains("x25Kn") || url.contains("heartbeat") -> reqHeartbeat.incrementAndGet()
            else -> reqOther.incrementAndGet()
        }
        val now = System.currentTimeMillis()
        val start = reqWindowStart.get()
        if (start == 0L) { reqWindowStart.compareAndSet(0L, now); return }
        if (now - start >= WINDOW_MS) {
            if (reqWindowStart.compareAndSet(start, now)) {
                val lw = reqInWindow.getAndSet(1)
                reqLastWindow.set(lw)
                if (lw > reqPeak.get()) reqPeak.set(lw)
            }
        } else {
            reqInWindow.incrementAndGet()
        }
    }

    fun statsJson(): String = org.json.JSONObject().apply {
        put("perMin", reqInWindow.get())
        put("lastMin", reqLastWindow.get())
        put("peak", reqPeak.get())
        put("poll", reqPoll.get())
        put("heartbeat", reqHeartbeat.get())
        put("other", reqOther.get())
    }.toString()

    /** 非 2xx 响应：带状态码，供上层识别 412/403 风控并触发指纹刷新 */
    class HttpException(val code: Int, url: String, body: String) :
        java.io.IOException("HTTP $code ${url.substringBefore('?')} ${body.replace(Regex("\\s+"), " ").take(120)}")

    /** GET 文本，自动解压 */
    fun get(url: String, extraCookie: String = "", referer: String = "", ua: String = userAgent): String {
        val bytes = getBytes(url, "GET", null, extraCookie, referer, ua = ua)
        return String(bytes, Charsets.UTF_8)
    }

    /** POST 表单数据，返回文本 */
    fun postForm(url: String, formData: Map<String, String>, extraCookie: String = "", referer: String = ""): String {
        val body = formData.entries.joinToString("&") {
            java.net.URLEncoder.encode(it.key, "UTF-8") + "=" + java.net.URLEncoder.encode(it.value, "UTF-8")
        }.toByteArray(Charsets.UTF_8)
        val bytes = postBytes(url, body, "application/x-www-form-urlencoded", extraCookie, referer)
        return String(bytes, Charsets.UTF_8)
    }

    /**
     * .NET 兼容表单编码（RFC 1738 子集）：保留 `-_.!~*'()` 等字符，空格转 `+`。
     * Java URLEncoder 会把括号/逗号等全转 %XX，若服务端按 .NET 风格解码重算签名（如 x25Kn 心跳的 ua），
     * 两端值不一致会导致 sign check failed —— 心跳类请求必须用本编码。
     */
    fun encodeFormCompat(s: String): String {
        val keep = "-_.!~*'()"
        val sb = StringBuilder(s.length)
        s.toByteArray(Charsets.UTF_8).forEach { b ->
            val c = b.toInt() and 0xFF
            when {
                c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code -> sb.append(c.toChar())
                c == ' '.code -> sb.append('+')
                keep.contains(c.toChar()) -> sb.append(c.toChar())
                else -> sb.append('%').append(String.format("%02X", c))
            }
        }
        return sb.toString()
    }

    /** POST 表单（.NET 兼容编码，心跳专用） */
    fun postFormCompat(url: String, formData: Map<String, String>, extraCookie: String = "", referer: String = ""): String {
        val body = formData.entries.joinToString("&") {
            encodeFormCompat(it.key) + "=" + encodeFormCompat(it.value)
        }.toByteArray(Charsets.UTF_8)
        val bytes = postBytes(url, body, "application/x-www-form-urlencoded", extraCookie, referer)
        return String(bytes, Charsets.UTF_8)
    }

    /** POST JSON 字符串（原版 room.cs 的 get_status_info_by_uids 用裸 JSON body） */
    fun postJson(url: String, jsonBody: String, extraCookie: String = "", referer: String = ""): String {
        val bytes = postBytes(url, jsonBody.toByteArray(Charsets.UTF_8), "application/json", extraCookie, referer)
        return String(bytes, Charsets.UTF_8)
    }

    /** POST 字节流，指定 Content-Type */
    fun postBytes(
        url: String, body: ByteArray, contentType: String,
        extraCookie: String = "", referer: String = "",
        timeoutMs: Int = 30_000
    ): ByteArray {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = true
                connectTimeout = minOf(10_000, timeoutMs)
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept-Encoding", "gzip, deflate")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                setRequestProperty("Content-Type", contentType)
                val ck = joinCookie(cookie, extraCookie)
                if (ck.isNotEmpty()) setRequestProperty("Cookie", ck)
                if (referer.isNotEmpty()) setRequestProperty("Referer", referer)
                doOutput = true
            }
            conn.outputStream.use { it.write(body) }
            countRequest(url)
            return decodeStream(conn, openStream(conn))
        } catch (e: Exception) {
            val code = try { conn?.responseCode } catch (_: Exception) { null }
            val snippet = try {
                conn?.errorStream?.use { it.readBytes().toString(Charsets.UTF_8).replace(Regex("\\s+"), " ").take(160) }
            } catch (_: Exception) { null }
            Logger.e("Http", "POST请求失败 $url: ${e.javaClass.simpleName}: ${e.message}" +
                (if (code != null) " [http=$code]" else "") +
                (if (!snippet.isNullOrBlank()) " body=$snippet" else ""))
            if (code != null && code !in 200..399) throw HttpException(code, url, snippet ?: "")
            throw e
        } finally {
            conn?.disconnect()
        }
    }

    /** GET 字节流 */
    fun getBytes(
        url: String, method: String = "GET", body: ByteArray? = null,
        extraCookie: String = "", referer: String = "", range: String = "", timeoutMs: Int = 30000,
        ua: String = userAgent
    ): ByteArray {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = true
                connectTimeout = 10000
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept-Encoding", "gzip, deflate")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                val ck = joinCookie(cookie, extraCookie)
                if (ck.isNotEmpty()) setRequestProperty("Cookie", ck)
                // Referer 白名单覆盖全部 B 站域名：原来只匹配 api.bilibili.com / bilivideo，
                // api.live.bilibili.com（room_init/批量状态/弹幕服务器）裸奔无 Referer，
                // 是 412 风控的高危特征之一（PCDN 裸 IP 走不到这里，另一条路径不加 Referer）
                val ref = if (referer.isNotEmpty()) referer
                else if (url.contains("bilibili.com") || url.contains("bilivideo") || url.contains("hdslb.com")) "https://www.bilibili.com/" else ""
                if (ref.isNotEmpty()) setRequestProperty("Referer", ref)
                if (range.isNotEmpty()) setRequestProperty("Range", range)
                if (body != null) {
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                }
            }
            if (body != null) conn.outputStream.use { it.write(body) }
            countRequest(url)
            return decodeStream(conn, openStream(conn))
        } catch (e: Exception) {
            // 非 2xx 一定要带状态码与响应体片段：只报 FileNotFoundException 时
            // 无法区分 412 风控 / 403 防盗链 / 404，远端排障等于盲猜
            val code = try { conn?.responseCode } catch (_: Exception) { null }
            val snippet = try {
                conn?.errorStream?.use { it.readBytes().toString(Charsets.UTF_8).replace(Regex("\\s+"), " ").take(160) }
            } catch (_: Exception) { null }
            Logger.e("Http", "请求失败 $url: ${e.javaClass.simpleName}: ${e.message}" +
                (if (code != null) " [http=$code]" else "") +
                (if (!snippet.isNullOrBlank()) " body=$snippet" else ""))
            if (code != null && code !in 200..399) throw HttpException(code, url, snippet ?: "")
            throw e
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 按状态码选择响应流。
     * 关键：HttpURLConnection 在 4xx/5xx 时访问 inputStream 会抛 FileNotFoundException，
     * 必须改走 errorStream —— 否则业务错误（如 412 风控/404）会被当成网络异常，
     * 且日志里只剩 FileNotFoundException，看不到真正原因。
     */
    private fun openStream(conn: HttpURLConnection): InputStream {
        val code = conn.responseCode
        return if (code in 200..399) conn.inputStream
               else conn.errorStream ?: java.io.ByteArrayInputStream(ByteArray(0))
    }

    private fun decodeStream(conn: HttpURLConnection, raw: InputStream): ByteArray {
        val code = conn.responseCode
        // 错误响应可能没有 body（errorStream 为 null）。此时不能回退到 raw：
        // HttpURLConnection 已把 raw 消费/关闭，二次读会抛 IOException 并掩盖真实状态码。
        val stream: InputStream = if (code in 200..399) raw else (conn.errorStream ?: return ByteArray(0))
        val encoding = conn.contentEncoding ?: ""
        val decoded: InputStream = when (encoding) {
            "gzip" -> GZIPInputStream(stream)
            "deflate" -> InflaterInputStream(stream)
            else -> stream
        }
        return decoded.use { it.readBytes() }
    }

    private fun joinCookie(base: String, extra: String): String {
        val parts = mutableListOf<String>()
        if (base.trim().isNotEmpty()) parts.add(base.trim().trim(';').trim())
        if (extra.trim().isNotEmpty()) parts.add(extra.trim().trim(';').trim())
        return parts.joinToString("; ")
    }
}
