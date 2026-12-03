package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网格缩略图的解码边长。
 *
 * 用户报过"分组里的图糊"：格子 180dp（本机 540px），缩略图却只解 208px，放大 2.6 倍。
 * 这里钉住三件事：列数算法与 GridCells.Adaptive 一致、边长跟格子走、上下限生效。
 */
class GridThumbnailTest {

    @Test
    fun `this device gets two columns of 180dp and a 504px decode`() {
        // 400dp 宽、density 3.0（1200x2608 屏）：368dp 可用 → 2 列 → 每列 180dp = 540px，
        // 解码边长封顶 504（放大 1.07 倍，肉眼不可见）。
        assertEquals(540f, GridThumbnail.cellWidthPx(400f, 3f), 0.5f)
        assertEquals(504, GridThumbnail.decodeSize(400f, 3f))
    }

    @Test
    fun `wider screens fit more columns and each cell is smaller`() {
        // 600dp / 3x：可用 568dp → 3 列（568+8 = 576 / 148 = 3.9）→ 每列 ~184dp = 552px
        assertEquals(3, GridThumbnail.columns(600f))
        assertEquals(552f, GridThumbnail.cellWidthPx(600f, 3f), 0.5f)
        // 更宽的平板：列更多、单格反而更小，但不会低于下限
        assertTrue(GridThumbnail.decodeSize(900f, 2f) >= GridThumbnail.MIN_SIZE)
    }

    @Test
    fun `narrow windows fall back to the minimum size`() {
        // 200dp 宽：可用 168dp → 1 列 168dp，density 1.0 → 168px，低于下限取 192
        assertEquals(1, GridThumbnail.columns(200f))
        assertEquals(168f, GridThumbnail.cellWidthPx(200f, 1f), 0.5f)
        assertEquals(GridThumbnail.MIN_SIZE, GridThumbnail.decodeSize(200f, 1f))
    }

    @Test
    fun `degenerate props never produce a zero size`() {
        // 尺寸还没测出来（0）时不能返回 0 —— 那会让 Coil 退回原图解码。
        assertEquals(GridThumbnail.MIN_SIZE, GridThumbnail.decodeSize(0f, 3f))
        assertEquals(GridThumbnail.MIN_SIZE, GridThumbnail.decodeSize(400f, 0f))
        assertEquals(0f, GridThumbnail.cellWidthPx(0f, 3f), 0f)
    }

    @Test
    fun `decode size never exceeds the cap`() {
        // 格子比 504px 还宽的两种情形（窄窗口单列 / 超大屏少列）：都封顶 504，
        // 避免单张缩略图吃掉上 MB 内存。
        assertEquals(504, GridThumbnail.decodeSize(300f, 4f))     // 单列 268dp × 4 = 1072px
        assertEquals(504, GridThumbnail.decodeSize(2000f, 4f))    // 13 列 144dp × 4 = 576px
    }
}
