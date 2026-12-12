package com.wallpaperswitcher.engine

import com.wallpaperswitcher.data.ScaleMode

/**
 * 画质增强的**强度档位**（超分算法本身不在这里，见 [EnhanceMode]）。
 *
 * 以前强度是"按放大倍数线性给 0..1"，1 倍以下也给一个基础锐化、2 倍就拉满。
 * 真机上这意味着：
 *  - **接近 1:1 的图（已经够清晰）也被锐化** → 白边、过锐、噪点更明显；
 *  - **3~4 倍放大的低清图**（720p 上 2608 高的屏）反而早早到顶，细节拉不开。
 *
 * 现在的规则（纯算术，[EnhanceTuningTest] 钉住）：
 *  - 放大倍数 < [BYPASS_UPSCALE] **整体旁路**：不放大算法、不锐化、不加抖动
 *    （这类图本来就不需要增强，旁路还省电）；
 *  - [BYPASS_UPSCALE] .. [FULL_UPSCALE] 之间用 smoothstep 平滑升档；
 *  - 到 [FULL_UPSCALE] 满档后不再增加（再猛就只剩伪影）；
 *  - 增强开启时附一个 **1 个 8bit LSB 的色带抑制抖动**（暗部/天空渐变断层）。
 */
internal object EnhanceTuning {

    /**
     * 低于这个倍数就旁路（只有"显示时被缩小"才旁路）。
     *
     * 原来是 1.15：**解码阶段**已经按屏幕像素把大图缩过一遍（见 BitmapUtils 的
     * target = 屏宽/屏高），所以 3024x4032 的照片解码出来就是 1200x2608，显示时
     * 恰好 1:1 —— 于是永远低于 1.15 被旁路，用户开开关什么也看不到。
     * 真机 A/B 证实：这类图 ON/OFF 两张截图逐像素完全一致。
     *
     * 现在放宽到 1.0：解码后仍要放大的（低清素材）和在 1:1 上显示的（源图被
     * 双线性缩过、纹理本来就是软的）都会增强；只有显示时被缩小（FIT 的横图等，
     * 尺度 < 1）才旁路。
     */
    const val BYPASS_UPSCALE = 1.0f

    /**
     * 放大到这个倍数，增强拉满。
     *
     * 2.2 是照这台机器的实际数据定的（1200x2608 屏）：
     * 1080p 竖屏素材 FILL 只放大 1.36x（轻度增强），720p 约 2.0x（接近满档），
     * 480p 及以下（3x+）直接满档。定成 3.0 会让 1080p 几乎不增强 —— 那反而
     * 违背了"低清要更清楚"的初衷。
     */
    const val FULL_UPSCALE = 2.2f

    /**
     * 没被旁路时的**最低档位**。
     *
     * 老曲线是纯 smoothstep：本机常见素材（3024x4032 的图解码成 1512x2016，在
     * 1200x2608 屏上放大约 1.29x）只拿到 5% 强度 —— 用户看到的就是"开关没区别"。
     * 真机 A/B 也证实了：开启后平均亮度 +9%，而高频细节占比反而 -1.4%。
     * 现在只要开始增强就至少给 35%，1x → 2.2x 之间再平滑升到满档。
     */
    const val MIN_STRENGTH = 0.35f

    /**
     * 视角上"没有真的被放大"的上界（1:1，容许一点点取整误差）。
     *
     * 这种图上跑 EASU + 降噪只会把纹理弄软（真机 A/B：开启后高频能量 -3.9%），
     * 所以这一档**不跑放大算法**，只走 shader 里的 5-tap unsharp（见 [NATIVE_SHARPNESS]）。
     */
    const val NATIVE_UPSCALE = 1.02f

    /**
     * 1:1 显示时的锐化量（乘在 shader 经典分支的 4 邻域 unsharp 上）。
     *
     * 解码阶段已经把 3024x4032 的照片缩到 1200x2608（双线性），纹理本来就是软的，
     * 这一档就是把这层"缩图造成的软"补回来。
     */
    const val NATIVE_SHARPNESS = 0.20f

    /** 满档时方向自适应放大的混合量（0.5 = 最多一半的沿边均值）。 */
    const val EDGE_DIRECTED_MAX = 0.5f

    /** 满档时亮度掩蔽局部对比的强度（0.35 = 克制，避免"塑料感"）。 */
    const val LOCAL_CONTRAST_MAX = 0.35f

    /** 满档时的去块强度（0.6 = 边界两侧各按 60% 的权重向均值靠拢）。 */
    const val DEBLOCK_MAX = 0.6f

    /** 满档时"边缘处锐化打几折"的上限（0.6 = 强边缘最多只保留 40% 锐化）。 */
    const val HALO_GUARD_MAX = 0.6f

    /** 满档时色度向平滑值回收的比例（0.45 = 保留 55% 的色度细节）。 */
    const val CHROMA_KEEP_MAX = 0.45f

    /** 色带抑制的抖动幅度：1 个 8bit 量化步长。 */
    const val DEBAND_AMPLITUDE = 1f / 255f

    /** 一套直接喂给 shader 的 uniform 值。 */
    data class Params(
        /** true = 完全旁路增强（uEnhanceMode 置 0、锐化 0、不抖动）。 */
        val bypass: Boolean,
        /** uEnhance：0..1，放大倍数的平滑档位。 */
        val enhancement: Float,
        /** uSharp：锐化量（0 = 一个像素都不动）。 */
        val sharpness: Float,
        /** uDeband：抖动幅度（0 = 关）。 */
        val deband: Float,
        /**
         * uChromaKeep：色度向"平滑值"回收的比例（0 = 只锐化亮度，不动色度）。
         * 放大越多，彩边越明显，回收越多 —— 细节不变、彩边变淡。
         */
        val chromaKeep: Float,
        /**
         * uDeblock：去块效应强度（0 = 关）。低码率视频的 8x8 马赛克边随放大倍数
         * 越明显，所以和档位一起走；只在视频 shader 里用。
         */
        val deblock: Float,
        /** uEdgeDirected：方向自适应放大的混合量（0 = 关）。 */
        val edgeDirected: Float,
        /** uLocalContrast：亮度掩蔽的局部对比 + 暗部提亮（0 = 关）。 */
        val localContrast: Float,
        /**
         * uHaloGuard：**高对比边缘上给锐化打折**的比例（0 = 不打折）。
         *
         * 这就是"运动自适应"的安全实现：画面一动，过锐的白边/描边会在相邻帧
         * 之间跳变，看着像在闪。这里不追帧间差（那要一张历史纹理 + 额外 FBO
         * 通道），而是按"局部边缘能量"给锐化打折 —— 静止的平坦区域满锐化，
         * 强边缘处收敛，闪烁和白边同时消失。
         */
        val haloGuard: Float,
    ) {
        companion object {
            val OFF = Params(
                bypass = true,
                enhancement = 0f,
                sharpness = 0f,
                deband = 0f,
                chromaKeep = 0f,
                deblock = 0f,
                edgeDirected = 0f,
                localContrast = 0f,
                haloGuard = 0f,
            )
        }
    }

    /**
     * 屏幕上这张图被放大多少倍（1.0 = 1:1，没有放大）。
     *
     * FILL/STRETCH 取长短边的较大放大倍数（覆盖整屏的那条边决定糊不糊），
     * FIT 取较小值（信箱边那条边不需要放大）。
     */
    fun upscaleFactor(
        sourceW: Float,
        sourceH: Float,
        screenW: Float,
        screenH: Float,
        scaleMode: ScaleMode,
    ): Float {
        if (sourceW <= 0f || sourceH <= 0f || screenW <= 0f || screenH <= 0f) return 1f
        val scaleX = screenW / sourceW
        val scaleY = screenH / sourceH
        return when (scaleMode) {
            ScaleMode.FIT -> minOf(scaleX, scaleY)
            ScaleMode.FILL, ScaleMode.STRETCH -> maxOf(scaleX, scaleY)
        }.coerceAtLeast(0f)
    }

    /**
     * 按放大倍数算出这一帧要用的强度。
     *
     * @param enhancementEnabled 用户的"清晰度增强"开关
     * @param sharpnessScale 用户的锐化系数（[ClarityMode.sharpnessScale]）
     * @param sourceAxesSwapped 源素材相对屏幕被转了 90°（图片 rotateCw／视频
     *   旋转元数据／引擎补转）：源的宽对应屏幕的高，比较前要换轴。
     */
    fun params(
        sourceW: Float,
        sourceH: Float,
        screenW: Float,
        screenH: Float,
        scaleMode: ScaleMode,
        enhancementEnabled: Boolean,
        sharpnessScale: Float,
        sourceAxesSwapped: Boolean = false,
    ): Params {
        if (!enhancementEnabled) return Params.OFF
        // 尺寸未知（元数据还没探到）时不增强：upscaleFactor 会退化返回 1f，和
        // "真的 1:1" 分不开，宁可这一帧不动。
        if (sourceW <= 0f || sourceH <= 0f || screenW <= 0f || screenH <= 0f) {
            return Params.OFF
        }
        // 素材相对屏幕转了 90° 时，源的宽对应屏幕的高：不换轴直接比会算错放大
        // 倍数（FIT 低估、FILL 高估），强度档位跟着失真（真机例子：1000x500 横
        // 图转竖放 FIT 实际 2.4x，不换轴只算出 1.2x，增强给不足一半）。
        val sw = if (sourceAxesSwapped) sourceH else sourceW
        val sh = if (sourceAxesSwapped) sourceW else sourceH
        val upscale = upscaleFactor(sw, sh, screenW, screenH, scaleMode)
        if (upscale < BYPASS_UPSCALE) return Params.OFF
        // 解码后正好 1:1（照片被解码阶段缩到屏宽/屏高）：不跑放大算法与降噪
        // （实测会把纹理弄得更软），只保留 5-tap 锐化。
        if (upscale <= NATIVE_UPSCALE) {
            return Params(
                bypass = false,
                enhancement = 0f,
                sharpness = sharpnessScale.coerceIn(0f, 2f) * NATIVE_SHARPNESS,
                // 1:1 不放大，就没有"放大把 8bit 台阶拉长"的色带问题，所以这里
                // **不加抖动**：否则等于给每张照片平白加一层 1LSB 噪声（旧版本旁路
                // 时是一个像素都不动的）。
                deband = 0f,
                // 经典分支会用 lumaOnlySharpen 把锐化限制在亮度上，色度按这个比例
                // 向原值回收：1:1 档取满档值（放大算法不参与，不需要按倍率缩）。
                chromaKeep = CHROMA_KEEP_MAX,
                deblock = 0f,
                edgeDirected = 0f,
                localContrast = 0f,
                haloGuard = 0f,
            )
        }
        val t = MIN_STRENGTH + (1f - MIN_STRENGTH) * smoothstep(
            (upscale - BYPASS_UPSCALE) / (FULL_UPSCALE - BYPASS_UPSCALE),
        )
        // 锐化：底子 0.13 起步，随放大倍数往上加（每多放大 1 倍 +0.10，最多 +0.30），
        // 与旧的观感一致，但**旁路时是 0**。
        val boost = minOf(upscale - 1f, 3f).coerceAtLeast(0f) * 0.10f
        // ② 按倍率收敛：放大 3.5 倍以上时 EASU 已经把边缘恢复得很硬，
        // 再线性加锐化只会出白边/描边（"糊"变成"脏"）。所以 3.5x 之后
        // 打 0.85 折，2.5x 以内保持原样。
        val ratioTrim = when {
            upscale <= 2.5f -> 1f
            upscale >= 3.5f -> 0.85f
            else -> 1f - (upscale - 2.5f) / 1.0f * 0.15f
        }
        // 底数 0.13 → 0.22：配合 35% 的最低档位，1.3x 这类"轻度放大"才真的看得出
        // 锐度变化（真机 A/B：细节占比由 -1.4% 转为正向）。
        val sharpness = sharpnessScale.coerceIn(0f, 2f) * (0.22f + boost) * ratioTrim
        return Params(
            bypass = false,
            enhancement = t,
            sharpness = sharpness,
            deband = DEBAND_AMPLITUDE,
            // 接近 1x 时几乎不回收，2.2x 满档时回收 45%：
            // 只剩"亮度细节"，彩边基本消失，但颜色本身不会被洗淡。
            chromaKeep = CHROMA_KEEP_MAX * t,
            // 接近 1x 时几乎不去块（本来也看不出），2.2x 满档给 0.6：
            // 足够压掉马赛克边，又不至于把细节一起磨平。
            deblock = DEBLOCK_MAX * t,
            edgeDirected = EDGE_DIRECTED_MAX * t,
            localContrast = LOCAL_CONTRAST_MAX * t,
            haloGuard = HALO_GUARD_MAX * t,
        )
    }

    private fun smoothstep(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
