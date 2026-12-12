package com.wallpaperswitcher.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * WebDAV / HTTP 网盘条目的**本地小图缓存**。
 *
 * 为什么需要它（真机实测数据，不是猜的）：
 *  - 网盘（PikPak）**没有缩略图接口**，Coil 的 `.size(px)` 只影响解码尺寸，不影响
 *    下载量 —— 一张 AI 绘画原图 3.6~9.6 MB，一屏 6~8 张就是 20~50 MB；
 *  - 网盘总吞吐被压在 2~3 MB/s，单条连接 0.4~1.3 MB/s，所以"一屏十几秒"是算法
 *    决定的，加并发救不了（并发调高只会更早撞上断流）；
 *  - Coil 自己的磁盘缓存存的是**原图字节**（实测 88 条就 241 MB），很快被 LRU
 *    挤掉，而且每次命中还要重新解码一张 4K 图。
 *
 * 所以这里改成：下载一次 → 缩成 512px JPEG（约 50 KB）单独落盘 → 之后进同一目录
 * 纯本地读盘，秒出。缓存 2000 条也只占约 100 MB，比原图缓存省一个数量级。
 *
 * 第二个问题是**断流**：网盘网关不会返回 429，而是传到一半直接断开
 * （`ProtocolException: unexpected end of stream`，日志里几 MB 的图一半都断过）。
 * Coil 遇到这种情况会丢掉已下的字节、从头重来；这里改成**分段续传**：已写进
 * `.part` 的字节保留，下一轮带 `Range: bytes=<已下>-` 接着要，断一次只补剩下的。
 *
 * 约束（与 [SmbThumbs] 保持一致）：
 *  - 同一个条目并发只下一次（按 key 上锁）；
 *  - 源文件超过 [MAX_SOURCE_BYTES] 不做缩略图；
 *  - 缓存有上限，超出按最久未用删除。
 */
internal object OnlineThumbs {

    private const val TAG = "OnlineThumbs"

    /** 网格缩略图的最长边（2 列网格 640dp 上限，512 足够清晰）。 */
    private const val TARGET_PX = 512

    private const val JPEG_QUALITY = 82

    /** 超过这个大小的源文件不生成缩略图（显示占位图标，别为了一格拉 30MB）。 */
    private const val MAX_SOURCE_BYTES = 24L * 1024 * 1024

    private const val MAX_FILES = 2000
    private const val MAX_BYTES = 256L * 1024 * 1024

    /** 断流后最多续传几轮。 */
    private const val MAX_RESUME = 6

    private const val DISK_DIR = "online-img-thumbs"
    private const val PART_DIR = "online-img-parts"

    /** 每个条目的下载锁（快速滚动会对同一格发起多次请求）。 */
    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * 缩略图下载专用客户端：沿用 [OnlineImageHttp] 的连接池与并发上限（同 host 3），
     * 但**去掉总时长上限**——一张 6 MB 的图在 0.4 MB/s 的链路上要 15 秒，被 60 秒的
     * callTimeout 掐断就会白白重来；读超时 25 秒兜底，长时间没有字节才算失败。
     */
    private val client by lazy {
        OnlineImageHttp.client.newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    fun cacheDir(context: Context): File = File(context.cacheDir, DISK_DIR)

    private fun partDir(context: Context): File = File(context.cacheDir, PART_DIR)

    /** 缓存文件名（源 + 路径的唯一键）。 */
    fun cacheKey(sourceId: Long, path: String): String = Hashes.sha1Hex("$sourceId|$path")

    /**
     * 只查已经落盘的 512px 小图（**不联网**）。
     *
     * 查看器点开时先拿它上屏：网格里看过的图几乎都能命中，用户立刻看到一张
     * 模糊的大图，而不是黑屏等 3~9 MB 原图下来。
     */
    fun peek(context: Context, sourceId: Long, entry: OnlineBrowser.Entry): File? {
        if (entry.isDir || entry.path.isEmpty()) return null
        val file = File(cacheDir(context), "${cacheKey(sourceId, entry.path)}.jpg")
        return if (file.isFile && file.length() > 0L) file else null
    }

    /**
     * 取（必要时生成）[entry] 的缩略图文件。
     *
     * @return 本地 JPEG；视频、压缩包内条目、超大文件或失败时返回 null（界面显示占位）
     */
    suspend fun load(
        context: Context,
        sourceId: Long,
        entry: OnlineBrowser.Entry,
        headers: Map<String, String>,
        maxPx: Int = TARGET_PX,
        quality: Int = JPEG_QUALITY,
    ): File? = withContext(Dispatchers.IO) {
        val url = entry.url ?: return@withContext null
        if (entry.isDir) return@withContext null
        if (entry.mediaType == MediaTypes.VIDEO) return@withContext null
        if (entry.mediaType == MediaTypes.ARCHIVE) return@withContext null
        if (entry.archivePath.isNotEmpty()) return@withContext null
        if (!url.startsWith("http://") && !url.startsWith("https://")) return@withContext null
        // PROPFIND 已经告诉我们大小：超大文件连请求都不发。
        if (entry.size > MAX_SOURCE_BYTES) return@withContext null

        val dir = cacheDir(context)
        val key = cacheKey(sourceId, entry.path)
        val name = if (maxPx == TARGET_PX) key else "$key-$maxPx"
        val target = File(dir, "$name.jpg")
        if (target.isFile && target.length() > 0L) {
            // 命中：更新访问时间，供 LRU 淘汰用。
            target.setLastModified(System.currentTimeMillis())
            return@withContext target
        }

        val mutex = locks.getOrPut(key) { Mutex() }
        try {
            mutex.withLock {
                if (target.isFile && target.length() > 0L) return@withLock target
                if (!dir.isDirectory && !dir.mkdirs()) return@withLock null
                // part 文件名必须带上 maxPx 后缀：512 网格缩略图和 2048 查看器大图
                // 会同时下同一个条目，共用 "$key.part" 会写坏文件。
                val part = File(partDir(context).also { if (!it.isDirectory) it.mkdirs() }, "$name.part")
                try {
                    if (!download(url, headers, part)) return@withLock null
                    val bitmap = decodeSampled(part, maxPx) ?: return@withLock null
                    try {
                        target.outputStream().use { out ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                    prune(dir)
                    part.delete()
                    target
                } catch (t: Throwable) {
                    // 单个缩略图失败不该影响浏览：记一行，界面显示占位。
                    AppLog.d(TAG, "thumb failed for ${entry.displayName}: ${t.javaClass.simpleName}")
                    null
                }
            }
        } finally {
            locks.remove(key, mutex)
        }
    }

    /**
     * 断点续传下载到 [part]。
     *
     * 一轮 = 一次 GET（可能带 Range）。正常读完就结束；中途断流时已写进 [part]
     * 的字节**保留**，下一轮从断点继续，最多 [MAX_RESUME] 轮。
     *
     * @return true 表示本地文件已经完整
     */
    private fun download(url: String, headers: Map<String, String>, part: File): Boolean {
        var total = -1L
        for (round in 0..MAX_RESUME) {
            val have = if (part.isFile) part.length() else 0L
            if (total > 0 && have >= total) return true
            val builder = Request.Builder().url(url).get()
            headers.forEach { (k, v) ->
                try {
                    builder.addHeader(k, v)
                } catch (_: Throwable) {
                }
            }
            if (have > 0L) builder.addHeader("Range", "bytes=$have-")
            try {
                client.newCall(builder.build()).execute().use { resp ->
                    val code = resp.code
                    // 416 = 服务端认为起点已超出文件末尾：有内容就当它下完了。
                    if (code == 416) return have > 0L
                    if (code !in 200..299) {
                        AppLog.d(TAG, "thumb http $code for ${url.substringAfterLast('/')}")
                        return false
                    }
                    val body = resp.body ?: return false
                    val contentRange = resp.header("Content-Range")
                    total = when {
                        code == 206 && contentRange != null ->
                            contentRange.substringAfterLast('/', "").toLongOrNull() ?: -1L
                        else -> body.contentLength().takeIf { it > 0L } ?: -1L
                    }
                    if (total > MAX_SOURCE_BYTES) {
                        part.delete()
                        return false
                    }
                    // 服务端忽略 Range（回 200 全量）时要从头写，否则会拼出坏文件。
                    val append = code == 206 && have > 0L
                    FileOutputStream(part, append).use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                if (out.channel.size() > MAX_SOURCE_BYTES) {
                                    part.delete()
                                    return false
                                }
                            }
                        }
                        out.flush()
                    }
                }
                // 这一轮读到流自然结束：要么本来就完整，要么服务端给了全部。
                val size = part.length()
                if (total < 0L || size >= total) return true
            } catch (e: IOException) {
                // 断流/超时：已经写进去的字节保留，下一轮 Range 续上。
                AppLog.d(
                    TAG,
                    "thumb stream cut at ${part.length()}${if (total > 0) "/$total" else ""} " +
                        "(${e.javaClass.simpleName}), round ${round + 1}",
                )
                if (round == MAX_RESUME) return false
            }
        }
        return false
    }

    /** 边界 + 采样率解码：先只读尺寸，再按目标边长挑 inSampleSize。 */
    private fun decodeSampled(file: File, targetPx: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetPx &&
                bounds.outHeight / (sample * 2) >= targetPx
            ) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (t: Throwable) {
            AppLog.d(TAG, "decode failed: ${t.javaClass.simpleName}")
            null
        }
    }

    /** 按上限淘汰最久未用的缩略图（策略与 SMB 那套共用，避免两处算出不同结果）。 */
    private fun prune(dir: File) {
        val files = try {
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") }.orEmpty()
        } catch (_: Throwable) {
            return
        }
        if (files.isEmpty()) return
        val oldestFirst = files.sortedBy { it.lastModified() }
        val drop = SmbThumbs.excessCount(oldestFirst.map { it.length() }, MAX_FILES, MAX_BYTES)
        if (drop <= 0) return
        oldestFirst.take(drop).forEach { runCatching { it.delete() } }
    }
}
