package com.wallpaperswitcher.engine

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [RemoteZip]：远程压缩包只读中央目录 + 按需取单个条目。
 *
 * 这里用本地 zip 当"远程文件"（[FileRangeSource]），这样解析逻辑（EOCD 扫描、
 * 中央目录、stored/deflate、注释、坏包）都能在 JVM 上验证，不依赖网络。
 */
class RemoteZipTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildZip(
        name: String,
        entries: List<Triple<String, ByteArray, Boolean>>, // 名字 / 内容 / 是否 stored
        comment: String? = null,
    ): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            comment?.let { zip.setComment(it) }
            for ((entryName, bytes, stored) in entries) {
                val entry = ZipEntry(entryName)
                entry.method = if (stored) ZipEntry.STORED else ZipEntry.DEFLATED
                if (stored) {
                    entry.size = bytes.size.toLong()
                    entry.compressedSize = bytes.size.toLong()
                    entry.crc = crc32(bytes)
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun crc32(bytes: ByteArray): Long {
        val crc = java.util.zip.CRC32()
        crc.update(bytes)
        return crc.value
    }

    @Test
    fun `lists media entries and reads them back`() {
        val photo = ByteArray(4000) { (it % 251).toByte() }   // 有重复，deflate 才有效
        val video = ByteArray(1500) { (it % 97).toByte() }
        val zip = buildZip(
            "album.zip",
            listOf(
                Triple("folder/001.jpg", photo, false),
                Triple("folder/002.mp4", video, true),
                Triple("__MACOSX/._001.jpg", ByteArray(10), false),
                Triple("notes.txt", "hello".toByteArray(), false),
            ),
        )
        FileRangeSource(zip).use { src ->
            val entries = RemoteZip.entries(src)
            assertEquals(4, entries.size)
            val jpg = entries.first { it.leaf == "001.jpg" }
            assertEquals("folder/001.jpg", jpg.path)
            assertEquals(photo.size.toLong(), jpg.size)
            assertTrue(RemoteZip.read(src, jpg).contentEquals(photo))

            // stored 条目（method = 0）也要能读
            val mp4 = entries.first { it.leaf == "002.mp4" }
            assertEquals(0, mp4.method)
            assertTrue(RemoteZip.read(src, mp4).contentEquals(video))
        }
    }

    @Test
    fun `zip comment does not hide the end of central directory`() {
        // EOCD 的注释里塞一个假的 EOCD 签名：解析必须找最后那个合法的。
        val fake = ByteArray(22) { 0 }
        fake[0] = 0x50; fake[1] = 0x4b; fake[2] = 0x05; fake[3] = 0x06
        val comment = String(fake.map { (it.toInt() and 0xFF).toChar() }.toCharArray()) + "tail"
        val zip = buildZip(
            "commented.zip",
            listOf(Triple("a.jpg", ByteArray(64) { 7 }, false)),
            comment = comment,
        )
        FileRangeSource(zip).use { src ->
            val entries = RemoteZip.entries(src)
            assertEquals(1, entries.size)
            assertEquals("a.jpg", entries.first().name)
        }
    }

    @Test
    fun `non zip file is rejected`() {
        val file = File(tmp.root, "plain.bin")
        file.writeBytes(ByteArray(4096) { 0x41 })
        FileRangeSource(file).use { src ->
            var failed = false
            try {
                RemoteZip.entries(src)
            } catch (_: ZipFormatException) {
                failed = true
            }
            assertTrue("expected ZipFormatException", failed)
        }
    }

    @Test
    fun `oversized entry is refused instead of allocating it`() {
        val zip = buildZip(
            "big.zip",
            listOf(Triple("huge.jpg", ByteArray(2048) { 1 }, false)),
        )
        FileRangeSource(zip).use { src ->
            val entry = RemoteZip.entries(src).first()
            var failed = false
            try {
                RemoteZip.read(src, entry, maxBytes = 1024)
            } catch (_: ZipFormatException) {
                failed = true
            }
            assertTrue("expected ZipFormatException", failed)
        }
    }

    @Test
    fun `reads still work when the range source returns short reads`() {
        val bytes = ByteArray(9000) { (it % 251).toByte() }
        val zip = buildZip("short.zip", listOf(Triple("p.jpg", bytes, false)))
        val strict = FileRangeSource(zip)
        // 模拟"单次 Range 被服务端截断"：每次最多返回 1000 字节。
        val choppy = object : ByteRangeSource {
            override val length: Long get() = strict.length
            override fun readAt(offset: Long, count: Int): ByteArray =
                strict.readAt(offset, minOf(count, 1000))
            override fun close() = strict.close()
        }
        choppy.use { src ->
            val entry = RemoteZip.entries(src).first()
            assertNotNull(entry)
            assertTrue(RemoteZip.read(src, entry).contentEquals(bytes))
        }
    }

    private inline fun <T : ByteRangeSource> T.use(block: (T) -> Unit) {
        try {
            block(this)
        } finally {
            close()
        }
    }
}
