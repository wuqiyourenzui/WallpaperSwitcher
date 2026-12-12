package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「.」/「..」条目的过滤契约。
 *
 * 背景：有的 WebDAV / SMB 服务端会把"当前目录自己"和"上级目录"也当成条目返回，
 * 浏览页于是多出一个叫 `.` 的文件夹（点进去还是同一层）。过滤放在
 * [OnlineBrowser.list] 这个唯一出口上，所以这里同时钉住纯函数与磁盘缓存的解码。
 */
class DotEntryFilterTest {

    private fun entry(name: String, isDir: Boolean = true) = OnlineBrowser.Entry(
        name = name,
        displayName = name,
        path = "/" + name + if (isDir) "/" else "",
        isDir = isDir,
    )

    @Test
    fun `drops self and parent entries`() {
        val list = listOf(entry("."), entry(".."), entry("2024"), entry("a.jpg", isDir = false))
        val out = OnlineBrowser.dropDotEntries(list)
        assertEquals(listOf("2024", "a.jpg"), out.map { it.name })
    }

    @Test
    fun `leaves ordinary listings alone`() {
        val list = listOf(entry(".hidden"), entry("2024"), entry("..."))
        assertSame(list, OnlineBrowser.dropDotEntries(list))
    }

    @Test
    fun `matches only bare dot names`() {
        assertTrue(OnlineBrowser.isDotEntryName("."))
        assertTrue(OnlineBrowser.isDotEntryName(".."))
        assertFalse(OnlineBrowser.isDotEntryName("..."))
        assertFalse(OnlineBrowser.isDotEntryName(".thumbnails"))
        assertFalse(OnlineBrowser.isDotEntryName("a.b"))
    }

    @Test
    fun `old disk caches lose dot entries when decoded`() {
        val snapshot = OnlineBrowseCache.Snapshot(
            fetchedAtMs = 1L,
            entries = listOf(entry("."), entry(".."), entry("keep")),
        )
        val text = OnlineBrowseCodec.encode(mapOf("/" to snapshot))
        val back = OnlineBrowseCodec.decode(text)
        assertEquals(listOf("keep"), back["/"]?.entries?.map { it.name })
    }
}
