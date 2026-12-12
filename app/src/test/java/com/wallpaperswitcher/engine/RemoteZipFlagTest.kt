package com.wallpaperswitcher.engine

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 真机回归：`flags=9` 的包被当成"全部加密"整包丢弃。
 *
 * 日志证据（凹凸曼 波塞西 63p.zip）：64 个条目里 63 个 `flags=9`（bit0 加密 +
 * bit3 数据描述符），但我们按 bit0 就 `continue`，于是 media=0，界面显示
 * "没有可显示的图片或视频"。实际操作的数据是明文 deflate。
 *
 * 约定：**以能不能解出来为准**，而不是以标志位为准 —— 真加密时 inflate 会立刻失败。
 */
class RemoteZipFlagTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildZip(name: String, entries: List<Pair<String, ByteArray>>): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((entryName, bytes) in entries) {
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    /** 把每个本地文件头和中央目录记录的 bit0（加密）置位，模拟真机的 flags=9。 */
    private fun forceEncryptedFlag(file: File) {
        val b = file.readBytes()
        fun u32(at: Int): Long =
            ((b[at].toInt() and 0xFF).toLong()) or
                ((b[at + 1].toInt() and 0xFF).toLong() shl 8) or
                ((b[at + 2].toInt() and 0xFF).toLong() shl 16) or
                ((b[at + 3].toInt() and 0xFF).toLong() shl 24)
        var i = 0
        while (i + 4 <= b.size) {
            when (u32(i)) {
                0x04034b50L -> { b[i + 6] = (b[i + 6].toInt() or 0x01).toByte(); i += 4 }
                0x02014b50L -> { b[i + 8] = (b[i + 8].toInt() or 0x01).toByte(); i += 4 }
                else -> i++
            }
        }
        file.writeBytes(b)
    }

    @Test
    fun `interrupted range read fails instead of returning half the entry`() {
        // 真机 bug：一张 6MB 的图按 256KB 分块要发 25 次 Range，中途被限流返回空，
        // 旧代码 `break` 后把半截 deflate 数据交给 Inflater —— 失败后又被报成
        // "压缩包已加密"。短读必须显式失败，上层才能切整包下载。
        val payload = ByteArray(9000) { (it % 251).toByte() }
        val zip = buildZip("trunc.zip", listOf("p.jpg" to payload))
        val full = FileRangeSource(zip)
        val total = full.length
        var calls = 0
        val flaky = object : ByteRangeSource {
            override val length: Long get() = total
            override fun readAt(offset: Long, count: Int): ByteArray {
                calls++
                // 前 2 次（尾部+中央目录一次读完 / local header）正常，
                // 第 3 次（条目数据）开始模拟限流。
                if (calls >= 3) return ByteArray(0)
                return full.readAt(offset, count)
            }
            override fun close() = full.close()
        }
        var failed = false
        try {
            val entry = RemoteZip.entries(flaky).first { it.leaf == "p.jpg" }
            RemoteZip.read(flaky, entry)
        } catch (_: ZipFormatException) {
            failed = true
        }
        assertTrue("短读必须抛异常，不能返回半截数据", failed)
    }

    @Test
    fun `dot slash prefix is not treated as a hidden file`() {
        // "./" 是路径占位符：以前第一段是 "." 就被判成隐藏，整包条目全丢。
        assertFalse(ArchiveImport.isJunkEntry("./001.jpg"))
        assertFalse(ArchiveImport.isJunkEntry("./dir/001.jpg"))
        // 真正的隐藏文件仍然要被挡掉。
        assertTrue(ArchiveImport.isJunkEntry(".hidden/001.jpg"))
        assertTrue(ArchiveImport.isJunkEntry("__MACOSX/._001.jpg"))
    }
}

private inline fun <T : ByteRangeSource> T.use(block: (T) -> Unit) {
    try {
        block(this)
    } finally {
        close()
    }
}
