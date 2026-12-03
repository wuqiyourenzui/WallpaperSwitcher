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
    fun `web package without media entry reports scene unsupported`() {
        // type=web 也是「手机上渲染不了」那一类：报 scene_unsupported 而不是
        // 「包里没东西」—— 用户需要知道换壁纸类型，而不是以为包坏了。
        val body = build(
            listOf(
                "project.json" to """{"file":"x.html","type":"web"}""".toByteArray(),
                "x.html" to "<html>".toByteArray(),
            )
        )
        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
        assertNull(result.file)
        assertEquals(MpkgImport.ERROR_SCENE_UNSUPPORTED, result.error)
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

    // --- Scene 类包（第二种 type）------------------------------------------------

    @Test
    fun `scene package falls back to its preview gif`() {
        val scene = """{"file":"scene.json","preview":"preview.gif","title":"蕾米埃尔x挽昼","type":"Scene"}"""
            .toByteArray()
        val gif = "GIF89a".toByteArray() + ByteArray(4096) { 0x55 }
        // 场景包的主体是 .tex／shader，全都不是可显示媒体。
        val body = build(
            listOf(
                "scene.json" to ByteArray(2048) { 0x7b },
                "materials/bg.tex" to ByteArray(8192) { 0x54 },
                "shaders/effect.frag" to ByteArray(256) { 0x2f },
                "preview.gif" to gif,
                "project.json" to scene,
            )
        )
        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
        assertNull(result.error)
        assertEquals("preview.gif", result.name)
        assertEquals(MediaTypes.GIF, result.mediaType)
        // 展示名取 project.json 的 title，而不是文件名。
        assertEquals("蕾米埃尔x挽昼", result.displayName)
        assertEquals(4102L, result.file!!.length())
    }

    @Test
    fun `scene package without preview reports scene unsupported`() {
        val scene = """{"file":"scene.json","title":"只有场景","type":"Scene"}""".toByteArray()
        val body = build(
            listOf(
                "scene.json" to ByteArray(1024) { 0x7b },
                "materials/bg.tex" to ByteArray(4096) { 0x54 },
                "project.json" to scene,
            )
        )
        val dir = tempDir()
        val result = MpkgImport.extract({ ByteArrayInputStream(body) }, dir)
        assertNull(result.file)
        assertEquals(MpkgImport.ERROR_SCENE_UNSUPPORTED, result.error)
    }

    /**
     * 真样本回归（第二种类型）：附件「蕾米埃尔x挽昼」的 Scene 包，23,733,185 B。
     * 143 条，version 0020；解出来的应当是 873,797 B 的 preview.gif。
     */
    @Test
    fun `real scene sample extracts its preview gif`() {
        val sample = File("/storage/emulated/0/Download/WallHub/蕾米埃尔x挽昼-3832189373.mpkg")
        if (!sample.isFile) return

        val pkg = sample.inputStream().use { MpkgImport.readTable(it) }
        assertNotNull(pkg)
        assertEquals("0020", pkg!!.version)
        assertEquals(143, pkg.entries.size)

        val dir = tempDir()
        try {
            val result = MpkgImport.extract({ sample.inputStream() }, dir)
            assertNull(result.error)
            assertEquals("preview.gif", result.name)
            assertEquals(MediaTypes.GIF, result.mediaType)
            assertEquals("蕾米埃尔x挽昼", result.displayName)
            assertEquals(873797L, result.file!!.length())
            result.file!!.inputStream().use { input ->
                val head = ByteArray(6)
                assertTrue(input.read(head) == 6)
                assertEquals("GIF89a", String(head, Charsets.US_ASCII))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
