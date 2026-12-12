package com.wallpaperswitcher.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import com.wallpaperswitcher.data.OnlineSource
import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * SMB **视频**的网格缩略图（首帧）。
 *
 * 图片走 [SmbThumbs]（下载 + 采样解码），视频不行 —— 一个几百 MB 的 mp4 下载下来
 * 只为取首帧太亏。这里改成"按需随机读"：给 [MediaMetadataRetriever] 一个自定义
 * [MediaDataSource]（底层就是 [SmbRangeReader]），框架自己 seek 到
 * moov 和关键帧位置，只读它需要的那几十 KB。
 *
 * 约束：
 *  - 抓 1 秒处的同步帧（避开开头的黑场/呼吸）；
 *  - 输出 512px JPEG，和图片缩略图放在同一个目录（共用 LRU 淘汰），文件名 `-v` 后缀；
 *  - 同时最多解 2 个视频（retriever 吃 CPU 和句柄）；
 *  - 同一个条目并发只解一次。
 */
internal object SmbVideoThumbs {

    private const val TAG = "SmbVideoThumbs"

    private const val TARGET_PX = 512
    private const val JPEG_QUALITY = 82

    /** 抓帧位置：1 秒处。 */
    private const val FRAME_AT_US = 1_000_000L

    private val locks = ConcurrentHashMap<String, Mutex>()

    /** 并发上限：同时最多解 2 个视频。 */
    private val permits = Semaphore(2)

    fun cacheKey(sourceId: Long, path: String): String = SmbThumbs.cacheKey(sourceId, path) + "-v"

    /**
     * 取（必要时生成）[entry] 的首帧缩略图。
     *
     * @return 本地 JPEG；非 SMB、非视频或失败时返回 null（界面显示视频占位图标）
     */
    suspend fun load(
        context: Context,
        sourceId: Long,
        source: OnlineSource,
        password: String,
        entry: OnlineBrowser.Entry,
    ): File? = withContext(Dispatchers.IO) {
        val url = entry.url ?: return@withContext null
        if (!SmbClient.isSmb(url)) return@withContext null
        val dir = SmbThumbs.cacheDir(context)
        val key = cacheKey(sourceId, entry.path)
        val target = File(dir, "$key.jpg")
        if (target.isFile && target.length() > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return@withContext target
        }
        val mutex = locks.getOrPut(key) { Mutex() }
        try {
            mutex.withLock {
                if (target.isFile && target.length() > 0L) return@withLock target
                if (!dir.isDirectory && !dir.mkdirs()) return@withLock null
                permits.acquire()
                try {
                    val frame = extractFrame(url, source.username, password)
                        ?: return@withLock null
                    try {
                        target.outputStream().use { out ->
                            frame.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                        }
                    } finally {
                        frame.recycle()
                    }
                    // 和图片缩略图共用同一个 LRU（同一个目录）。
                    SmbThumbs.pruneCacheDir(dir)
                    target
                } catch (t: Throwable) {
                    AppLog.d(
                        TAG,
                        "video thumb failed for ${entry.displayName}: ${t.javaClass.simpleName}",
                    )
                    null
                } finally {
                    permits.release()
                }
            }
        } finally {
            locks.remove(key, mutex)
        }
    }

    /** 用 MediaMetadataRetriever + SMB 随机读抓一帧。 */
    private fun extractFrame(url: String, user: String, password: String): Bitmap? {
        val dataSource = SmbMediaDataSource(url, user, password)
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(dataSource)
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                // 27+：直接按目标尺寸解码，省一次大图分配。
                retriever.getScaledFrameAtTime(
                    FRAME_AT_US,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    TARGET_PX,
                    TARGET_PX,
                )
            } else {
                retriever.getFrameAtTime(FRAME_AT_US, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: retriever.frameAtTime
            raw?.let { scaleToTarget(it) }
        } catch (t: Throwable) {
            AppLog.d(TAG, "extract frame failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            runCatching { retriever.release() }
            dataSource.close()
        }
    }

    /** 兜底缩放下（27 以下的 getFrameAtTime 返回原尺寸）。 */
    private fun scaleToTarget(bitmap: Bitmap): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= TARGET_PX) return bitmap
        val ratio = TARGET_PX.toFloat() / longest
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    /**
     * 给 [MediaMetadataRetriever] 用的 SMB 数据源。
     *
     * retriever 会来回跳（先读文件头/索引，再跳到关键帧），所以每次 [readAt]
     * 位置变了就重新 seek；[SmbRangeReader] 负责句柄生命周期。
     */
    private class SmbMediaDataSource(
        private val url: String,
        private val user: String,
        private val password: String,
    ) : MediaDataSource() {

        private val reader = SmbRangeReader()
        private var openedAt = Long.MIN_VALUE
        private var size = -1L

        override fun getSize(): Long {
            if (size < 0L) {
                size = reader.open(url, 0L, -1L, user, password)
            }
            return size
        }

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (openedAt != position) {
                openedAt = position
                reader.open(url, position, -1L, user, password)
            }
            val read = reader.readInto(buffer, offset, size)
            // MediaDataSource 约定：0 = 文件尾。
            return if (read <= 0) -1 else read
        }

        @Synchronized
        override fun close() {
            openedAt = Long.MIN_VALUE
            reader.close()
        }
    }
}
