package com.wallpaperswitcher.engine

/**
 * 静态图 / GIF 帧上传到 `gl.imageTexId` 时该用哪种 GL 调用。
 *
 * ## 为什么需要它
 *
 * 整条图片管线里向纹理写像素只有一个入口（`WallpaperRenderer.renderImage`），
 * 它同时服务静态图（每次切换一帧）和 GIF（每个帧延时一帧，20~30fps）。
 *
 * 旧代码一律 `GLUtils.texImage2D`，而 `glTexImage2D` 的语义是**重新定义纹理
 * 图像**：驱动按新尺寸重新分配存储再整块拷贝。静态图无所谓，GIF 就是每帧
 * 重分配一次整屏纹理（1200x2608 约 12.5 MB），白白多出「分配 + 重定义」。
 *
 * 尺寸没变时正确做法是 `glTexSubImage2D`：保留已有存储，只覆盖像素。
 * 判定就是下面这个纯函数 —— 拿出来单测，因为真机上选错分支的表现是
 * 「一帧花屏 / 整张图黑」，靠肉眼回归代价太高。
 */
internal object TextureUploadMode {

    /** 纹理里还没有同尺寸存储：只能 texImage2D 重新定义。 */
    const val REDEFINE = 0

    /** 纹理存储尺寸与这一帧一致：可以 texSubImage2D 只覆盖像素。 */
    const val SUB_IMAGE = 1

    /**
     * @param newW / [newH] 这一帧的像素尺寸
     * @param texW / [texH] 纹理里现有存储的尺寸（0 = 没有存储，刚 gen 出来的纹理）
     * @return [REDEFINE] 或 [SUB_IMAGE]
     *
     * 任一尺寸非正都判 [REDEFINE]：宽或高为 0 的纹理没法用 subImage 表达，
     * 而 `texW/texH` 为 0 就是「新纹理 / 上下文重建后」的状态。
     */
    fun forSize(newW: Int, newH: Int, texW: Int, texH: Int): Int =
        if (newW > 0 && newH > 0 && newW == texW && newH == texH) SUB_IMAGE else REDEFINE
}
