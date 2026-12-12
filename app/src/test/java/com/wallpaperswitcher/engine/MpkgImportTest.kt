package com.wallpaperswitcher.engine

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wallpaper Engine `.mpkg` 的解析与解包。
 *
 * 结构是拿真包（附件那个 198 MB 的样本）逐字节对出来的：u32 magicLen + "PKGM0014"
 * + u32 count + count×(nameLen,name,offset,size) + payload，offset **相对 payload**。
 * 这里把「表能不能读对」「主条目怎么挑」「越界/超大/怪名字怎么挡」钉住。
 */
class MpkgImportTest {

    private fun u32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte(),
    )

    /** 按样本的布局拼一个 mpkg：[entries] 是 (名字, 内容)，payload 顺序拼接。 */
    private fun build(entries: List<Pair<String, ByteArray>>, version: String = "0014"): ByteArray {
        val magic = "PKGM$version".toByteArray()
        val payload = entries.fold(ByteArray(0)) { acc, e -> acc + e.second }
        var offset = 0
        val table = entries.fold(ByteArray(0)) { acc, e ->
            val nameBytes = e.first.toByteArray()
            val rec = u32(nameBytes.size) + nameBytes + u32(offset) + u32(e.second.size)
            offset += e.second.size
            acc + rec
        }
        return u32(magic.size) + magic + u32(entries.size) + table + payload
    }

    private fun tempDir(): File =
        File.createTempFile("mpkgtest", "").let { f ->
            f.delete()
            f.mkdirs()
            f
        }

    /** 纯色 RGBA 像素缓冲。 */
    private fun solidRgba(w: Int, h: Int, r: Int, g: Int, b: Int, a: Int): ByteArray {
        val out = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            out[i * 4] = r.toByte()
            out[i * 4 + 1] = g.toByte()
            out[i * 4 + 2] = b.toByte()
            out[i * 4 + 3] = a.toByte()
        }
        return out
    }

    /** 按核对出来的布局拼一条最小 `.tex`（LZ4 全 literal）。 */
    private fun buildTex(w: Int, h: Int, rgba: ByteArray, entryName: String = "materials/bg.tex"): ByteArray {
        val compressed = lz4Stored(rgba)
        val head = ByteArray(91)
        "TEXV0005".toByteArray().copyInto(head, 0)
        "TEXI0001\u0000".toByteArray().copyInto(head, 9)
        putU32(head, 71, w)
        putU32(head, 75, h)
        "TEXB0004\u0000".toByteArray().copyInto(head, 46)
        putU32(head, 55, 1)
        putU32(head, 59, 0xFFFFFFFF.toInt())
        putU32(head, 79, 1)
        putU32(head, 83, rgba.size)
        putU32(head, 87, compressed.size)
        return head + compressed
    }

    /**
     * 生成合法的 LZ4 块流：**一次性**输出全部 literals，不再追加 match。
     *
     * LZ4 的 token 低 4 位是 match 长度；输出够 expected 字节时解码器会直接收尾，
     * 所以只要把「literal 长度 + 数据」写对，后面不跟 offset 也是合法流。
     * 之前分成多块写、块间又不补 offset，解码器在块中间去找 offset 就判非法了。
     */
    private fun lz4Stored(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var lit = data.size
        out.write(if (lit >= 15) 15 shl 4 else lit shl 4)
        if (lit >= 15) {
            lit -= 15
            while (lit >= 255) {
                out.write(255)
                lit -= 255
            }
            out.write(lit)
        }
        out.write(data, 0, data.size)
        return out.toByteArray()
    }

    private fun putU32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }


    @Test
    fun `reads the table like the real sample`() {
        val body = build(
            listOf(
                "202611160541.mp4" to ByteArray(2048) { 0x11 },
                "preview.gif" to "GIF89a-preview".toByteArray(),
                "project.json" to """{"file":"202611160541.mp4","preview":"preview.gif","type":"video"}"""
                    .toByteArray(),
            )
        )
        val pkg = MpkgImport.readTable(ByteArrayInputStream(body))
        assertNotNull(pkg)
        assertEquals("0014", pkg!!.version)
        assertEquals(3, pkg.entries.size)
        assertEquals("202611160541.mp4", pkg.entries[0].name)
        assertEquals(0L, pkg.entries[0].offset)
        assertEquals(2048L, pkg.entries[0].size)
        // 第二条的 offset 是「相对 payload」，等于第一条的体积。
        assertEquals(2048L, pkg.entries[1].offset)
        assertEquals(payloadStart(body), pkg.payloadBase)
    }

    private fun payloadStart(body: ByteArray): Long {
        // 4 + magicLen + 4 + Σ(4+nameLen+8)
        var pos = 4
        val magicLen = body[0].toInt() and 0xFF
        pos += magicLen + 4
        val count = (body[pos - 4].toInt() and 0xFF)
        // count 用 u32 读，这里样本都 < 256，够用。
        repeat(count) {
            val nlen = body[pos].toInt() and 0xFF
            pos += 4 + nlen + 8
        }
        return pos.toLong()
    }

    @Test
    fun `extract follows the file field of project json`() {
        val video = ByteArray(4096) { 0x22 }
        val gif = "GIF89a".toByteArray()
        val project = """{"file":"movie.mp4","preview":"p.gif","type":"video"}""".toByteArray()
        val body = build(listOf("p.gif" to gif, "movie.mp4" to video, "project.json" to project))

        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
        assertNull(result.error)
        assertNotNull(result.file)
        assertEquals("movie.mp4", result.name)
        assertEquals(MediaTypes.VIDEO, result.mediaType)
        assertEquals(4096L, result.file!!.length())
        assertTrue(result.file!!.inputStream().readBytes().all { it == 0x22.toByte() })
    }

    @Test
    fun `without project json the biggest media entry wins`() {
        val small = ByteArray(16) { 0x01 }
        val big = ByteArray(9000) { 0x02 }
        val body = build(listOf("a.jpg" to small, "b.mp4" to big, "note.txt" to ByteArray(64)))

        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
        assertNull(result.error)
        assertEquals("b.mp4", result.name)
        assertEquals(9000L, result.file!!.length())
    }

    @Test
    fun `non mpkg is rejected`() {
        val junk = "not an mpkg at all".toByteArray()
        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(junk) }, dir)
        assertNull(result.file)
        assertEquals(MpkgImport.ERROR_NOT_MPKG, result.error)
        assertNull(MpkgImport.readTable(ByteArrayInputStream(junk)))
    }

    @Test
    fun `declared size above the limit is refused before writing`() {
        // 声明 8 KB、上限 1 KB：必须在写盘前就拒，不能先写出 8 KB 再报错。
        val body = build(listOf("huge.mp4" to ByteArray(8192) { 0x33 }))
        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir, maxEntryBytes = 1024)
        assertNull(result.file)
        assertEquals(MpkgImport.ERROR_TOO_LARGE, result.error)
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }

    @Test
    fun `paths in entry names cannot escape the target folder`() {
        val body = build(listOf("../../evil.mp4" to ByteArray(128) { 0x44 }))
        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
        assertNull(result.error)
        assertEquals("evil.mp4", result.name)
        assertEquals(dir.absolutePath, result.file!!.parentFile!!.absolutePath)
    }

    @Test
    fun `truncated table yields nothing`() {
        val full = build(listOf("a.mp4" to ByteArray(32)))
        val cut = full.copyOfRange(0, 10)
        assertNull(MpkgImport.readTable(ByteArrayInputStream(cut)))
    }

    @Test
    fun `package without project json and no media yields nothing`() {
        // 没有 project.json 就无从判断类型，只能说「没有可用的图片或视频」。
        val body = build(
            listOf(
                "readme.txt" to "hello".toByteArray(),
                "materials/bg.tex" to ByteArray(64) { 0x54 },
            )
        )
        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
        assertNull(result.file)
        assertEquals(MpkgImport.ERROR_NO_MEDIA, result.error)
    }

    /**
     * 真样本回归：附件那个 198,863,470 B 的 Wallpaper Engine 包。
     *
     * 只在样本还在的机器上跑（CI 上没有这个文件），但解析结果必须是死数 ——
     * 换布局、换字节序、payload 起点算错，这里立刻炸。
     */
    @Test
    fun `real sample keeps the known table layout`() {
        val sample = File("/storage/emulated/0/Download/WallHub/少女-哥伦比亚-3840587103.mpkg")
        if (!sample.isFile) return

        val pkg = sample.inputStream().use { MpkgImport.readTable(it) }
        assertNotNull(pkg)
        assertEquals("0014", pkg!!.version)
        assertEquals(3, pkg.entries.size)
        assertEquals("202611160541.mp4", pkg.entries[0].name)
        assertEquals(0L, pkg.entries[0].offset)
        assertEquals(198082193L, pkg.entries[0].size)
        assertEquals(198082193L, pkg.entries[1].offset)
        assertEquals(781068L, pkg.entries[1].size)
        assertEquals("project.json", pkg.entries[2].name)
        // 表正好结束在 0x5b（payload 起点），第一条是 mp4：4 字节 box 长度 + "ftyp"。
        assertEquals(91L, pkg.payloadBase)
        sample.inputStream().use { input ->
            input.skip(pkg.payloadBase)
            val head = ByteArray(8)
            assertTrue(input.read(head) == 8)
            assertEquals("ftyp", String(head, 4, 4, Charsets.US_ASCII))
        }
    }

    /**
     * 真样本整包解出（198 MB 视频）。默认不跑：`MPKG_FULL=1` 时才动，避免
     * CI 和日常单测每次都写 198 MB 盘；本地要核实「解出来的字节数一分不差」时跑它。
     */
    @Test
    fun `real sample extracts the whole video`() {
        if (System.getenv("MPKG_FULL") != "1") return
        val sample = File("/storage/emulated/0/Download/WallHub/少女-哥伦比亚-3840587103.mpkg")
        if (!sample.isFile) return

        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ sample.inputStream() }, dir)
            assertNull(result.error)
            assertEquals("202611160541.mp4", result.name)
            assertEquals(MediaTypes.VIDEO, result.mediaType)
            assertEquals(198082193L, result.file!!.length())
            result.file!!.inputStream().use { input ->
                val head = ByteArray(8)
                assertTrue(input.read(head) == 8)
                assertEquals("ftyp", String(head, 4, 4, Charsets.US_ASCII))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    // --- 不支持的包类型（scene / web）------------------------------------------

    @Test
    fun `scene package is recognised as a scene project`() {
        // 纯 JVM 测试里 Android Bitmap 不可用，落盘 PNG 那一步测不了；
        // 这里钉住的是「scene 包走 scene 分支、不会被当成视频/未知包」。
        // 贴图解码本身由 WeTexImageTest 覆盖（纯字节，不依赖 Android）。
        val scene = """{"file":"scene.json","title":"西瓜冰-夕阳","type":"Scene"}""".toByteArray()
        val body = build(
            listOf(
                "scene.json" to """{"objects":[{"image":"models/bg.json"}]}""".toByteArray(),
                "materials/bg.tex" to buildTex(8, 8, solidRgba(8, 8, 0x71, 0xE0, 0xD2, 0xFF)),
                "preview.jpg" to ByteArray(64) { 0x11 },
                "project.json" to scene,
            )
        )
        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
            // 结果要么是解出来的静态图（IMAGE），要么是失败；不能是「不支持」。
            assertTrue(
                "unexpected error=${result.error}",
                result.error == null || result.error == MpkgImport.ERROR_IO,
            )
            if (result.error == null) {
                assertEquals("西瓜冰-夕阳", result.displayName)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `scene package falls back to its preview when texture is undecodable`() {
        // 贴图格式认不出时退回包内 preview.*，而不是整条失败。
        val scene = """{"file":"scene.json","title":"只有场景","type":"Scene"}""".toByteArray()
        // 用非 TEXV 头冒充贴图：解码必然失败。
        val badTex = "NOTATEX".toByteArray() + ByteArray(200)
        val body = build(
            listOf(
                "scene.json" to """{"objects":[{"image":"models/bg.json"}]}""".toByteArray(),
                "materials/bg.tex" to badTex,
                "preview.jpg" to ByteArray(128) { 0x22 },
                "project.json" to scene,
            )
        )
        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
            assertNull(result.error)
            assertEquals("只有场景", result.displayName)
            assertNotNull(result.file)
            assertTrue(result.file!!.name.endsWith("preview.jpg"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `scene package without texture and preview is refused`() {
        // 两样都没有才真的没办法 —— 报 unsupported_type 而不是「没有媒体」。
        val scene = """{"file":"scene.json","title":"空场景","type":"Scene"}""".toByteArray()
        val body = build(
            listOf(
                "scene.json" to """{"objects":[]}""".toByteArray(),
                "materials/readme.txt" to ByteArray(32) { 0x41 },
                "project.json" to scene,
            )
        )
        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
            assertNull(result.file)
            assertEquals(MpkgImport.ERROR_UNSUPPORTED_TYPE, result.error)
        } finally {
            dir.deleteRecursively()
        }
    }


    @Test
    fun `web package falls back to its preview image`() {
        // web 包不做浏览器烘焙，直接取包内 preview.* 当静态壁纸（IMAGE 入库）。
        val body = build(
            listOf(
                "project.json" to """{"file":"index.html","title":"网页壁纸","type":"web"}""".toByteArray(),
                "index.html" to "<html><body>hi</body></html>".toByteArray(),
                "preview.jpg" to ByteArray(256) { 0x33 },
            )
        )
        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
            assertNull(result.error)
            assertEquals(MediaTypes.IMAGE, result.mediaType)
            assertEquals("网页壁纸", result.displayName)
            assertNotNull(result.file)
            assertTrue(result.file!!.name.endsWith("preview.jpg"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `web package without preview is refused`() {
        // 连 preview 都没有才报不支持 —— 报的是「类型不支持」而不是「没有媒体」。
        val body = build(
            listOf(
                "project.json" to """{"file":"index.html","type":"web"}""".toByteArray(),
                "index.html" to "<html>".toByteArray(),
            )
        )
        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
            assertNull(result.file)
            assertEquals(MpkgImport.ERROR_UNSUPPORTED_TYPE, result.error)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `html entry without type field is treated as web`() {
        // 没有 type 但入口是 .html：同样按 web 处理，走 preview。
        val body = build(
            listOf(
                "project.json" to """{"file":"main.html"}""".toByteArray(),
                "main.html" to "<html>".toByteArray(),
                "preview.png" to ByteArray(128) { 0x44 },
            )
        )
        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
            assertNull(result.error)
            assertEquals(MediaTypes.IMAGE, result.mediaType)
            assertTrue(result.file!!.name.endsWith("preview.png"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `scene json entry without project json is not treated as video`() {
        // 没有 project.json 但带 scene.json：必须走 scene 分支，不能被当成未知包或视频包。
        val body = build(
            listOf(
                "scene.json" to """{"objects":[{"image":"models/bg.json"}]}""".toByteArray(),
                "materials/bg.tex" to buildTex(4, 4, solidRgba(4, 4, 0x10, 0x20, 0x30, 0xFF)),
            )
        )
        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
            // 不要求成功落盘（Bitmap 在 JVM 下不可用），只要求不是「没有媒体」。
            assertTrue(
                "should not report no_media, got ${result.error}",
                result.error != MpkgImport.ERROR_NO_MEDIA,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `video package with a stray preview gif still imports the video`() {
        // 视频包里带上 preview.gif 是常见情况：必须仍然挑视频，不能被预览图带偏。
        val project = """{"file":"movie.mp4","preview":"preview.gif","type":"video"}""".toByteArray()
        val body = build(
            listOf(
                "movie.mp4" to ByteArray(64 * 1024) { 0x11 },
                "preview.gif" to ("GIF89a".toByteArray() + ByteArray(2048) { 0x22 }),
                "project.json" to project,
            )
        )
        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
            assertNull(result.error)
            assertEquals("movie.mp4", result.name)
            assertEquals(MediaTypes.VIDEO, result.mediaType)
        } finally {
            dir.deleteRecursively()
        }
    }
}
