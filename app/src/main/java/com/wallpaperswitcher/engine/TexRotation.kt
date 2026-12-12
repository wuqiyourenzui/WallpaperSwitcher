package com.wallpaperswitcher.engine

/**
 * 视频"补转 90°"用的纹理空间旋转矩阵。
 *
 * ## 为什么需要单独抽出来
 *
 * 图片/GIF 是在 CPU 上把位图转 90°（`Canvas.rotate(90f)`），而视频不能重编码，
 * 只能在着色器里对**采样坐标**做旋转（`EXTRA × surfaceTexture 矩阵`）。两者
 * 方向语义必须一致：用户在设置里选"顺时针"，静态图片顺时针，视频也得顺时针。
 *
 * ## 关键坑：纹理 v 轴朝上，屏幕 y 轴朝下
 *
 * 绘制用的 quad 是"左下角对应 uv=(0,0)"（见 [WallpaperGeometry.computeVideoQuad]），
 * 也就是纹理坐标的 v 随屏幕上移而增大。于是在**纹理空间**里写顺时针旋转，
 * 屏幕上看到的是**逆时针** —— 两者差 180°，正是"视频倒转 180°"这个 bug 的来源：
 * 旧代码把两组矩阵按屏幕方向命名（CW/CCW），实际效果正好相反。
 *
 * 约定（屏幕空间，u 向右、v 向上）：
 *  - 顺时针 90°：内容的上边缘落到屏幕右边缘 → T(u,v) = (1 - v, u)
 *  - 逆时针 90°：内容的上边缘落到屏幕左边缘 → T(u,v) = (v, 1 - u)
 *
 * 矩阵是列主序（OpenGL 约定），只用到左上 2×2 与平移列。
 */
internal object TexRotation {

    /** 顺时针 90°（屏幕观感）：T(u,v) = (1 - v, u)。 */
    private val CLOCKWISE = floatArrayOf(
        0f, 1f, 0f, 0f,
        -1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        1f, 0f, 0f, 1f,
    )

    /** 逆时针 90°（屏幕观感）：T(u,v) = (v, 1 - u)。 */
    private val COUNTER_CLOCKWISE = floatArrayOf(
        0f, -1f, 0f, 0f,
        1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
    )

    /** 着色器要乘在 surfaceTexture 矩阵**左边**的那一组。 */
    fun matrix(clockwise: Boolean): FloatArray =
        if (clockwise) CLOCKWISE else COUNTER_CLOCKWISE

    /**
     * 把补转合成到**平台矩阵的左边**：`out = platform × rotation`。
     *
     * 顺序就是这个 bug 的全部。补转要作用在 **quad 自己的 uv 空间**里，然后由
     * `SurfaceTexture.getTransformMatrix()` 把 uv 映射到真正的纹理坐标 ——
     * 那个平台矩阵可能带 v 轴翻转、裁剪、缩放。
     *
     * 反过来写成 `rotation × platform`（旧代码）等于把旋转放进**纹理空间**：
     * 平台矩阵里只要有翻转，共轭后旋转方向就反成 180°（`M⁻¹ R M = R⁻¹`）。
     * 真机表现就是"设置里选逆时针，横屏视频却顺时针躺过去 / 上下颠倒"。
     */
    fun compose(platform: FloatArray, clockwise: Boolean, out: FloatArray = FloatArray(16)): FloatArray {
        val r = matrix(clockwise)
        for (col in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) sum += platform[k * 4 + row] * r[col * 4 + k]
                out[col * 4 + row] = sum
            }
        }
        return out
    }

    /**
     * 屏幕坐标 (u,v) 会采样到纹理的哪个位置（即着色器实际做的事，v 轴朝上）。
     * 供单测与排查用。
     */
    fun textureOf(clockwise: Boolean, u: Float, v: Float): FloatArray {
        val m = matrix(clockwise)
        return floatArrayOf(
            m[0] * u + m[4] * v + m[12],
            m[1] * u + m[5] * v + m[13],
        )
    }

    /**
     * 纹理上的某一点会出现在屏幕的哪个位置（[textureOf] 的逆，单测用它验证方向）。
     *
     * @param tu 纹理横向坐标，0 = 左
     * @param tv 纹理纵向坐标，1 = 上（与 quad 的 uv 约定一致）
     */
    fun screenOf(clockwise: Boolean, tu: Float, tv: Float): FloatArray =
        if (clockwise) {
            // T(u,v) = (1 - v, u)  ⇒  u = tv, v = 1 - tu
            floatArrayOf(tv, 1f - tu)
        } else {
            // T(u,v) = (v, 1 - u)  ⇒  u = 1 - tv, v = tu
            floatArrayOf(1f - tv, tu)
        }
}
