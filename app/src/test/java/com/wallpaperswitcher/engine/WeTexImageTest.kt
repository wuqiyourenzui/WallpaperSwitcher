package com.wallpaperswitcher.engine

import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `.tex` → 静态图解码。
 *
 * 容器结构是拿三个真包（西瓜冰 1920×1080、2B 4096×2901、waterflowphase 31×31）
 * 逐字节核对出来的：TEXB 段里 91 字节起是 **LZ4 块压缩的原始 RGBA8**，
 * 不是 BC1/BC3/BC7。这里把「LZ4 能解对」「格式认不出就放弃」「截断不崩」钉住。
 */
class WeTexImageTest {

    /** 按核对出来的布局拼一条最小 `.tex`。 */
    private fun buildTex(w: Int, h: Int, rgba: ByteArray, format: Int = 0xFFFFFFFF.toInt()): ByteArray {
        val compressed = lz4CompressStored(rgba)
        val head = ByteArray(91)
        "TEXV0005".toByteArray().copyInto(head, 0)
        "TEXI0001\u0000".toByteArray().copyInto(head, 9)
        putU32(head, 26, w)
        putU32(head, 30, h)
        "TEXB0004\u0000".toByteArray().copyInto(head, 46)
        putU32(head, 55, 1)               // 图块数
        putU32(head, 59, format)
        putU32(head, 71, w)
        putU32(head, 75, h)
        putU32(head, 79, 1)               // mip 数
        putU32(head, 83, rgba.size)       // 解压后
        putU32(head, 87, compressed.size) // 压缩后
        return head + compressed
    }

    /**
     * 最保守的 LZ4 编码：整块都是 literals（不产生 match）。
     * 解码器要能把这种「压缩率 0」的流也解对。
     */
    /**
     * 生成合法的 LZ4 块流：**一次性**输出全部 literals，不再追加 match。
     *
     * LZ4 的 token 低 4 位是 match 长度；输出够 expected 字节时解码器会直接收尾，
     * 所以只要把「literal 长度 + 数据」写对，后面不跟 offset 也是合法流。
     * 之前分成多块写、块间又不补 offset，解码器在块中间去找 offset 就判非法了。
     */
    private fun lz4CompressStored(data: ByteArray): ByteArray {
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

    @Test
    fun `diagnostic header layout`() {
        val rgba = solidRgba(8, 4, 0x2F, 0x40, 0x59, 0xFF)
        val tex = buildTex(8, 4, rgba)
        // 逐条对齐 decode() 的判据，定位返回 null 的确切原因
        assertTrue("size ${tex.size} < 91", tex.size >= 91)
        assertEquals("TEXV0005", String(tex, 0, 8, Charsets.US_ASCII))
        assertEquals("TEXB0004\u0000", String(tex, 46, 9, Charsets.US_ASCII))
        fun u32(off: Int): Int =
            (tex[off].toInt() and 0xFF) or
                ((tex[off + 1].toInt() and 0xFF) shl 8) or
                ((tex[off + 2].toInt() and 0xFF) shl 16) or
                ((tex[off + 3].toInt() and 0xFF) shl 24)
        assertEquals(0xFFFFFFFF.toInt(), u32(59))
        assertEquals(8, u32(71))
        assertEquals(4, u32(75))
        assertEquals(rgba.size, u32(83))
        assertTrue("comp=${u32(87)} size=${tex.size}", 91 + u32(87) <= tex.size)
    }

    @Test
    fun `decodes raw rgba8 texture`() {
        val rgba = solidRgba(8, 4, 0x2F, 0x40, 0x59, 0xFF)
        val frame = WeTexImage.decode(buildTex(8, 4, rgba))
        assertNotNull(frame)
        assertEquals(8, frame!!.width)
        assertEquals(4, frame.height)
        assertEquals(32, frame.argb.size)
        // RGBA -> ARGB 要真的换序：0x2F4059FF (RGBA) => 0xFF2F4059 (ARGB)
        assertEquals(0xFF2F4059.toInt(), frame.argb[0])
    }

    @Test
    fun `unknown format is refused instead of producing garbage`() {
        // 格式不是 0xFFFFFFFF（例如 BC7）时宁可不给图，也不能交花屏。
        val rgba = solidRgba(4, 4, 1, 2, 3, 4)
        assertNull(WeTexImage.decode(buildTex(4, 4, rgba, format = 0x00000001)))
    }

    @Test
    fun `declared size must match width times height`() {
        val rgba = solidRgba(4, 4, 9, 9, 9, 255)
        val tex = buildTex(4, 4, rgba)
        putU32(tex, 83, rgba.size + 4)   // 解压后字节数对不上
        assertNull(WeTexImage.decode(tex))
    }

    @Test
    fun `truncated payload yields nothing`() {
        val rgba = solidRgba(16, 16, 0x40, 0x40, 0x40, 0xFF)
        val tex = buildTex(16, 16, rgba)
        val cut = tex.copyOfRange(0, tex.size - 8)
        assertNull(WeTexImage.decode(cut))
    }

    @Test
    fun `not a tex file is refused`() {
        assertNull(WeTexImage.decode("PKGM0014-not-a-texture".toByteArray()))
        assertNull(WeTexImage.decode(ByteArray(0)))
        assertNull(WeTexImage.decode(ByteArray(50)))
    }

    @Test
    fun `zero dimensions are refused`() {
        val rgba = solidRgba(1, 1, 0, 0, 0, 0)
        val tex = buildTex(1, 1, rgba)
        putU32(tex, 71, 0)
        assertNull(WeTexImage.decode(tex))
    }

    @Test
    fun `crc of solid color stays stable`() {
        // 防止「解码成功但像素全变成同一个字节」这类静默错误：值必须等于原色。
        val rgba = solidRgba(2, 2, 0x71, 0xE0, 0xD2, 0xCC)
        val frame = WeTexImage.decode(buildTex(2, 2, rgba))
        assertNotNull(frame)
        for (px in frame!!.argb) assertEquals(0xCC71E0D2.toInt(), px)
        val crc = CRC32()
        crc.update(solidRgba(2, 2, 0x71, 0xE0, 0xD2, 0xCC))
        assertTrue(crc.value != 0L)
    }
}
