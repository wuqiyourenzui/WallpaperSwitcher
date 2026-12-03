package com.wallpaperswitcher.engine

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import jcifs.smb.SmbFile
import jcifs.smb.SmbRandomAccessFile

/**
 * 「按偏移读一个 SMB 文件」的核心逻辑，**不依赖 media3 / android.net.Uri**。
 *
 * 单独抽出来有两个原因：
 *  1. media3 的 `DataSpec` 内部用 `android.net.Uri`，在 JVM 单测里是桩（not mocked），
 *     逻辑放这里就能对着真实 SMB 服务做端到端测试；
 *  2. ExoPlayer 的 Range 语义（position + length）和 SMB 的 `seek` 一一对应，
 *     这层只做映射，好验证也好复用。
 */
internal class SmbRangeReader {

    private var file: SmbRandomAccessFile? = null
    private var remaining = 0L
    private var position = 0L

    /** 打开并 seek 到 [position]；返回本次可读字节数（[length] < 0 表示读到文件尾）。 */
    fun open(url: String, position: Long, length: Long, user: String, password: String): Long {
        close()
        val context = SmbClient.cifsContext(user, password)
        val smbFile = SmbFile(url, context)
        val handle = SmbRandomAccessFile(smbFile, "r")
        val size = try {
            handle.length()
        } catch (t: Throwable) {
            runCatching { handle.close() }
            throw IOException("smb length failed", t)
        }
        val start = position.coerceIn(0L, size)
        try {
            handle.seek(start)
        } catch (t: Throwable) {
            runCatching { handle.close() }
            throw IOException("smb seek failed", t)
        }
        file = handle
        this.position = start
        remaining = if (length >= 0L) length.coerceAtMost(size - start) else size - start
        return remaining
    }

    /** 读一块；0 = 已到请求长度（或文件尾）。 */
    fun readInto(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return 0
        val handle = file ?: return 0
        val toRead = minOf(length.toLong(), remaining).toInt()
        val read = try {
            handle.read(buffer, offset, toRead)
        } catch (t: Throwable) {
            throw IOException("smb read failed", t)
        }
        if (read <= 0) return 0
        remaining -= read
        position += read
        return read
    }

    /** 当前读到的绝对偏移（诊断用）。 */
    fun position(): Long = position

    fun close() {
        val handle = file ?: return
        file = null
        remaining = 0L
        runCatching { handle.close() }
    }
}

/**
 * media3 的 SMB DataSource：ExoPlayer 直接按需读网盘文件，支持拖动进度（seek）。
 *
 * 为什么不用"先下载到临时文件"：几百 MB 的视频要等整段下完才能播，等于把在线播放
 * 退化成下载。这里用 jcifs 的 [SmbRandomAccessFile]（SMB2 支持随机读），
 * ExoPlayer 拿到 Range 就 seek 到那个偏移读——和 HTTP 的 Range 语义一一对应。
 */
// media3 的 DataSource/C.LENGTH_UNSET 都是 @UnstableApi：类上显式 opt-in，
// 否则 CI 的 lintDebug 会以 14 条 UnsafeOptInUsageError 直接 fail（本机 lint 也一样）。
@androidx.annotation.OptIn(UnstableApi::class)
internal class SmbDataSource(
    private val user: String,
    private val password: String,
) : DataSource {

    private val reader = SmbRangeReader()
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        val url = dataSpec.uri.toString()
        val length = if (dataSpec.length == C.LENGTH_UNSET.toLong()) -1L else dataSpec.length
        val available = reader.open(url, dataSpec.position, length, user, password)
        uri = dataSpec.uri
        return available
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = reader.readInto(buffer, offset, length)
        return if (read <= 0) C.RESULT_END_OF_INPUT else read
    }

    override fun getUri(): Uri? = uri

    /**
     * media3 要求实现；这里不统计传输事件（码率/进度由 ExoPlayer 自己汇总）。
     */
    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
        // no-op
    }

    override fun close() {
        uri = null
        reader.close()
    }
}

/** [SmbDataSource] 的工厂（ExoPlayer 每次 open 都要新建一个 DataSource）。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SmbDataSourceFactory(
    private val user: String,
    private val password: String,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = SmbDataSource(user, password)
}
