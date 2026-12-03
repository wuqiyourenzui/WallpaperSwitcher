package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目录列表磁盘缓存（[OnlineBrowseCodec]）的编解码契约。
 *
 * 这份文本会在**进程重启后**被重新读回来直接显示给用户，所以两件事必须钉住：
 *  - 字段里的制表符/换行/反斜杠/中文都不能破坏结构（文件名什么都有）；
 *  - 坏文件不能让浏览界面崩：版本不认 → 空；单行坏了 → 只丢那一行。
 */
class OnlineBrowseCodecTest {

    private fun entry(
        name: String,
        path: String = "/$name",
        isDir: Boolean = false,
        url: String? = null,
        mediaType: String = MediaTypes.IMAGE,
    ) = OnlineBrowser.Entry(
        name = name,
        displayName = name.replace("%20", " "),
        path = path,
        isDir = isDir,
        size = 1234L,
        modifiedMs = 1_700_000_000_000L,
        mediaType = mediaType,
        url = url,
    )

    @Test
    fun `round-trips ordinary listings`() {
        val snapshots = mapOf(
            "/" to OnlineBrowseCache.Snapshot(
                fetchedAtMs = 111L,
                entries = listOf(
                    entry("2026", path = "/2026/", isDir = true, url = null),
                    entry("a%20b.jpg", path = "/a%20b.jpg", url = "https://dav/x/a%20b.jpg"),
                ),
            ),
            "/2026/" to OnlineBrowseCache.Snapshot(
                fetchedAtMs = 222L,
                entries = listOf(entry("c.mp4", path = "/2026/c.mp4", mediaType = MediaTypes.VIDEO)),
            ),
        )
        val decoded = OnlineBrowseCodec.decode(OnlineBrowseCodec.encode(snapshots))
        assertEquals(snapshots.keys, decoded.keys)
        assertEquals(111L, decoded.getValue("/").fetchedAtMs)
        assertEquals(2, decoded.getValue("/").entries.size)
        assertEquals("/a%20b.jpg", decoded.getValue("/").entries[1].path)
        assertEquals("https://dav/x/a%20b.jpg", decoded.getValue("/").entries[1].url)
        assertNull(decoded.getValue("/").entries[0].url)
        assertTrue(decoded.getValue("/").entries[0].isDir)
        assertEquals("a b.jpg", decoded.getValue("/").entries[1].displayName)
        assertEquals(1234L, decoded.getValue("/").entries[1].size)
        assertEquals(1_700_000_000_000L, decoded.getValue("/").entries[1].modifiedMs)
        assertEquals(MediaTypes.VIDEO, decoded.getValue("/2026/").entries[0].mediaType)
    }

    @Test
    fun `keeps tabs newlines and backslashes inside names`() {
        val nasty = "a\tb\\c\nd\r e"
        val snapshots = mapOf(
            "/x/" to OnlineBrowseCache.Snapshot(
                fetchedAtMs = 1L,
                entries = listOf(entry(nasty, path = "/x/$nasty", isDir = true)),
            ),
        )
        val decoded = OnlineBrowseCodec.decode(OnlineBrowseCodec.encode(snapshots))
        val roundTripped = decoded.getValue("/x/").entries.single()
        assertEquals(nasty, roundTripped.name)
        assertEquals("/x/$nasty", roundTripped.path)
    }

    @Test
    fun `unknown version decodes to empty so the next visit just refetches`() {
        assertTrue(OnlineBrowseCodec.decode("V9\nD\t1\t/\n").isEmpty())
        assertTrue(OnlineBrowseCodec.decode("").isEmpty())
        assertTrue(OnlineBrowseCodec.decode("garbage").isEmpty())
    }

    @Test
    fun `a broken entry line is skipped without losing the rest`() {
        val encoded = OnlineBrowseCodec.encode(
            mapOf(
                "/" to OnlineBrowseCache.Snapshot(
                    fetchedAtMs = 5L,
                    entries = listOf(entry("good.jpg", path = "/good.jpg")),
                ),
            ),
        )
        // 在 "V1" 和 "D" 头之后插一行缺字段的坏条目（真坏行，不是坏名字）
        val lines = encoded.trimEnd('\n').split('\n').toMutableList()
        lines.add(2, "E\tonly-two-fields")
        val decoded = OnlineBrowseCodec.decode(lines.joinToString("\n"))
        val entries = decoded.getValue("/").entries
        assertEquals(1, entries.size)
        assertEquals("good.jpg", entries[0].name)
    }

    @Test
    fun `empty snapshot survives a round trip`() {
        val snapshots = mapOf("/empty/" to OnlineBrowseCache.Snapshot(fetchedAtMs = 9L, entries = emptyList()))
        val decoded = OnlineBrowseCodec.decode(OnlineBrowseCodec.encode(snapshots))
        val snapshot = decoded["/empty/"]
        assertNotNull(snapshot)
        assertEquals(9L, snapshot!!.fetchedAtMs)
        assertTrue(snapshot.entries.isEmpty())
    }
}
