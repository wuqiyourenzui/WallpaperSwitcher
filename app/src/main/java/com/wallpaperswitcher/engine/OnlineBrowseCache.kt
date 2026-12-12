package com.wallpaperswitcher.engine

import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.util.concurrent.Executors

/**
 * WebDAV／订阅「目录列表」的**磁盘**缓存。
 *
 * 为什么需要：网上邻居的每个目录都是一次 PROPFIND 往返（大目录能到几百毫秒到几秒，
 * 还会重试）。以前只有 [com.wallpaperswitcher.viewmodel.WallpaperViewModel] 里的
 * 内存缓存（TTL 60s），进程一退就全丢 —— 用户每次重新打开 App、重新进浏览器，
 * 都要把整棵目录树重新拉一遍，目录多的源要等很久。
 *
 * 现在的语义：
 *  - 内存 → 磁盘 → 网络，逐级回退；磁盘命中就**立刻**出图（不阻塞 UI），
 *    再由 ViewModel 在后台静默刷新（stale-while-revalidate）；
 *  - 每个源一个文件（`filesDir/online_browse/<sourceId>.browse`），
 *    写入先落 `.tmp` 再 rename，进程被杀不会留下半个文件；
 *  - 有上限：每个源最多 [MAX_DIRS_PER_SOURCE] 个目录 / [MAX_ENTRIES_PER_SOURCE] 条，
 *    超出时按「最久没更新」淘汰，缓存不会无限长胖；
 *  - 编解码放在 [OnlineBrowseCodec]（纯 Kotlin，可单测），这里只管文件与并发。
 *
 * 缓存只是**加速**：源被编辑（URL/账号变了）或用户手动刷新时由
 * [com.wallpaperswitcher.viewmodel.WallpaperViewModel.invalidateOnlineBrowseCache]
 * 清掉；内容陈旧也不会导致错误操作 —— 打开失败会照常报错，列表会随后台刷新更新。
 */
internal class OnlineBrowseCache(
    /** 缓存目录（ViewModel 传 `filesDir/online_browse`；单测传临时目录）。 */
    private val baseDir: File,
) {

    /** 一个目录的快照：[fetchedAtMs] 是它最后一次成功联网的时间。 */
    data class Snapshot(
        val fetchedAtMs: Long,
        val entries: List<OnlineBrowser.Entry>,
    )

    private val lock = Any()
    /** 已经装载过的源（整份源文件一次读进内存）。 */
    private val loaded = HashMap<Long, MutableMap<String, Snapshot>>()

    /**
     * 待落盘的源（写合并）。
     *
     * 一个源的缓存是一份文件：每次进目录如果都整份重写，1 万多条时要写几 MB。
     * 这里只登记"这个源脏了"，由一次任务把它们批量写掉 —— 连续快速进目录、
     * 或预热多个源时只会落盘一次。
     */
    private val pending = HashMap<Long, Map<String, Snapshot>>()
    private var flushScheduled = false

    /**
     * 写盘和读盘都走这一条线程：目录浏览是「一次一个目录」，串行写足够，
     * 也不会和界面抢主线程。
     */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OnlineBrowseCache").apply { isDaemon = true }
    }

    /** [sourceId] 的全部快照；第一次访问时从磁盘装载。 */
    fun snapshots(sourceId: Long): Map<String, Snapshot> = synchronized(lock) {
        ensureLoaded(sourceId)
        loaded[sourceId]?.toMap() ?: emptyMap()
    }

    fun get(sourceId: Long, path: String): Snapshot? = synchronized(lock) {
        ensureLoaded(sourceId)
        loaded[sourceId]?.get(path)
    }

    /**
     * 这个源**所有缓存目录**里的条目（内存命中即返回）。
     *
     * 全盘搜索拿它当"冷启动种子"：用户已经走过的那几层目录本来就在缓存里，
     * 搜索应该立刻能命中它们，而不是等索引把整个来源爬完。
     */
    fun allEntries(sourceId: Long): List<OnlineBrowser.Entry> = synchronized(lock) {
        ensureLoaded(sourceId)
        loaded[sourceId]?.values?.flatMap { it.entries }.orEmpty()
    }

    /** 记下一个目录的最新列表（内存立即生效，磁盘异步落盘、并做写合并）。 */
    fun put(sourceId: Long, path: String, snapshot: Snapshot) {
        synchronized(lock) {
            ensureLoaded(sourceId)
            val map = loaded.getOrPut(sourceId) { HashMap() }
            map[path] = snapshot
            prune(map)
            pending[sourceId] = map.toMap()
            if (!flushScheduled) {
                flushScheduled = true
                io.execute { drainPending() }
            }
        }
    }

    /** 把登记过的脏源批量写盘（见 [pending]）。 */
    private fun drainPending() {
        while (true) {
            val batch: Map<Long, Map<String, Snapshot>>
            synchronized(lock) {
                if (pending.isEmpty()) {
                    flushScheduled = false
                    return
                }
                batch = HashMap(pending)
                pending.clear()
            }
            batch.forEach { (id, snapshots) -> write(id, snapshots) }
        }
    }

    /** 编辑源 / 手动刷新：清掉一个源（或全部）的磁盘缓存。 */
    fun clear(sourceId: Long? = null) {
        val targets: List<Long>
        synchronized(lock) {
            if (sourceId == null) {
                targets = loaded.keys.toList() + listFiles().mapNotNull { it.nameWithoutExtension.toLongOrNull() }
                loaded.clear()
            } else {
                loaded.remove(sourceId)
                targets = listOf(sourceId)
            }
        }
        io.execute {
            targets.forEach { id ->
                runCatching {
                    File(baseDir, "$id.browse").delete()
                }
            }
        }
    }

    // ---------- 磁盘 ----------

    private fun listFiles(): List<File> =
        runCatching { baseDir.listFiles()?.filter { it.name.endsWith(".browse") }.orEmpty() }
            .getOrDefault(emptyList())

    private fun ensureLoaded(sourceId: Long) {
        if (loaded.containsKey(sourceId)) return
        val file = File(baseDir, "$sourceId.browse")
        val snapshots = runCatching {
            if (!file.isFile) return@runCatching HashMap<String, Snapshot>()
            OnlineBrowseCodec.decode(file.readText())
        }.onFailure {
            AppLog.w("OnlineBrowseCache", "load failed for source $sourceId: ${it.message}")
        }.getOrDefault(emptyMap()).toMutableMap()
        loaded[sourceId] = snapshots
    }

    private fun write(sourceId: Long, snapshots: Map<String, Snapshot>) {
        try {
            val dir = baseDir
            if (!dir.isDirectory && !dir.mkdirs()) return
            val text = OnlineBrowseCodec.encode(snapshots)
            val target = File(dir, "$sourceId.browse")
            val tmp = File(dir, "$sourceId.browse.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                // renameTo 在部分文件系统上失败（目标已存在）：退回复制。
                target.writeText(text)
                tmp.delete()
            }
        } catch (t: Throwable) {
            AppLog.w("OnlineBrowseCache", "write failed for source $sourceId: ${t.message}")
        }
    }

    private fun prune(map: MutableMap<String, Snapshot>) {
        if (map.size <= MAX_DIRS_PER_SOURCE) {
            var total = map.values.sumOf { it.entries.size }
            if (total <= MAX_ENTRIES_PER_SOURCE) return
            // 条目太多：从最久没更新的目录开始丢。
            val victims = map.entries.sortedBy { it.value.fetchedAtMs }
            for (victim in victims) {
                if (total <= MAX_ENTRIES_PER_SOURCE) break
                total -= victim.value.entries.size
                map.remove(victim.key)
            }
            return
        }
        val victims = map.entries.sortedBy { it.value.fetchedAtMs }
        val drop = map.size - MAX_DIRS_PER_SOURCE
        victims.take(drop).forEach { map.remove(it.key) }
    }

    private companion object {
        /** 每个源最多缓存多少个目录（按最久未更新淘汰）。 */
        const val MAX_DIRS_PER_SOURCE = 160

        /**
         * 每个源最多缓存多少条条目（大目录一次就上千条）。
         *
         * 12000 ≈ 3~4 个两千条的目录 + 大量小目录；落盘是整份重写，所以配合
         * 写合并（见 [pending]）才不会每次都写几 MB。
         */
        const val MAX_ENTRIES_PER_SOURCE = 12_000

        /** [OnlineBrowseCodec] 的文件头版本号。 */
        const val VERSION = 1
    }
}

/**
 * [OnlineBrowseCache] 的文本编解码：**纯 Kotlin**（不碰 org.json，所以能在
 * 普通 JVM 单测里跑）。
 *
 * 格式（制表符分隔，字段内的 `\`、`\t`、`\n`、`\r` 会被转义）：
 * ```
 * V1
 * D  <fetchedAtMs>  <path>
 * E  <name> <displayName> <path> <0|1> <size> <modifiedMs> <mediaType> <url|∅>
 * ...
 * ```
 * `∅` 用空串表示 url 为 null（url 为空串时写 `\0`… 这里直接用空字段表示 null，
 * 而 url 本身不会是空串，不会歧义）。
 *
 * 解码是**尽量不炸**：版本不认 / 行数不对 / 单行损坏时丢掉那一段（甚至整份返回空），
 * 宁可让下次重新联网，也不要让浏览界面崩掉。
 */
internal object OnlineBrowseCodec {

    private const val HEADER = "V1"

    /** 扁平列表用的假目录键（不会与真实路径撞：真实路径都以 "/" 开头）。 */
    private const val FLAT_KEY = "\\u0000flat"
    private const val TAG_DIR = "D"
    private const val TAG_ENTRY = "E"

    fun encode(snapshots: Map<String, OnlineBrowseCache.Snapshot>): String {
        val sb = StringBuilder(4096)
        sb.append(HEADER).append('\n')
        for ((path, snapshot) in snapshots) {
            sb.append(TAG_DIR).append('\t')
                .append(snapshot.fetchedAtMs).append('\t')
                .append(escape(path)).append('\n')
            for (entry in snapshot.entries) {
                sb.append(TAG_ENTRY).append('\t')
                    .append(escape(entry.name)).append('\t')
                    .append(escape(entry.displayName)).append('\t')
                    .append(escape(entry.path)).append('\t')
                    .append(if (entry.isDir) '1' else '0').append('\t')
                    .append(entry.size).append('\t')
                    .append(entry.modifiedMs).append('\t')
                    .append(escape(entry.mediaType)).append('\t')
                    .append(entry.url?.let { escape(it) } ?: "").append('\n')
            }
        }
        return sb.toString()
    }

    fun decode(text: String): Map<String, OnlineBrowseCache.Snapshot> {
        val lines = text.split('\n')
        if (lines.isEmpty() || lines[0].trim() != HEADER) return emptyMap()
        val out = LinkedHashMap<String, OnlineBrowseCache.Snapshot>()
        var path: String? = null
        var fetchedAt = 0L
        var entries = ArrayList<OnlineBrowser.Entry>()
        fun flush() {
            val p = path ?: return
            out[p] = OnlineBrowseCache.Snapshot(fetchedAt, entries)
        }
        for (idx in 1 until lines.size) {
            val line = lines[idx]
            if (line.isEmpty()) continue
            val parts = line.split('\t')
            when (parts[0]) {
                TAG_DIR -> {
                    if (parts.size < 3) continue
                    flush()
                    fetchedAt = parts[1].toLongOrNull() ?: 0L
                    path = unescape(parts[2])
                    entries = ArrayList()
                }
                TAG_ENTRY -> {
                    if (parts.size < 9) continue
                    val entry = try {
                        OnlineBrowser.Entry(
                            name = unescape(parts[1]),
                            displayName = unescape(parts[2]),
                            path = unescape(parts[3]),
                            isDir = parts[4] == "1",
                            size = parts[5].toLongOrNull() ?: 0L,
                            modifiedMs = parts[6].toLongOrNull() ?: 0L,
                            mediaType = unescape(parts[7]),
                            url = if (parts[8].isEmpty()) null else unescape(parts[8]),
                        )
                    } catch (_: Throwable) {
                        continue
                    }
                    // 历史缓存里可能存着 "." / ".."（旧版本没过滤）：读回时一并剔掉。
                    if (OnlineBrowser.isDotEntryName(entry.name) ||
                        OnlineBrowser.isDotEntryName(entry.displayName)
                    ) {
                        continue
                    }
                    entries.add(entry)
                }
                else -> continue
            }
        }
        flush()
        return out
    }

    /**
     * 扁平条目列表（全盘搜索索引用）。
     *
     * 复用目录缓存那套 TSV：一个假的"目录"就够表达"这份列表"，转义、坏行容错、
     * 版本头全都跟浏览缓存一致 —— 文件名里的制表符 / 换行 / 中文不用再处理一遍。
     */
    fun encodeFlat(entries: List<OnlineBrowser.Entry>): String =
        encode(mapOf(FLAT_KEY to OnlineBrowseCache.Snapshot(0L, entries)))

    fun decodeFlat(text: String): List<OnlineBrowser.Entry> =
        decode(text)[FLAT_KEY]?.entries.orEmpty()

    private fun escape(value: String): String {
        if (value.none { it == '\\' || it == '\t' || it == '\n' || it == '\r' }) return value
        val sb = StringBuilder(value.length + 8)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '\t' -> sb.append("\\t")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun unescape(value: String): String {
        if (value.indexOf('\\') < 0) return value
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (val next = value[i + 1]) {
                    '\\' -> sb.append('\\')
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    else -> sb.append(next)
                }
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }
}
