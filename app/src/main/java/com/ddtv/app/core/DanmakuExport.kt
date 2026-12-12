package com.ddtv.app.core

import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 弹幕 → 字幕(.srt / .ass)：把落盘/内存的弹幕生成可被播放器、剪辑软件加载的字幕文件。
 * 格式：
 *  - "srt"     → .srt 静态字幕（通用兼容，逐条字幕显示）
 *  - "ass"     → .ass 静态字幕（V4+ 样式，底部逐条叠加）
 *  - "assdm"   → .ass 弹幕（\move 从右往左滚动飞过，带弹幕颜色，最接近原版弹幕观感）
 * 渲染细节由 AssOptions 控制（设置页"字幕"页签；默认值=原行为）。
 */
object DanmakuExport {

    /** ASS 字幕渲染选项(设置页"字幕"页签) */
    data class AssOptions(
        val speed: Float = 1.0f,        // 滚动速度倍率(慢0.6/标准1.0/快1.4)
        val fontSize: Int = 26,         // 字号
        val tracks: Int = 6,            // 弹幕轨道数
        val showName: Boolean = true,   // 显示昵称
        val contentAll: Boolean = true, // 全部内容(含礼物/SC/上舰)
        val whiteColor: Boolean = false, // 统一白色
        val font: String = "Microsoft YaHei",
    )

    /** 从应用设置构造 ASS 选项 */
    fun optionsFromSettings(): AssOptions {
        val s = RoomManager.settings
        return AssOptions(
            speed = when (s.subSpeed) { "slow" -> 0.6f; "fast" -> 1.4f; else -> 1.0f },
            fontSize = s.subFontSize,
            tracks = s.subTracks,
            showName = s.subShowName,
            contentAll = s.subContentAll,
            whiteColor = s.subWhiteColor,
            font = s.subFont.ifBlank { "Microsoft YaHei" },
        )
    }

    private fun label(it: DanmakuItem, o: AssOptions): String {
        val show = if (o.showName) "${it.user}: " else ""
        return when (it.type) {
            "DANMU_MSG" -> show + it.content
            "SEND_GIFT" -> "【礼物】${it.user} 送出 ${it.content}"
            "SUPER_CHAT_MESSAGE" -> "【SC】${it.user}: ${it.content}"
            "GUARD_BUY", "GUARD_RENEW" -> "【上舰】${it.user} ${it.content}"
            else -> show + it.content
        }
    }

    /** 时间轴段：每条弹幕 [t, 下一条/末尾+5000)，返回 (start,end) ms */
    private fun segments(sorted: List<DanmakuItem>, startMs: Long): List<Pair<Long, Long>> {
        return sorted.mapIndexed { i, it ->
            val t = (it.time - startMs).coerceAtLeast(0)
            val next = if (i + 1 < sorted.size) sorted[i + 1].time else it.time + 5000
            val end = (next - startMs).coerceAtLeast(t + 800)
            t to end
        }
    }

    private fun fmtSrtTime(ms: Long): String {
        val t = ms.coerceAtLeast(0)
        val h = t / 3600000
        val m = (t % 3600000) / 60000
        val s = (t % 60000) / 1000
        val millis = t % 1000
        return String.format(Locale.CHINA, "%02d:%02d:%02d,%03d", h, m, s, millis)
    }

    /** 弹幕列表 → .srt 文本。startMs=时间原点(通常录像开始时间ms)；早于原点的归 0 */
    fun buildSrt(items: List<DanmakuItem>, startMs: Long): String {
        val sorted = items.sortedBy { it.time }
        if (sorted.isEmpty()) return ""
        val sb = StringBuilder()
        segments(sorted, startMs).forEachIndexed { idx, (t, end) ->
            sb.append(idx + 1).append('\n')
                .append(fmtSrtTime(t)).append(" --> ").append(fmtSrtTime(end)).append('\n')
                .append(label(sorted[idx], AssOptions())).append("\n\n")
        }
        return sb.toString()
    }

    private fun fmtAssTime(ms: Long): String {
        val t = ms.coerceAtLeast(0)
        val h = t / 3600000
        val m = (t % 3600000) / 60000
        val s = (t % 60000) / 1000
        val cs = (t % 1000) / 10
        return String.format(Locale.CHINA, "%d:%02d:%02d.%02d", h, m, s, cs)
    }

    private fun assHeader(fontSize: Int, font: String): String = "[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n\n" +
        "[V4+ Styles]\n" +
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n" +
        "Style: Default,$font,$fontSize,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,3,0,2,10,10,20,1\n\n" +
        "[Events]\n" +
        "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"

    /** 弹幕列表 → .ass 静态字幕（逐条底部叠加显示，适合当字幕看） */
    fun buildAss(items: List<DanmakuItem>, startMs: Long, opts: AssOptions = AssOptions()): String {
        val sorted = items.sortedBy { it.time }
        if (sorted.isEmpty()) return ""
        val sb = StringBuilder(assHeader(opts.fontSize, opts.font))
        val segs = segments(sorted, startMs)
        segs.forEachIndexed { i, (t, end) ->
            val text = escAss(label(sorted[i], opts))
            sb.append("Dialogue: 0,").append(fmtAssTime(t)).append(",").append(fmtAssTime(end))
                .append(",Default,,0,0,0,,").append(text).append('\n')
        }
        return sb.toString()
    }

    /** B站 0xRRGGBB → ASS 颜色 &H00BBGGRR（不透明）；0 或非法回退白色 */
    private fun assCol(color: Int): String {
        if (color == 0) return "&H00FFFFFF"
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return String.format(Locale.CHINA, "&H00%02x%02x%02x", b, g, r)
    }

    /**
     * ASS 文本转义。
     * - 反斜杠必须去掉：`\N` / `\h` / `\alpha` 等是 ASS 控制符
     * - 花括号必须替换：`{...}` 是 override tag 块，弹幕里输入 `{\alpha&HFF&}` 可让文字透明、
     *   `{\an8}` 可改对齐，等于让观众篡改字幕样式
     * 逗号不用处理：Dialogue 的 text 是最后一个字段，内部逗号合法
     */
    private fun escAss(s: String): String = s
        .replace("\\", "")
        .replace("\n", " ")
        .replace("\r", " ")
        .replace("{", "｛")
        .replace("}", "｝")

    /**
     * 弹幕列表 → .ass **弹幕**(滚动)：每条弹幕 \move 从右(1280)往左(-340)飞过，按条分轨道，带弹幕颜色。
     * 速度/字号/轨道数/昵称/内容/颜色由 opts 控制。
     */
    fun buildAssDanmaku(items: List<DanmakuItem>, startMs: Long, opts: AssOptions = AssOptions()): String {
        val sorted = items.sortedBy { it.time }.filter { opts.contentAll || it.type == "DANMU_MSG" }
        if (sorted.isEmpty()) return ""
        val sb = StringBuilder(assHeader(opts.fontSize, opts.font))
        val trackCount = opts.tracks
        val trackH = 44
        val y0 = 88
        val durMs = (3200f / opts.speed).toLong()
        val segs = segments(sorted, startMs)
        segs.forEachIndexed { i, (t, _) ->
            val it = sorted[i]
            val y = y0 + (i % trackCount) * trackH
            val col = if (opts.whiteColor) "&H00FFFFFF" else assCol(it.color)
            val text = escAss(label(it, opts))
            sb.append("Dialogue: 0,").append(fmtAssTime(t)).append(",").append(fmtAssTime(t + durMs))
                .append(",Default,,0,0,0,,{\\move(1280,$y,-340,$y)\\1c$col}").append(text).append('\n')
        }
        return sb.toString()
    }

    /** 从录像文件路径读同目录弹幕 json，生成同名字幕（format: srt|ass|assdm） */
    fun exportForVideo(videoPath: String, format: String?): String {
        val f = format ?: "srt"
        val ext = if (f == "srt") "srt" else "ass"
        return try {
            val vf = File(videoPath)
            if (!vf.exists()) return """{"code":-1,"msg":"文件不存在"}"""
            val dir = vf.parentFile ?: return """{"code":-1,"msg":"无目录"}"""
            val startMs0 = videoStartMs(vf)
            val items = readDanmakuForVideo(dir, startMs0)
            if (items.isEmpty()) return """{"code":-1,"msg":"该目录下没有弹幕数据(需先录制并落盘弹幕)"}"""
            val startMs = startMs0
            val opts = optionsFromSettings()
            val text = when (f) {
                "ass" -> buildAss(items, startMs, opts)
                "assdm" -> buildAssDanmaku(items, startMs, opts)
                else -> buildSrt(items, startMs)
            }
            if (text.isBlank()) return """{"code":-1,"msg":"弹幕数据为空"}"""
            val out = File(dir, vf.nameWithoutExtension + "." + ext)
            out.writeText(text, Charsets.UTF_8)
            Logger.i("Danmaku", "字幕已生成: ${out.name} ($f, ${items.size}条)")
            """{"code":1,"msg":"字幕已生成","path":"${out.absolutePath}","count":${items.size},"format":"$f"}"""
        } catch (e: Exception) {
            """{"code":-1,"msg":"生成字幕失败: ${e.message}"}"""
        }
    }

    /** 解析录像开始时间(ms)：优先文件名 [YYYY-MM-DD HH-mm-ss]，失败用文件修改时间 */
    private fun videoStartMs(vf: File): Long {
        val m = Regex("""\[(\d{4}-\d{2}-\d{2} \d{2}-\d{2}-\d{2})\]""").find(vf.name)
        if (m != null) {
            return try {
                SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.CHINA)
                    .parse(m.groupValues[1])!!.time
            } catch (_: Exception) { vf.lastModified() }
        }
        return vf.lastModified()
    }

    /** 读目录下所有 danmu_*.json，合并弹幕条目 */
    private fun readDanmakuJsons(dir: File): List<DanmakuItem> {
        return readDanmakuFiles(dir.listFiles { f -> f.name.matches(Regex("danmu_.*\\.json")) }?.toList() ?: emptyList())
    }

    /**
     * 只挑与视频同属一次录制会话的弹幕文件。
     * 同一天目录下可能有多个 danmu_*.json（每段录制一个），全量读会把别的段的
     * 弹幕混进本视频的字幕，时间轴完全错位。
     * 判据：文件首条弹幕时间落在视频开始时间前 5 分钟内、且最接近视频开始时间的那个。
     */
    private fun readDanmakuForVideo(dir: File, startMs: Long): List<DanmakuItem> {
        val files = dir.listFiles { f -> f.name.matches(Regex("danmu_.*\\.json")) } ?: return emptyList()
        var best: File? = null
        var bestDelta = Long.MAX_VALUE
        files.forEach { f ->
            val first = try {
                JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("items")
                    ?.optJSONObject(0)?.optLong("time", 0L) ?: 0L
            } catch (_: Exception) { 0L }
            if (first <= 0L) return@forEach
            if (first < startMs - 5 * 60_000L) return@forEach   // 明显属于更早的一段
            val delta = kotlin.math.abs(first - startMs)
            if (delta < bestDelta) { best = f; bestDelta = delta }
        }
        val chosen = best ?: return emptyList()
        return readDanmakuFiles(listOf(chosen))
    }

    private fun readDanmakuFiles(files: List<File>): List<DanmakuItem> {
        val out = ArrayList<DanmakuItem>()
        files.forEach { f ->
            try {
                val o = JSONObject(f.readText(Charsets.UTF_8))
                val arr = o.optJSONArray("items") ?: return@forEach
                for (i in 0 until arr.length()) {
                    val j = arr.optJSONObject(i) ?: continue
                    out.add(DanmakuItem(
                        type = j.optString("type", "DANMU_MSG"),
                        user = j.optString("user", ""),
                        uid = j.optLong("uid", 0),
                        content = j.optString("content", ""),
                        time = j.optLong("time", System.currentTimeMillis()),
                        color = j.optInt("color", 0),
                        extra = j.optString("extra", ""),
                    ))
                }
            } catch (_: Exception) {}
        }
        return out
    }

    /** 录制结束自动字幕：弹幕缓冲 → <base>.<ext>(format: srt|ass|assdm)；无弹幕返回 null */
    fun saveForAuto(items: List<DanmakuItem>, base: File, format: String?): File? {
        if (items.isEmpty()) return null
        val f = format ?: "srt"
        val ext = if (f == "srt") "srt" else "ass"
        val start = items.minOfOrNull { it.time } ?: 0
        val opts = optionsFromSettings()
        val text = when (f) {
            "ass" -> buildAss(items, start, opts)
            "assdm" -> buildAssDanmaku(items, start, opts)
            else -> buildSrt(items, start)
        }
        if (text.isBlank()) return null
        val out = File(base.absolutePath + "." + ext)
        return try { out.writeText(text, Charsets.UTF_8); out } catch (_: Exception) { null }
    }
}
