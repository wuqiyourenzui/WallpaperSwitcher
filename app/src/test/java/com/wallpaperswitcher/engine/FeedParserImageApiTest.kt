package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 图片 API 源（栗次元 t.alcy.cc 风格）的解析与端点列表。
 *
 * 真机上踩过/会踩的点：未知分类返回 HTML 而不是 JSON、`acg` 分类返回 mp4、
 * 同一个文件名出现在不同分类、普通 JSON Feed 被误判成 API。这些都在这里钉住。
 */
class FeedParserImageApiTest {

    private val alcyJson = """
        {"category":"mp","code":200,"count":2,
         "data":[{"id":"a.webp","link":"https://t.alcy.cc/pic/mp/a.webp"},
                 {"id":"b.webp","link":"https://t.alcy.cc/pic/mp/b.webp"}],
         "links":["https://t.alcy.cc/pic/mp/a.webp","https://t.alcy.cc/pic/mp/b.webp"]}
    """.trimIndent()

    @Test
    fun `parses alcy json into articles`() {
        val articles = FeedParser.parseImageApi(alcyJson)
        assertEquals(2, articles.size)
        assertEquals("mp/a.webp", articles[0].guid)
        assertEquals("a.webp", articles[0].title)
        assertEquals("https://t.alcy.cc/pic/mp/a.webp", articles[0].link)
        // 列表缩略图直接就是这个链接（用户选择"原图"，不追加 w= 参数）。
        assertEquals("https://t.alcy.cc/pic/mp/a.webp", articles[0].imageUrl)
        assertEquals("mp", articles[0].sort)
    }

    @Test
    fun `data without a links array still works`() {
        val body = """
            {"category":"pc","code":200,"count":1,
             "data":[{"id":"x.webp","link":"https://t.alcy.cc/pic/pc/x.webp"}]}
        """.trimIndent()
        val articles = FeedParser.parseImageApi(body)
        assertEquals(1, articles.size)
        assertEquals("pc/x.webp", articles[0].guid)
    }

    @Test
    fun `html response yields nothing`() {
        // 未知分类（/json?xx=2）返回的是首页 HTML，不能当成文章。
        assertTrue(FeedParser.parseImageApi("<!doctype html><html><body>hi</body></html>").isEmpty())
    }

    @Test
    fun `empty link list yields nothing`() {
        assertTrue(
            FeedParser.parseImageApi("""{"category":"mp","code":200,"count":0,"links":[]}""").isEmpty()
        )
    }

    @Test
    fun `video links are kept for the future video pipeline`() {
        // acg 分类返回 mp4；用户要求"留着视频分类"，所以解析层不做扩展名过滤。
        val body = """
            {"category":"acg","code":200,"count":1,
             "links":["https://t.alcy.cc/pic/acg/916397.mp4"]}
        """.trimIndent()
        val articles = FeedParser.parseImageApi(body)
        assertEquals(1, articles.size)
        assertEquals("acg/916397.mp4", articles[0].guid)
    }

    @Test
    fun `same file name in different categories does not collide`() {
        val mp = FeedParser.parseImageApi(
            """{"category":"mp","links":["https://t.alcy.cc/pic/mp/87.webp"]}"""
        ).single()
        val moe = FeedParser.parseImageApi(
            """{"category":"moe","links":["https://t.alcy.cc/pic/moe/87.webp"]}"""
        ).single()
        assertEquals("mp/87.webp", mp.guid)
        assertEquals("moe/87.webp", moe.guid)
        assertTrue(mp.guid != moe.guid)
    }

    @Test
    fun `a plain json feed is not mistaken for an image api`() {
        val feed = """
            {"version":"https://jsonfeed.org/version/1",
             "items":[{"id":"1","title":"hello","url":"https://example.com/1"}]}
        """.trimIndent()
        assertTrue(FeedParser.parseImageApi(feed).isEmpty())
        // 而通用入口仍然按普通 JSON feed 解析。
        assertEquals(1, FeedParser.parse(feed).size)
    }

    @Test
    fun `endpoint list ignores blank lines and comments`() {
        val raw = """
            https://t.alcy.cc/json?mp=4

            # https://t.alcy.cc/json?acg=2
              https://t.alcy.cc/json?pc=2
        """.trimIndent()
        assertEquals(
            listOf("https://t.alcy.cc/json?mp=4", "https://t.alcy.cc/json?pc=2"),
            RssFetcher.imageApiEndpoints(raw),
        )
    }
    // --- anime-pictures.net 风格的 posts 响应 -------------------------------------

    private val animePicturesJson = """
        {"posts":[
          {"id":"1234567","name":"OP-1234567","width":1920,
           "file_url":"//images.anime-pictures.net/images/op/12/1234/1234567.jpg",
           "preview_url":"//op1.anime-pictures.net/preview/12/1234/1234567_bp.jpg"},
          {"id":"1234577","name":"OP-1234577","width":1280,
           "preview_url":"//op2.anime-pictures.net/preview/12/1234/1234577_bp.jpg"}
        ],"count":2,"page":0}
    """.trimIndent()

    @Test
    fun `parses anime-pictures posts and prefers file_url`() {
        val articles = FeedParser.parseImageApi(animePicturesJson)
        assertEquals(2, articles.size)
        // 协议相对地址必须补成 https，否则下载器拿到的是相对路径。
        assertEquals(
            "https://images.anime-pictures.net/images/op/12/1234/1234567.jpg",
            articles[0].link,
        )
        assertEquals("1234567.jpg", articles[0].title)
        assertEquals("1234567.jpg", articles[0].guid)
    }

    @Test
    fun `posts without file_url fall back to preview_url`() {
        val articles = FeedParser.parseImageApi(animePicturesJson)
        assertEquals(
            "https://op2.anime-pictures.net/preview/12/1234/1234577_bp.jpg",
            articles[1].link,
        )
    }

    @Test
    fun `post urls that are not media files are skipped`() {
        val body = """
            {"posts":[
              {"id":"1","url":"https://anime-pictures.net/posts/1"},
              {"id":"2","url":"https://anime-pictures.net/tags/anime"},
              {"id":"3","file_url":"//images.anime-pictures.net/images/a/1/2/3.png"}
            ]}
        """.trimIndent()
        val articles = FeedParser.parseImageApi(body)
        assertEquals(1, articles.size)
        assertEquals("https://images.anime-pictures.net/images/a/1/2/3.png", articles[0].link)
    }

    @Test
    fun `root array of posts is accepted`() {
        val body = """
            [{"file_url":"//images.anime-pictures.net/images/b/4/5/6.webp"}]
        """.trimIndent()
        val articles = FeedParser.parseImageApi(body)
        assertEquals(1, articles.size)
        assertEquals("6.webp", articles[0].guid)
    }

    @Test
    fun `posts objects without any usable url yield nothing`() {
        assertTrue(FeedParser.parseImageApi("""{"posts":[{"id":"1"}]}""").isEmpty())
    }
}
