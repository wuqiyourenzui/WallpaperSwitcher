package com.wallpaperswitcher.engine

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

/**
 * 从一张壁纸里取一个「能代表它、又不刺眼」的颜色，用来给卡片底色染色。
 *
 * 不引 Palette 库（只为一张图取色不值得多一个依赖）：
 *  - 把图按 `inSampleSize` 缩到 40px 左右再遍历，成本在一次几毫秒；
 *  - 跳过近乎透明、过暗（<0.12）、过亮（>0.96）的像素——它们既不代表画面，
 *    染到卡片上也会直接变成黑块或白块；
 *  - 按「饱和度 + 亮度居中程度」加权求平均：鲜艳的、中间调的颜色权重大，
 *    这样取出来的色更接近人眼对这张图的第一印象。
 *
 * 结果不做任何柔化：柔化在 UI 层（`hiCardGradientColors` 里按固定比例混）统一做，
 * 保证卡片、按钮、开关走同一套调子。
 */
object ImageTint {

    /** 采样边长（像素）。40 足够稳定，再大只是白花 CPU。 */
    private const val TARGET_PX = 40

    /** 取不到（视频 / 解码失败 / 纯黑白图）时返回 0，调用方按「无染色」处理。 */
    suspend fun sample(context: Context, uri: String): Int = withContext(Dispatchers.IO) {
        if (uri.isBlank()) return@withContext 0
        try {
            val parsed = Uri.parse(uri)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(parsed)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext 0

            var sampleSize = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sampleSize * 2) >= TARGET_PX) {
                sampleSize *= 2
            }
            val bitmap = context.contentResolver.openInputStream(parsed)?.use {
                BitmapFactory.decodeStream(
                    it,
                    null,
                    BitmapFactory.Options().apply { inSampleSize = sampleSize },
                )
            } ?: return@withContext 0

            try {
                val w = bitmap.width
                val h = bitmap.height
                if (w <= 0 || h <= 0) return@withContext 0
                val stepX = max(1, w / 24)
                val stepY = max(1, h / 24)
                var rSum = 0.0
                var gSum = 0.0
                var bSum = 0.0
                var weight = 0.0
                val hsv = FloatArray(3)
                var y = 0
                while (y < h) {
                    var x = 0
                    while (x < w) {
                        val c = bitmap.getPixel(x, y)
                        if (Color.alpha(c) < 200) {
                            x += stepX
                            continue
                        }
                        Color.colorToHSV(c, hsv)
                        val v = hsv[2]
                        if (v < 0.12f || v > 0.96f) {
                            x += stepX
                            continue
                        }
                        // 鲜艳优先 + 中间调优先
                        val wgt = (0.35f + hsv[1]) * (0.4f + (1f - abs(v - 0.55f)))
                        rSum += Color.red(c) * wgt
                        gSum += Color.green(c) * wgt
                        bSum += Color.blue(c) * wgt
                        weight += wgt
                        x += stepX
                    }
                    y += stepY
                }
                if (weight <= 0.0) return@withContext 0
                Color.rgb(
                    (rSum / weight).toInt().coerceIn(0, 255),
                    (gSum / weight).toInt().coerceIn(0, 255),
                    (bSum / weight).toInt().coerceIn(0, 255),
                )
            } finally {
                bitmap.recycle()
            }
        } catch (_: Throwable) {
            0
        }
    }
}
