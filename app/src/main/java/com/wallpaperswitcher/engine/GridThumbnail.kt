package com.wallpaperswitcher.engine

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 分组网格缩略图的**解码边长**（像素）。
 *
 * 以前这里是一个写死的 `208`：本机一列格子实际是 180dp ≈ **540px**（400dp 宽屏、
 * `GridCells.Adaptive(140.dp)` 排 2 列），208 的缩略图被拉大 2.6 倍 → 一眼就糊。
 * 写死还有第二个问题：换机／横屏／分屏时格子会变宽或变窄，固定值必然错。
 *
 * 现在按"格子实际像素"算，并且知道 BitmapFactory 的 `inSampleSize` 只能是 2 的幂：
 * 3024 宽的源图，请求 405 与请求 504 都落到 sample=4（解出 756px 再缩小），**解码
 * 代价完全相同**，只有内存/上传量不同。所以取格子像素、上限封在 [MAX_SIZE]。
 *
 * 纯算术，[GridThumbnailTest] 钉住；网格与预取共用同一个入口，保证命中同一份缓存。
 */
object GridThumbnail {

    /** 与 `LazyVerticalGrid(GridCells.Adaptive(140.dp))` 一致的最小列宽。 */
    const val MIN_CELL_DP = 140f

    /** 网格的 `contentPadding`（左右各一份）与列间距，同样来自 GroupDetailScreen。 */
    const val GRID_PADDING_DP = 16f
    const val GRID_SPACING_DP = 8f

    /**
     * 解码边长上限。
     *
     * 本机格子 540px，取 504 只放大 1.07 倍（肉眼不可见），再往上是纯浪费：
     * ARGB_8888 每多 100px 粗边就多 40% 内存，而源图在该尺寸上早已到达 sample 台阶。
     */
    const val MAX_SIZE = 504

    /** 解码边长下限：多列/窄窗口时别低于这个值，否则一排 6 格会明显发虚。 */
    const val MIN_SIZE = 192

    /**
     * 一列格子的像素宽度。
     *
     * @param screenWidthDp 窗口宽度（dp），取 `Configuration.screenWidthDp`
     * @param density 像素密度（`DisplayMetrics.density`，本机 3.0）
     */
    fun cellWidthPx(screenWidthDp: Float, density: Float): Float {
        if (screenWidthDp <= 0f || density <= 0f) return 0f
        val available = screenWidthDp - GRID_PADDING_DP * 2f
        if (available <= 0f) return 0f
        val columns = columns(screenWidthDp)
        val cellDp = (available - GRID_SPACING_DP * (columns - 1)) / columns
        return cellDp * density
    }

    /**
     * 这一宽度能排几列（与 `GridCells.Adaptive(MIN_CELL_DP)` 同一套算法）。
     *
     * 单独拆出来只为一个用途：让单测能直接断言列数，而不用反推格子宽度。
     */
    fun columns(screenWidthDp: Float): Int {
        val available = screenWidthDp - GRID_PADDING_DP * 2f
        if (available <= 0f) return 1
        return max(
            1,
            floor(
                (available + GRID_SPACING_DP) / (MIN_CELL_DP + GRID_SPACING_DP)
            ).toInt(),
        )
    }

    /**
     * 缩略图解码边长：等于格子像素，夹在 `[MIN_SIZE, MAX_SIZE]`。
     *
     * 拿不到尺寸（0）时退回 [MIN_SIZE]：宁可小一点，也不要像以前那样写死一个
     * 与格子无关的值。
     */
    fun decodeSize(screenWidthDp: Float, density: Float): Int {
        val px = cellWidthPx(screenWidthDp, density)
        if (px <= 0f) return MIN_SIZE
        return px.roundToInt().coerceIn(MIN_SIZE, MAX_SIZE)
    }
}
