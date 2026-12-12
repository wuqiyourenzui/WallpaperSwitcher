package com.wallpaperswitcher.engine

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WE web 工程 zip 的识别。
 *
 * web 类型壁纸已取消，导入时必须认出这类包并整包跳过 —— 否则通用解包会把
 * `assets/` 里的 Spine 图集切片当独立图片全抽出来。
 */
class WeWebProbeTest {

    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, data) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(data)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `type web is a web project`() {
        val body = zip(
            listOf(
                "project.json" to """{ "type" : "web", "file" : "index.html" }""".toByteArray(),
            ),
        )
        assertTrue(WeWebProbe.isWebProject { ByteArrayInputStream(body) })
    }

    @Test
    fun `html entry is a web project even without type web`() {
        val body = zip(
            listOf(
                "project.json" to """{ "type" : "video", "file" : "./index.html" }""".toByteArray(),
            ),
        )
        assertTrue(WeWebProbe.isWebProject { ByteArrayInputStream(body) })
    }

    @Test
    fun `index html without project json is a web project`() {
        val body = zip(listOf("index.html" to "<html></html>".toByteArray()))
        assertTrue(WeWebProbe.isWebProject { ByteArrayInputStream(body) })
    }

    @Test
    fun `plain image zip is not a web project`() {
        val body = zip(
            listOf(
                "photo1.jpg" to ByteArray(64),
                "sub/photo2.png" to ByteArray(64),
            ),
        )
        assertFalse(WeWebProbe.isWebProject { ByteArrayInputStream(body) })
    }

    @Test
    fun `video project is not a web project`() {
        val body = zip(
            listOf(
                "project.json" to """{ "type" : "video", "file" : "bg.mp4" }""".toByteArray(),
                "bg.mp4" to ByteArray(64),
            ),
        )
        assertFalse(WeWebProbe.isWebProject { ByteArrayInputStream(body) })
    }

    @Test
    fun `broken zip is safe`() {
        val broken = { ByteArrayInputStream(ByteArray(48) { 0x00 }) }
        assertFalse(WeWebProbe.isWebProject(broken))
    }
}
