package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WebDAV 里"这是不是目录"的判定。
 *
 * 用户报过：PikPak 的 WebDAV 源浏览时**只显示视频、看不到文件夹**。原因是原来只认
 * "href 以 `/` 结尾"这一条，而这类服务端的目录 href 不带结尾斜杠，于是目录被当成
 * 文件、又被媒体过滤掉。这里钉住三条独立证据（斜杠 / resourcetype / content-type）
 * 各自都能把目录认出来，且**不会**把视频当目录。
 */
class WebDavDirectoryTest {

    private fun xml(vararg responses: String): String =
        """<?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:">
        ${responses.joinToString("\n")}
        </D:multistatus>""".trimIndent()

    private fun response(
        href: String,
        collection: Boolean = false,
        contentType: String? = null,
        length: Long? = null,
    ): String = buildString {
        append("<D:response><D:href>").append(href).append("</D:href><D:propstat><D:prop>")
        append("<D:resourcetype>")
        if (collection) append("<D:collection/>")
        append("</D:resourcetype>")
        if (contentType != null) append("<D:getcontenttype>").append(contentType).append("</D:getcontenttype>")
        if (length != null) append("<D:getcontentlength>").append(length).append("</D:getcontentlength>")
        append("</D:prop></D:propstat></D:response>")
    }

    @Test
    fun `collection resourcetype wins even without a trailing slash`() {
        // PikPak 形态：目录 href 不带 "/"，靠 <D:collection/> 认出来。
        val entries = OnlineSourceRules.parseWebDavListing(
            xml(
                response("/dav/", collection = true),
                response("/dav/%E7%B2%BE%E9%80%89", collection = true),          // 精选
                response("/dav/clip.mp4", length = 1234),
            )
        )
        val dir = entries.first { it.href.endsWith("%E7%B2%BE%E9%80%89") }
        assertTrue("collection 目录必须被认出", OnlineSourceRules.isWebDavDirectory(dir))
        val video = entries.first { it.href.endsWith("clip.mp4") }
        assertFalse("视频不能被当成目录", OnlineSourceRules.isWebDavDirectory(video))
    }

    @Test
    fun `directory content type is also accepted`() {
        val entries = OnlineSourceRules.parseWebDavListing(
            xml(
                response("/dav/相册", contentType = "httpd/unix-directory"),
                response("/dav/照片", contentType = "inode/directory; charset=utf-8"),
                response("/dav/a.jpg", contentType = "image/jpeg", length = 99),
            )
        )
        assertEquals(3, entries.size)
        assertTrue(OnlineSourceRules.isWebDavDirectory(entries[0]))
        assertTrue("带参数的 content-type 也要认", OnlineSourceRules.isWebDavDirectory(entries[1]))
        assertFalse(OnlineSourceRules.isWebDavDirectory(entries[2]))
    }

    @Test
    fun `plain files stay files`() {
        val entries = OnlineSourceRules.parseWebDavListing(
            xml(
                response("/dav/", collection = true),
                response("/dav/旅拍.mov", length = 5),
                response("/dav/无扩展名", length = 7),
            )
        )
        assertTrue(OnlineSourceRules.isWebDavDirectory(entries[0]))
        assertFalse(OnlineSourceRules.isWebDavDirectory(entries[1]))
        assertFalse(OnlineSourceRules.isWebDavDirectory(entries[2]))
    }

    @Test
    fun `trailing slash still works on servers without resourcetype`() {
        val entries = OnlineSourceRules.parseWebDavListing(xml(response("/dav/图集/")))
        assertTrue(OnlineSourceRules.isWebDavDirectory(entries.single()))
    }
}
