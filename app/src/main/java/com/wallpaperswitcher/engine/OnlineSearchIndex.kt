package com.wallpaperswitcher.engine

import java.io.File

/**
 * 全盘搜索索引的磁盘存储（每个来源一份）。
 *
 * 为什么要落盘：网盘目录爬一遍要几百次 PROPFIND，进程一退就白爬。存下来之后
 * 下次打开搜索框是**零等待**的（直接内存过滤），过期了再在后台重爬。
 *
 * 文件格式（纯文本，便于排查）：
 * ```
 * IDX1
 * <updatedAtMs>\t<complete 0|1>
 * V1                    ← 以下是 [OnlineBrowseCodec.encodeFlat] 的输出
 * E\t...
 * ```
 * 条目部分直接复用目录缓存那套转义 / 逐行容错规则（文件名里的制表符、换行、
 * 中文、percent 编码都已经在那里被处理过），坏行只丢那一行，不会让搜索崩掉。
 */
internal class OnlineSearchIndex(private val baseDir: File) {

    data class Snapshot(
        val entries: List<OnlineBrowser.Entry>,
        val updatedAtMs: Long,
        val complete: Boolean,
    )

    private fun fileOf(sourceId: Long) = File(baseDir, "$sourceId.index")

    /** 读一份索引；文件不存在 / 版本不认 / 读失败都返回 null（当作"没有索引"）。 */
    fun load(sourceId: Long): Snapshot? = try {
        val file = fileOf(sourceId)
        if (!file.isFile) {
            null
        } else {
            val text = file.readText()
            val lines = text.split('\n')
            if (lines.size < 3 || lines[0].trim() != HEADER) {
                null
            } else {
                val meta = lines[1].split('\t')
                val updatedAt = meta.getOrNull(0)?.toLongOrNull() ?: 0L
                val complete = meta.getOrNull(1) == "1"
                val entries = OnlineBrowseCodec.decodeFlat(lines.drop(2).joinToString("\n"))
                Snapshot(entries, updatedAt, complete)
            }
        }
    } catch (_: Throwable) {
        null
    }

    /** 写一份索引（先写临时文件再 rename，断电 / 被杀不会留下半个文件）。 */
    fun save(sourceId: Long, snapshot: Snapshot) {
        try {
            if (!baseDir.isDirectory && !baseDir.mkdirs()) return
            val text = buildString {
                append(HEADER).append('\n')
                append(snapshot.updatedAtMs).append('\t')
                append(if (snapshot.complete) '1' else '0').append('\n')
                append(OnlineBrowseCodec.encodeFlat(snapshot.entries))
            }
            val tmp = File(baseDir, "$sourceId.index.tmp")
            tmp.writeText(text)
            val target = fileOf(sourceId)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        } catch (_: Throwable) {
            // 索引只是加速手段：写不进去也不影响搜索（下次重新爬）。
        }
    }

    fun clear(sourceId: Long) {
        try {
            fileOf(sourceId).delete()
        } catch (_: Throwable) {
            // 忽略
        }
    }

    private companion object {
        const val HEADER = "IDX1"
    }
}
