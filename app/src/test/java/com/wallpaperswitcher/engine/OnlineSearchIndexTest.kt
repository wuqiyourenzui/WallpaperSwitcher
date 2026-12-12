package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 全盘搜索索引的存储契约（[OnlineSearchIndex] + `OnlineBrowseCodec.encodeFlat`）。
 *
 * 这份文件决定了"搜索能不能秒开"：进程重启后要靠它把索引读回来，所以
 *  - 条目字段里的制表符 / 换行 / 中文 / percent 编码都不能破坏结构；
 *  - 文件坏了 / 版本不认 / 不存在，一律当作"没有索引"（返回 null），
 *    绝不能抛异常把浏览页拖崩。
 */
class OnlineSearchIndexTest {

    private fun entry(name: String, isDir: Boolean = false, path: String = "/$name") =
        OnlineBrowser.Entry(
            name = name,
            displayName = name.replace("%20", " "),
            path = path,
            isDir = isDir,
            size = if (isDir) 0L else 4096L,
            modifiedMs = 1_700_000_000_000L,
            mediaType = if (isDir) "" else MediaTypes.IMAGE,
            url = if (isDir) null else "https://dav.example/$name",
        )

    private fun tempIndex(): OnlineSearchIndex {
        val dir = Files.createTempDirectory("eta-index").toFile()
        dir.deleteOnExit()
        return OnlineSearchIndex(dir)
    }

    @Test
    fun `round-trips entries and metadata`() {
        val store = tempIndex()
        val snapshot = OnlineSearchIndex.Snapshot(
            entries = listOf(
                entry("旅行 合集.jpg", path = "/视频/旅行 合集.jpg"),
                entry("tab\there.jpg"),
                entry("line\nbreak.jpg"),
                entry("文件夹", isDir = true, path = "/文件夹/"),
            ),
            updatedAtMs = 1_700_000_123_000L,
            complete = true,
        )
        store.save(7L, snapshot)
        val back = store.load(7L)
        assertTrue(back != null)
        assertEquals(4, back!!.entries.size)
        assertEquals(1_700_000_123_000L, back.updatedAtMs)
        assertTrue(back.complete)
        assertEquals("tab\there.jpg", back.entries[1].name)
        assertEquals("line\nbreak.jpg", back.entries[2].name)
        assertEquals("/视频/旅行 合集.jpg", back.entries[0].path)
        assertTrue(back.entries[3].isDir)
    }

    @Test
    fun `missing file means no index`() {
        assertNull(tempIndex().load(404L))
    }

    @Test
    fun `corrupt or unknown versions are ignored`() {
        val store = tempIndex()
        val dir = Files.createTempDirectory("eta-index-bad").toFile()
        dir.deleteOnExit()
        File(dir, "9.index").writeText("GARBAGE\nwhatever")
        val bad = OnlineSearchIndex(dir)
        assertNull(bad.load(9L))
        assertNull(store.load(10L))
    }

    @Test
    fun `flat codec keeps every entry`() {
        val entries = listOf(entry("a.jpg"), entry("b/c.jpg", path = "/b/c.jpg"))
        val text = OnlineBrowseCodec.encodeFlat(entries)
        val back = OnlineBrowseCodec.decodeFlat(text)
        assertEquals(listOf("a.jpg", "b/c.jpg"), back.map { it.name })
        assertEquals("/b/c.jpg", back[1].path)
    }
}
