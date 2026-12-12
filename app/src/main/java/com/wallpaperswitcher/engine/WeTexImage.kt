package com.wallpaperswitcher.engine

import android.graphics.Bitmap
import com.wallpaperswitcher.util.AppLog
import java.io.File
import java.io.FileOutputStream

/**
 * 从 Wallpaper Engine 的 `.tex` 里取一帧静态图（**不渲染场景，只取贴图**）。
 *
 * 容器格式（拿三个真包逐字节核对过）：
 *
 * ```
 * 0   8   "TEXV0005"
 * 9   9   "TEXI0001\0"
 * 26  4   u32 预览宽
 * 30  4   u32 预览高
 * 46  9   "TEXB0004\0"
 * 55  4   u32 图块数
 * 59  4   u32 格式（0xFFFFFFFF = 原始 RGBA8）
 * 71  4   u32 宽
 * 75  4   u32 高
 * 79  4   u32 mip 数
 * 83  4   u32 解压后字节数 = 宽 × 高 × 4
 * 87  4   u32 压缩后字节数
 * 91  ..  LZ4 块数据
 * ```
 *
 * 关键点：**像素是原始 RGBA8，只是用 LZ4 压了一道**。所以不需要 BC1/BC3/BC7
 * 解码器，一个 LZ4 块解压 + 一次 `setPixels` 就出图。实测：
 *  - 31×31 → 3844 B，解出来全是有效像素；
 *  - 1920×1080 → 8,294,400 B，解出来画面完整（人物/发丝都在）。
 *
 * 不支持的格式（非 0xFFFFFFFF）一律返回 null，交给调用方退回包内 `preview.*`——
 * 宁可给一张官方预览图，也不交一张花屏。
 */
internal object WeTexImage {

    private const val TAG = "WeTexImage"

    /** 认得出的原始像素格式标记。 */
    private const val FORMAT_RGBA8 = 0xFFFFFFFF.toInt()

    private const val OFF_TEXB = 46
    private const val OFF_FORMAT = 59
    private const val OFF_WIDTH = 71
    private const val OFF_HEIGHT = 75
    private const val OFF_RAW_BYTES = 83
    private const val OFF_COMP_BYTES = 87
    private const val OFF_DATA = 91

    /** 单张贴图解码上限：4096×2901×4 ≈ 48 MB，给到 96 MB 留余量。 */
    private const val MAX_RAW_BYTES = 96L * 1024 * 1024

    /** 解码结果（ARGB 像素 + 实际尺寸）。 */
    class Frame(val argb: IntArray, val width: Int, val height: Int)

    /**
     * 把一条 `.tex` 的字节解成 ARGB 像素；认不出格式 / 数据不完整时返回 null。
     */
    fun decode(bytes: ByteArray): Frame? {
        if (bytes.size < OFF_DATA) return null
        if (String(bytes, 0, 8, Charsets.US_ASCII) != "TEXV0005") return null
        // 只比前 8 字节：`TEXB0004` 后面的第 9 字节是 NUL，带着它跟 "TEXB0004"
        // 比较永远不相等（这里踩过一次，5 个用例全挂）。
        if (String(bytes, OFF_TEXB, 8, Charsets.US_ASCII) != "TEXB0004") return null

        val format = u32(bytes, OFF_FORMAT)
        if (format != FORMAT_RGBA8) {
            AppLog.w(TAG, "unsupported tex format 0x" + Integer.toHexString(format))
            return null
        }
        val w = u32u(bytes, OFF_WIDTH)
        val h = u32u(bytes, OFF_HEIGHT)
        // 按无符号解释：u32 返回 Int，0xFFFFFFFF 之类的值会是 -1，直接 toLong 会变成负数。
        val rawBytes = u32(bytes, OFF_RAW_BYTES).toLong() and 0xFFFFFFFFL
        val compBytes = u32(bytes, OFF_COMP_BYTES).toLong() and 0xFFFFFFFFL
        if (w <= 0 || h <= 0) return null
        if (rawBytes <= 0 || rawBytes > MAX_RAW_BYTES) return null
        if (rawBytes != w.toLong() * h.toLong() * 4L) return null
        if (compBytes <= 0L || OFF_DATA + compBytes > bytes.size.toLong()) return null

        val rgba = lz4BlockDecode(bytes, OFF_DATA, compBytes.toInt(), rawBytes.toInt()) ?: run {
            AppLog.w(TAG, "lz4 decode failed (${w}x$h, comp=$compBytes)")
            return null
        }
        val argb = IntArray(w * h)
        var i = 0
        var o = 0
        while (i < argb.size) {
            // 源是 RGBA，Bitmap 要 ARGB。
            val r = rgba[o].toInt() and 0xFF
            val g = rgba[o + 1].toInt() and 0xFF
            val b = rgba[o + 2].toInt() and 0xFF
            val a = rgba[o + 3].toInt() and 0xFF
            argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            i++
            o += 4
        }
        return Frame(argb, w, h)
    }

    /**
     * 解出 [texBytes] 并存成 PNG；失败返回 null。
     *
     * 失败时调用方应当退回包内的 `preview.*`，不要交半成品。
     */
    fun decodeToPng(texBytes: ByteArray, out: File): Triple<File, Int, Int>? {
        val frame = decode(texBytes) ?: return null
        return try {
            val bmp = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
            bmp.setPixels(frame.argb, 0, frame.width, 0, 0, frame.width, frame.height)
            FileOutputStream(out).use { stream ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, stream)
            }
            bmp.recycle()
            Triple(out, frame.width, frame.height)
        } catch (t: Throwable) {
            AppLog.w(TAG, "png write failed: ${t.javaClass.simpleName}: ${t.message}")
            out.delete()
            null
        }
    }

    /** 按无符号读 u32；超过 Int.MAX_VALUE 时返回 Long 范围内的值（尺寸不会这么大）。 */
    private fun u32u(b: ByteArray, off: Int): Int {
        val v = u32(b, off).toLong() and 0xFFFFFFFFL
        return if (v > Int.MAX_VALUE) 0 else v.toInt()
    }

    private fun u32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    /**
     * LZ4 块解压（原始 block 格式，没有帧头）。
     *
     * 格式：一个 token 字节 = 高 4 位 literal 长度、低 4 位 match 长度-4；
     * 长度为 15 时后续字节继续累加（每字节 255 就一直加）。literal 之后是两个字节
     * 的小端 offset，然后是 match，如此往复，直到输出够 [expected] 字节。
     *
     * 任何越界都返回 null —— 宁可这张图不出，也不能让一帧垃圾数据进内存。
     */
    private fun lz4BlockDecode(src: ByteArray, start: Int, length: Int, expected: Int): ByteArray? {
        if (expected <= 0) return null
        val out = ByteArray(expected)
        var o = 0
        var i = start
        val end = start + length

        while (i < end) {
            val token = src[i].toInt() and 0xFF
            i++
            if (i > end) return null

            // literals
            var litLen = token ushr 4
            if (litLen == 15) {
                while (true) {
                    if (i >= end) return null
                    val b = src[i].toInt() and 0xFF
                    i++
                    litLen += b
                    if (b != 255) break
                }
            }
            if (i + litLen > end) return null
            if (o + litLen > expected) return null
            System.arraycopy(src, i, out, o, litLen)
            i += litLen
            o += litLen
            if (o >= expected) break
            if (i + 2 > end) return null

            // match
            val offset = (src[i].toInt() and 0xFF) or ((src[i + 1].toInt() and 0xFF) shl 8)
            i += 2
            if (offset <= 0 || offset > o) return null
            var matchLen = token and 0x0F
            if (matchLen == 15) {
                while (true) {
                    if (i >= end) return null
                    val b = src[i].toInt() and 0xFF
                    i++
                    matchLen += b
                    if (b != 255) break
                }
            }
            matchLen += 4
            var from = o - offset
            val to = o + matchLen
            if (to > expected) return null
            while (o < to) {
                out[o] = out[from]
                o++
                from++
            }
        }
        return if (o == expected) out else null
    }
}
