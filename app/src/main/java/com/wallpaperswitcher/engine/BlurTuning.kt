package com.wallpaperswitcher.engine

/**
 * 图片壁纸「柔化」（模糊）强度换算（纯算术，单测见 `BlurTuningTest`）。
 *
 * 设置里存的是 0–100 的整数，渲染层要的是「以屏幕像素为单位的半径」和「压暗系数」；
 * 换算是纯函数，才能在没有 GPU 的单测里钉住边界（0 = 完全关闭、100 = 上限、
 * 越界收敛而不是抛）。
 *
 * 半径曲线是**平方**的：0–50% 走"柔化"区间（0–10px），再往上才进入"背景虚化"
 * 区间（10–40px）。线性映射会让中段就糊成一片，平方曲线把细节留给了前半段。
 *
 * 两档实现（见 `WallpaperRenderer.maybeRenderHeavyBlur`）：
 *  - 半径 ≤ [LIGHT_RADIUS_PX]：单 pass 9-tap 采样，零额外显存；
 *  - 半径 > [LIGHT_RADIUS_PX]：分离高斯（H → V）走 FBO，全分辨率 + 迭代，
 *    视觉上可以到"背景虚化"级别。
 *
 * **采样步长必须远小于半径**：早先把 9-tap 的步长直接设成半径，等于在图像上
 * 每隔"半径"个像素取一个点再平均，中间像素被跳过 —— 画面上就是好几个错位的
 * 副本叠在一起（重影/梳状）。单 pass 的步长现在固定为 `半径 / 4`（9-tap 覆盖
 * ±4 步），并且只在半径 ≤ [LIGHT_RADIUS_PX] 时使用（步长 ≤ 0.5 像素，采样近似
 * 连续）；更大的半径全部交给 FBO 迭代，每轮步长 ≤ 1 像素。
 *
 * 与清晰度增强的关系：**允许叠加**。模糊在采样阶段完成，锐化在其后照常执行；
 * 只有超分放大算法在模糊开启时让位（单 pass 无法在按源纹素做超分采样的同时
 * 再对邻域做高斯）。
 */
internal object BlurTuning {

    /**
     * 强度 100 对应的模糊半径（屏幕像素）。
     *
     * 从 40 提到 60：用户反馈"再糊一点"。整条曲线同比放大 1.5 倍，
     * 每个档位都比之前更糊（50% 从 10px 变成 15px）。
     */
    const val MAX_RADIUS_PX = 60f

    /**
     * 单 pass 路径能覆盖的最大半径；超过它就走 FBO 迭代。
     *
     * 从 6px 降到 2px：单 pass 的 9-tap 步长是 `半径 / 4`，半径 6px 时步长
     * 1.5px 已经会让高频细节"梳开"；2px 时步长 0.5px，采样近似连续。
     */
    const val LIGHT_RADIUS_PX = 2f

    /** 设置里强度的取值范围上界。 */
    const val MAX_STRENGTH = 100

    /** 0–100 → 0–[MAX_RADIUS_PX]（平方曲线）；越界值收敛，不抛。 */
    fun radiusPx(strength: Int): Float {
        val t = strength.coerceIn(0, MAX_STRENGTH) / MAX_STRENGTH.toFloat()
        return MAX_RADIUS_PX * t * t
    }

    /**
     * 这个半径是否需要两遍分离高斯（FBO）。
     *
     * 单 pass 的 9-tap 在半径超过 [LIGHT_RADIUS_PX] 时会露出方形采样伪影，
     * 更大的半径必须换实现。
     */
    fun needsTwoPass(radiusPx: Float): Boolean = radiusPx > LIGHT_RADIUS_PX + 0.01f

    /** 这个强度下模糊是否真的生效（0 = 关）。 */
    fun isActive(strength: Int): Boolean = strength.coerceIn(0, MAX_STRENGTH) > 0
}
