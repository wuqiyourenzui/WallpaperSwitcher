package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * SMB 来源的纯逻辑契约：地址规范化、子路径拼接、媒体类型判定。
 *
 * 这几条决定了"填进对话框的地址能不能用"和"列表里哪些条目算壁纸"，
 * 都是掉一次就整页空白/整目录不可见的地方，所以单独钉住。
 */
class SmbUrlTest {

    @Test
    fun `normalizes smb base urls`() {
        assertEquals(
            "smb://192.168.1.10/photos/",
            SmbClient.normalizeBase("smb://192.168.1.10/photos"),
        )
        // 已经带斜杠、带子目录：保持并补全尾部斜杠
        assertEquals(
            "smb://nas/media/2026/",
            SmbClient.normalizeBase("smb://nas/media/2026/"),
        )
        // 大小写不敏感
        assertEquals(
            "smb://nas/share/",
            SmbClient.normalizeBase("SMB://nas/share"),
        )
        // 前后空格
        assertEquals(
            "smb://nas/share/",
            SmbClient.normalizeBase("  smb://nas/share  "),
        )
    }

    @Test
    fun `rejects non-smb and incomplete urls`() {
        assertNull("http 不是 SMB", SmbClient.normalizeBase("https://nas.local/dav"))
        assertNull("缺共享名", SmbClient.normalizeBase("smb://nas"))
        assertNull("空串", SmbClient.normalizeBase(""))
    }

    @Test
    fun `child urls keep exactly one trailing slash`() {
        val base = SmbClient.normalizeBase("smb://nas/share")!!
        assertEquals("smb://nas/share/", SmbClient.childUrl(base, ""))
        assertEquals("smb://nas/share/", SmbClient.childUrl(base, "/"))
        assertEquals("smb://nas/share/2026/", SmbClient.childUrl(base, "2026"))
        assertEquals("smb://nas/share/2026/", SmbClient.childUrl(base, "/2026/"))
        assertEquals("smb://nas/share/a/b/", SmbClient.childUrl(base, "a/b"))
        // base 自带子目录时继续往下拼
        val nested = SmbClient.normalizeBase("smb://nas/share/a")!!
        assertEquals("smb://nas/share/a/b/", SmbClient.childUrl(nested, "b"))
    }

    @Test
    fun `media type comes from the extension`() {
        assertEquals(MediaTypes.IMAGE, SmbBrowser.mediaTypeOf("a.JPG", false))
        assertEquals(MediaTypes.IMAGE, SmbBrowser.mediaTypeOf("b.webp", false))
        assertEquals(MediaTypes.VIDEO, SmbBrowser.mediaTypeOf("c.mp4", false))
        assertEquals(MediaTypes.VIDEO, SmbBrowser.mediaTypeOf("d.MKV", false))
        assertEquals(MediaTypes.GIF, SmbBrowser.mediaTypeOf("e.gif", false))
        // 非媒体 / 目录 → 空串（浏览页据此区分"可下载的媒体"）
        assertEquals("", SmbBrowser.mediaTypeOf("readme.txt", false))
        assertEquals("", SmbBrowser.mediaTypeOf("somefolder", true))
    }
}
