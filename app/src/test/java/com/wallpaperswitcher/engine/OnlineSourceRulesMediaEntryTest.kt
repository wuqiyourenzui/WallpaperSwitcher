package com.wallpaperswitcher.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WebDAV 目录浏览/同步的准入判定：**只允许图片和视频**。
 *
 * 真机上出现过的三类泄漏都钉在这里：
 *  - 系统垃圾文件（.DS_Store / Thumbs.db / .nfo）被当成普通文件列出来；
 *  - 没有扩展名、但 Content-Type 是媒体的条目被漏掉；
 *  - 扩展名像图片、Content-Type 却是 HTML 的错误页被当成图片。
 */
class OnlineSourceRulesMediaEntryTest {

    @Test
    fun `images and videos pass`() {
        assertTrue(OnlineSourceRules.isMediaEntry("/dav/a.jpg", null, includeVideos = true))
        assertTrue(OnlineSourceRules.isMediaEntry("/dav/a.JPEG", null, includeVideos = false))
        assertTrue(OnlineSourceRules.isMediaEntry("/dav/a.webp", "image/webp", false))
        assertTrue(OnlineSourceRules.isMediaEntry("/dav/a.mp4", "video/mp4", true))
        assertTrue(OnlineSourceRules.isMediaEntry("/dav/a.mkv", null, true))
    }

    @Test
    fun `videos are rejected while the video switch is off`() {
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/a.mp4", "video/mp4", includeVideos = false))
    }

    @Test
    fun `junk and system files never show up`() {
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/.DS_Store", null, true))
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/Thumbs.db", null, true))
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/movie.nfo", null, true))
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/readme.txt", "text/plain", true))
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/part.crdownload", null, true))
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/list.xml", "application/xml", true))
    }

    @Test
    fun `an html error page with an image name is rejected`() {
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/fake.jpg", "text/html; charset=utf-8", true))
    }

    @Test
    fun `extension-less media is recognised by content type`() {
        assertTrue(OnlineSourceRules.isMediaEntry("/dav/IMG_0001", "image/jpeg", true))
        assertTrue(OnlineSourceRules.isMediaEntry("/dav/CLIP0001", "video/quicktime", true))
        // 没有扩展名也没有类型：无法判断，宁可不显示
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/IMG_0002", null, true))
    }

    @Test
    fun `directories are not media`() {
        assertFalse(OnlineSourceRules.isMediaEntry("/dav/2026/", null, true))
    }
}
