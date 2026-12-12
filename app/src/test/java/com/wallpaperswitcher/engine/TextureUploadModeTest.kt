package com.wallpaperswitcher.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 纹理上传分支的选择：同尺寸才允许走 texSubImage2D。
 *
 * 这条判断在真机上的错误表现是「GIF 第一帧花屏 / 整张图黑」，所以规则在这里钉死：
 *  - 尺寸一致 → SUB_IMAGE（复用存储，只覆盖像素）
 *  - 尺寸不同 / 纹理还没存储 / 尺寸非正 → REDEFINE（texImage2D 重新定义）
 */
class TextureUploadModeTest {

    @Test
    fun `same size reuses the existing texture storage`() {
        assertEquals(TextureUploadMode.SUB_IMAGE, TextureUploadMode.forSize(1200, 2608, 1200, 2608))
        // 1x1 是合法尺寸，不能因为"太小"就判重定义
        assertEquals(TextureUploadMode.SUB_IMAGE, TextureUploadMode.forSize(1, 1, 1, 1))
    }

    @Test
    fun `a different gif frame size redefines the whole texture`() {
        // GIF 帧尺寸理论上恒定，但静态图 → GIF、GIF → 静态图的切换必须重定义，
        // 否则 subImage 只覆盖左上一块，剩下的像素是上一张图。
        assertEquals(TextureUploadMode.REDEFINE, TextureUploadMode.forSize(1080, 2400, 1200, 2608))
        assertEquals(TextureUploadMode.REDEFINE, TextureUploadMode.forSize(1201, 2608, 1200, 2608))
        assertEquals(TextureUploadMode.REDEFINE, TextureUploadMode.forSize(1200, 2609, 1200, 2608))
    }

    @Test
    fun `a texture without storage always redefines`() {
        // 0x0 = 刚 glGenTextures 出来 / EGL 上下文重建后的新纹理
        assertEquals(TextureUploadMode.REDEFINE, TextureUploadMode.forSize(1200, 2608, 0, 0))
        assertEquals(TextureUploadMode.REDEFINE, TextureUploadMode.forSize(1200, 2608, 1200, 0))
    }

    @Test
    fun `a degenerate frame size redefines instead of sub imaging`() {
        // 宽或高为 0 的帧不可能正确上传，交给重定义分支（那里同样会写 0 尺寸，
        // 下一次上传自然再重定义一次），而不是让 subImage 去写一个不存在的区域。
        assertEquals(TextureUploadMode.REDEFINE, TextureUploadMode.forSize(0, 2608, 0, 2608))
        assertEquals(TextureUploadMode.REDEFINE, TextureUploadMode.forSize(1200, 0, 1200, 0))
    }
}
