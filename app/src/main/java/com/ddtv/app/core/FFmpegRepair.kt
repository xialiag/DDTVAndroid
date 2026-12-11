package com.ddtv.app.core

import com.arthenica.ffmpegkit.FFmpegKit
import java.io.File

/**
 * FFmpeg 修复工具（对应原版 ToolsPage 手动修复 + Tools/Transcode.cs + Fmp4Repair.cs）
 * - remux: 快速转封装（flv→mp4，-c copy 不重编码）
 * - repair: 修复损坏文件（-err_detect ignore_err 重封装，处理录制中断导致的损坏）
 * - transcode: 完整转码（H.264 重编码，修复时间轴/编码损坏，较慢）
 */
object FFmpegRepair {

    @Volatile var listener: ((roomId: Long, file: String, ok: Boolean, msg: String) -> Unit)? = null

    /** 正在处理的输出文件（防同一文件被并发修复互相覆盖） */
    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 最近一次失败的错误摘要（供 UI 展示详细失败原因） */
    @Volatile var lastError: String = ""

    /** 任务系统的活动 FFmpeg 会话（taskId → session，供取消） */
    private val activeSessions = java.util.concurrent.ConcurrentHashMap<String, com.arthenica.ffmpegkit.FFmpegSession>()
    /**
     * 每个 "taskId:mode" 当前会话的代数。FFmpeg 回调是异步的：用户点重试后新会话已开跑，
     * 旧会话的回调可能随后才到，会把新任务的终态覆盖成失败并把新产物删掉。
     * 回调里比对代数，非当前一代直接丢弃。
     */
    private val sessionGen = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 构造修复命令（任务系统与同步版共用）
     * 注意：ffmpeg-kit-full（非 GPL 构建）不含 libx264，转码只能用内置编码器 mpeg4（Android 播放器兼容）。
     */
    /**
     * ffmpeg 命令参数转义。
     * 录制文件由 sanitize 生成（引号已替换），但 scanAndRepairFlv 会扫描用户手动放进
     * 录制目录的文件、repairFile 也接受任意录制目录内路径 —— 文件名合法地可以含双引号，
     * 不转义会让 -i 的引号提前闭合，命令语义被破坏（报 Unrecognized option）。
     */
    fun quote(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    fun buildCommand(input: String, mode: String, output: String): String = when (mode) {
        "repair" -> "-y -err_detect ignore_err -i ${quote(input)} -c copy -movflags +faststart ${quote(output)}"
        "transcode" -> "-y -err_detect ignore_err -i ${quote(input)} -c:v mpeg4 -q:v 3 -c:a aac -movflags +faststart ${quote(output)}"
        else -> "-y -err_detect ignore_err -i ${quote(input)} -c copy -movflags +faststart ${quote(output)}"
    }

    /** 从 ffmpeg 全量输出里提取真正的报错（跳过版本/配置横幅），取最后的错误行，失败时兜底取末尾 */
    fun errorOf(log: String): String {
        val lines = log.lines().filter { it.isNotBlank() }
        val errLines = lines.filter { it.contains("rror") || it.contains("Invalid") || it.contains("failed") || it.contains("not found") || it.contains("Unknown") }
        val picked = if (errLines.isNotEmpty()) errLines else lines.takeLast(6)
        return picked.joinToString("\n").takeLast(500)
    }

    /** 输出路径：input 去扩展名 + 模式后缀 */
    fun outputFor(input: String, mode: String): String {
        val base = input.removeSuffix(".flv").removeSuffix(".mp4")
        return when (mode) {
            "repair" -> base + "_repaired.mp4"
            "transcode" -> base + "_transcoded.mp4"
            else -> base + ".mp4"
        }
    }

    /**
     * 校验 FLV 是否**可正常解码**(播放性)。录制中断/截断/流损坏的文件 ffmpeg 会在
     * `-v error` 输出里报错(illegal/Invalid/Error at MB 等)。注意 ffmpeg 对部分解码错误
     * 仍返回退出码 0,所以不能只看 rc,必须以输出里的错误行为准。
     */
    fun isPlayable(path: String): Boolean {
        val f = File(path)
        if (!f.exists() || f.length() < 13) return false
        return try {
            val session = com.arthenica.ffmpegkit.FFmpegKit.execute("-v error -i ${quote(path)} -map 0 -f null -")
            val log = session.allLogsAsString ?: ""
            session.returnCode.value == 0 &&
                !(log.contains("rror") || log.contains("Invalid") || log.contains("illegal") || log.contains("Error at"))
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 异步可取消修复（任务系统用）：结果经 onDone(output, error) 回调（任意线程）
     */
    fun repairAsync(input: String, mode: String, taskId: Long, onDone: (String?, String) -> Unit) {
        val output = outputFor(input, mode)
        val target = File(output)
        if (!File(input).exists()) { onDone(null, "文件不存在"); return }
        // 目标已存在则跳过（幂等）。长度下限 64KB：进程被杀留下的半截文件
        // 通常只有几 KB~几十 KB，直接判"完成"会让坏文件永久留存且无法重跑
        if (target.exists() && target.length() > 64 * 1024) { onDone(output, ""); return }
        // 与同步 repair 共用同一去重集合：三个提交源（启动补转/UI/批量扫描）可能对同一文件重复入队，
        // worker 串行执行但 repairAsync 不阻塞，不去重会让两个 FFmpeg 用 -y 并发写同一个 mp4。
        if (!active.add(output)) {
            Logger.i("Repair", "[$mode] 该文件正在处理中，跳过 (任务#$taskId): $output")
            onDone(null, "该文件正在修复中")
            return
        }
        Logger.i("Repair", "开始[$mode] (任务#$taskId): $input")
        val cmd = buildCommand(input, mode, output)
        val sessionKey = "$taskId:$mode"
        val gen = (sessionGen[sessionKey] ?: 0L) + 1
        sessionGen[sessionKey] = gen
        val session = FFmpegKit.executeAsync(cmd, { s ->
            // 过期会话（同 taskId:mode 已被新一次提交取代）：不动 active/activeSessions，
            // 也不触发 onDone —— 否则会把新任务标成失败/完成，甚至删掉新任务的产物
            if (sessionGen[sessionKey] != gen) {
                Logger.w("Repair", "[$mode] 忽略过期会话回调 (任务#$taskId)")
                return@executeAsync
            }
            sessionGen.remove(sessionKey)
            activeSessions.remove(sessionKey)
            active.remove(output)
            val rc = s?.returnCode?.value ?: -1
            if (rc == 0 && target.exists() && target.length() > 0) {
                Logger.i("Repair", "[$mode] 完成 (任务#$taskId): $output")
                onDone(output, "")
            } else {
                val log = s?.allLogsAsString ?: ""
                val err = errorOf(log).ifBlank { "FFmpeg 返回 $rc" }
                Logger.w("Repair", "[$mode] 失败 rc=$rc (任务#$taskId): $err")
                try { target.delete() } catch (_: Exception) {}
                onDone(null, err)
            }
        })
        // executeAsync 在命令解析失败等场景返回 null，此时回调永不触发：
        // 直接放行会让 worker 的 while(state=="running") 永久空转、整条修复队列停摆。
        if (session == null) {
            sessionGen.remove(sessionKey)
            active.remove(output)
            Logger.w("Repair", "[$mode] FFmpeg 会话创建失败 (任务#$taskId)")
            onDone(null, "FFmpeg 会话创建失败")
            return
        }
        activeSessions[sessionKey] = session
    }

    /** 取消指定任务（进行中）。会话键为 "taskId:mode"，一个任务可能先后有 repair/transcode 两个会话。 */
    fun cancelAsync(taskId: Long) {
        val keys = activeSessions.keys.filter { it.startsWith("$taskId:") }
        keys.forEach { k -> activeSessions.remove(k)?.cancel() }
    }

    /**
     * 修复/转码文件，成功返回输出路径，失败返回 null
     * @param mode remux / repair / transcode
     */
    fun repair(input: String, mode: String = "remux"): String? {
        val f = File(input)
        if (!f.exists()) return null
        val base = input.removeSuffix(".flv").removeSuffix(".mp4")
        val output = when (mode) {
            "repair" -> base + "_repaired.mp4"
            "transcode" -> base + "_transcoded.mp4"
            else -> base + ".mp4"
        }
        // 目标已存在则跳过（幂等）
        val target = File(output)
        if (target.exists() && target.length() > 0) return output
        if (!active.add(output)) {
            Logger.i("Repair", "[$mode] 该文件正在处理中，跳过: $output")
            return null
        }
        try {
            Logger.i("Repair", "开始[$mode]: $input")
            val cmd = buildCommand(input, mode, output)
            val session = FFmpegKit.execute(cmd)
            val returnCode = session?.returnCode?.value ?: -1
            if (returnCode == 0 && target.exists() && target.length() > 0) {
                Logger.i("Repair", "[$mode] 完成: $output")
                listener?.invoke(0, output, true, "完成")
                return output
            } else {
                val log = session?.allLogsAsString ?: ""
                val err = errorOf(log).ifBlank { "FFmpeg 返回 $returnCode" }
                Logger.w("Repair", "[$mode] 失败 rc=$returnCode: $err")
                lastError = err
                try { target.delete() } catch (_: Exception) {}
                listener?.invoke(0, input, false, err.take(120))
                return null
            }
        } catch (e: Exception) {
            Logger.w("Repair", "[$mode] 异常: ${e.message}")
            lastError = e.message ?: "未知异常"
            return null
        } finally {
            active.remove(output)
        }
    }
}
