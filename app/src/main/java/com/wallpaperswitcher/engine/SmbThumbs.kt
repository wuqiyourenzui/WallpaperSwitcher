package com.wallpaperswitcher.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.wallpaperswitcher.data.OnlineSource
import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * SMB 条目的缩略图。
 *
 * Coil 不认识 `smb://`，所以这里把远端文件**按需**拉下来、缩成一张小 JPEG 放进
 * 缓存目录，再把本地文件交给 Compose 显示 —— 网格滚动时不会每次都连 NAS，
 * 第二次进目录是纯本地读盘。
 *
 * 几条硬约束（都来自真机经验）：
 *  - **只解 512px**：原图动辄 3000×4000，全尺寸解码是网格卡顿的主因；
 *  - **限制源文件体积**（[MAX_SOURCE_BYTES]）：为了一个 512px 的格子去拉 30MB
 *    的图不合理，超限直接显示占位；
 *  - **同一个条目并发只下一次**（按 key 上锁）：快速滚动会同时触发同一格
 *    好几次请求；
 *  - **有上限的 LRU**：缓存不是仓库，超出 [MAX_FILES]/[MAX_BYTES] 按最久未用删。
 */
internal object SmbThumbs {

    private const val TAG = "SmbThumbs"

    /** 缩略图最长边（3 列网格在 1200px 屏上约 380dp，512 足够清晰）。 */
    private const val TARGET_PX = 512

    private const val JPEG_QUALITY = 82

    /** 超过这个大小的源文件不做缩略图（直接显示占位图标）。 */
    private const val MAX_SOURCE_BYTES = 16L * 1024 * 1024

    /** 查看器大图的最长边。 */
    private const val FULL_TARGET_PX = 2048
    private const val FULL_JPEG_QUALITY = 90
    private const val MAX_FULL_SOURCE_BYTES = 64L * 1024 * 1024
    private const val FULL_SUFFIX = "-full"

    private const val MAX_FILES = 400
    private const val MAX_BYTES = 160L * 1024 * 1024

    /** 每个条目的下载锁（同一张图并发请求只下一次）。 */
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun cacheDir(context: Context): File = File(context.cacheDir, "smb-thumbs")

    /** 缓存文件名（源 + 路径的唯一键）。 */
    fun cacheKey(sourceId: Long, path: String): String =
        Hashes.sha1Hex("$sourceId|$path")

    /**
     * 取（必要时生成）[entry] 的缩略图文件。
     *
     * @return 本地 JPEG；视频、超大文件、非 SMB 地址或失败时返回 null（界面显示占位）
     */
    suspend fun load(
        context: Context,
        sourceId: Long,
        source: OnlineSource,
        password: String,
        entry: OnlineBrowser.Entry,
        /** 目标最长边（网格缩略图 512，查看器大图 2048）。 */
        maxPx: Int = TARGET_PX,
        quality: Int = JPEG_QUALITY,
        maxSourceBytes: Long = MAX_SOURCE_BYTES,
        /** 缓存文件名后缀，用来区分"网格缩略图"和"查看器大图"。 */
        nameSuffix: String = "",
    ): File? = withContext(Dispatchers.IO) {
        val url = entry.url ?: return@withContext null
        if (!SmbClient.isSmb(url)) return@withContext null
        // 视频不走这里（首帧要走 Range/解码，见 OnlineVideoThumbs；SMB 视频暂不生成）
        if (entry.mediaType == MediaTypes.VIDEO) return@withContext null

        val dir = cacheDir(context)
        val key = cacheKey(sourceId, entry.path)
        val target = File(dir, "$key$nameSuffix.jpg")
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
                val temp = File(dir, "$key.part")
                try {
                    SmbClient.download(
                        url = url,
                        user = source.username,
                        password = password,
                        sink = temp,
                        maxBytes = maxSourceBytes,
                    )
                    val bitmap = decodeSampled(temp, maxPx) ?: return@withLock null
                    try {
                        target.outputStream().use { out ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                    prune(dir)
                    target
                } catch (t: Throwable) {
                    // 单个缩略图失败不该影响浏览：记一行，界面显示占位。
                    AppLog.d(
                        TAG,
                        "thumb failed for ${entry.displayName}: ${t.javaClass.simpleName}",
                    )
                    null
                } finally {
                    if (temp.exists()) temp.delete()
                }
            }
        } finally {
            locks.remove(key, mutex)
        }
    }

    /**
     * 查看器用的**大图**：2048px / JPEG 90。
     *
     * 网格缩略图（512px）放大到全屏会糊，所以查看器单独缓存一份；源文件上限也
     * 放宽到 64MB（一张 4000×3000 的原图压缩后也就几 MB，但手机拍的 48MP 可能超）。
     */
    suspend fun loadFull(
        context: Context,
        sourceId: Long,
        source: OnlineSource,
        password: String,
        entry: OnlineBrowser.Entry,
    ): File? = load(
        context = context,
        sourceId = sourceId,
        source = source,
        password = password,
        entry = entry,
        maxPx = FULL_TARGET_PX,
        quality = FULL_JPEG_QUALITY,
        maxSourceBytes = MAX_FULL_SOURCE_BYTES,
        nameSuffix = FULL_SUFFIX,
    )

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

    /**
     * 纯策略：给定按「最久未用在前」排好的尺寸列表，算出要删几个文件。
     *
     * 抽出来是为了能单测 —— 淘汰算错会把正在看的缩略图删掉（屏幕上闪一下占位）。
     */
    fun excessCount(sizesOldestFirst: List<Long>, maxFiles: Int, maxBytes: Long): Int {
        if (sizesOldestFirst.isEmpty()) return 0
        var count = sizesOldestFirst.size
        var bytes = sizesOldestFirst.sum()
        var drop = 0
        while ((count > maxFiles || bytes > maxBytes) && drop < sizesOldestFirst.size) {
            bytes -= sizesOldestFirst[drop]
            count--
            drop++
        }
        return drop
    }

    /** 给 [SmbVideoThumbs] 复用：同一个目录、同一套上限。 */
    fun pruneCacheDir(dir: File) = prune(dir)

    /** 按上限淘汰最久未用的缩略图。 */
    private fun prune(dir: File) {
        val files = try {
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") }.orEmpty()
        } catch (_: Throwable) {
            return
        }
        if (files.isEmpty()) return
        val oldestFirst = files.sortedBy { it.lastModified() }
        val drop = excessCount(oldestFirst.map { it.length() }, MAX_FILES, MAX_BYTES)
        if (drop <= 0) return
        oldestFirst.take(drop).forEach { runCatching { it.delete() } }
    }
}
