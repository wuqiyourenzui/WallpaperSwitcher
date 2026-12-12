package com.wallpaperswitcher.wallpaper

import android.opengl.GLES20
import com.wallpaperswitcher.util.AppLog

/**
 * 图片壁纸的「重模糊」（背景虚化）：分离高斯（H → V），走 FBO。
 *
 * 为什么单独一个类：FBO 与纹理的生命周期必须跟 **EGL 上下文**绑定 —— 上下文
 * 一旦重建（`onContextRecreated`），纹理名与 framebuffer 名全部失效，渲染器
 * 必须能一次性把它们扔掉并按新尺寸重建。
 *
 * ## 分辨率：**全屏 1:1**（这里踩过坑）
 *
 * 早先版本把 FBO 建成半分辨率（screen/2）来省显存。结果真机截图里出现了
 * **边缘处的竖条纹**：第一遍 pass 是"点采样降采样"（每 2×2 只取到 1 个像素），
 * 原图的高频纹理（布料、皮肤、光斑）在降采样时走样成摩尔纹，再被放大到全屏
 * 就是一条条竖向条纹。要么先做 box 降采样，要么干脆不降 —— 后者更简单，
 * 而且在"只在切图/重绘时跑一次"的图片场景里，显存（两张 RGBA8 ≈ 25 MB）
 * 换正确性是划算的。
 *
 * ## 采样密度：每步 ≤ [MAX_STEP_PX] 像素 + 多轮迭代
 *
 * 9-tap 的采样点只落在 ±1、±2、±3、±4 步上，步长一大就等于"跳着取点"，
 * 中间像素被丢掉，画面上会看到好几个错位的副本（重影/梳状）—— 真机实测
 * 40% 强度就能看出来。这里把步长压到 **≤ 1 像素**（采样近似连续），用
 * H+V 迭代逼近目标半径：每轮覆盖 `step×4`，最多 [MAX_ROUNDS] 轮
 * （1px × 4 × 15 = 60px）。图片只画一次，多跑几轮只是几十毫秒。
 *
 * 只用渲染线程访问（渲染器的所有绘制都在同一个 Handler 线程）。
 */
internal class BlurPass(private val tag: String) {

    private companion object {
        /**
         * 单次 pass 的最大采样步长（屏幕像素）。
         *
         * 1px：9-tap 的采样点落在 1/2/3/4 像素处，视觉上等价于连续高斯；
         * 再大就会出现"跳采样"造成的重影。
         */
        const val MAX_STEP_PX = 1f

        /** 9-tap 覆盖 ±4 步。 */
        const val TAPS_HALF = 4f

        /** 最多迭代几轮 H+V（1px × 4 × 15 = 60px，覆盖 [40→60] 的半径上限）。 */
        const val MAX_ROUNDS = 15
    }

    private var fboA = 0
    private var fboB = 0
    private var texA = 0
    private var texB = 0
    private var width = 0
    private var height = 0

    /** FBO 与纹理都建好、可以拿来渲染。 */
    val isReady: Boolean
        get() = fboA != 0 && fboB != 0 && texA != 0 && texB != 0

    /**
     * 把 [sourceTexId] 按 [radiusPx] 做分离高斯，返回模糊后的纹理 id。
     *
     * @param radiusPx 以**屏幕像素**为单位的模糊半径（渲染器传 `BlurTuning` 算好的值）
     * @return 模糊纹理 id；`0` 表示失败（程序/显存/FBO 不可用），调用方继续用原纹理
     */
    fun render(
        gl: GlResources,
        sourceTexId: Int,
        radiusPx: Float,
        screenW: Int,
        screenH: Int,
    ): Int {
        if (sourceTexId == 0 || radiusPx <= 0f) return 0
        if (gl.blurProgram == 0) return 0
        if (screenW <= 0 || screenH <= 0) return 0
        if (!ensure(screenW, screenH)) return 0
        val buffer = gl.backgroundBuffer ?: return 0

        GLES20.glUseProgram(gl.blurProgram)
        GLES20.glUniformMatrix4fv(gl.blurTexMatLoc, 1, false, gl.imageTexMatrix, 0)
        buffer.position(0)
        GLES20.glEnableVertexAttribArray(gl.blurPosLoc)
        GLES20.glVertexAttribPointer(gl.blurPosLoc, 2, GLES20.GL_FLOAT, false, 16, buffer)
        buffer.position(2)
        GLES20.glEnableVertexAttribArray(gl.blurTexCoordLoc)
        GLES20.glVertexAttribPointer(gl.blurTexCoordLoc, 2, GLES20.GL_FLOAT, false, 16, buffer)
        GLES20.glUniform1i(gl.blurTexLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)

        var src = sourceTexId
        var remaining = radiusPx
        var rounds = 0
        // 迭代 H+V：每轮把步长压在 MAX_STEP_PX 以内，多跑几轮凑够半径。
        // 永远"写 A 读 src、写 B 读 A"，不存在同一张纹理同时读写的反馈循环。
        while (remaining > 0.5f && rounds < MAX_ROUNDS) {
            val step = (remaining / TAPS_HALF).coerceIn(0.5f, MAX_STEP_PX)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboA)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, src)
            GLES20.glUniform2f(gl.blurStepLoc, step / width, 0f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboB)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texA)
            GLES20.glUniform2f(gl.blurStepLoc, 0f, step / height)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            src = texB
            remaining -= step * TAPS_HALF
            rounds++
        }

        // 回到窗口 framebuffer，视口恢复成屏幕尺寸（调用方接下来的绘制要用）。
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, screenW, screenH)
        return src
    }

    /**
     * 确保两张纹理 + 两个 FBO 存在且尺寸正确。
     *
     * 返回 false 时调用方退回单 pass 模糊（宁可糊得轻一点，也不能黑屏）。
     */
    private fun ensure(screenW: Int, screenH: Int): Boolean {
        if (isReady && screenW == width && screenH == height) return true
        release()

        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        texA = textures[0]
        texB = textures[1]
        for (t in textures) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, screenW, screenH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        val framebuffers = IntArray(2)
        GLES20.glGenFramebuffers(2, framebuffers, 0)
        fboA = framebuffers[0]
        fboB = framebuffers[1]
        for (i in 0..1) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffers[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                if (i == 0) texA else texB,
                0,
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                AppLog.w(tag, "blur FBO incomplete (status=$status); falling back to single pass")
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                release()
                return false
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        width = screenW
        height = screenH
        return true
    }

    /** 上下文重建 / 渲染器释放时调用：GL 对象全部失效，只需把名字清零。 */
    fun release() {
        if (fboA != 0 || fboB != 0) {
            GLES20.glDeleteFramebuffers(2, intArrayOf(fboA, fboB), 0)
        }
        if (texA != 0 || texB != 0) {
            GLES20.glDeleteTextures(2, intArrayOf(texA, texB), 0)
        }
        fboA = 0
        fboB = 0
        texA = 0
        texB = 0
        width = 0
        height = 0
    }
}
