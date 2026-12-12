package com.wallpaperswitcher.engine

import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * HDR→SDR 的开关判断。这里最怕的是**重复 tonemap**：
 * 硬件解码器经常自己已经把 HDR 转成 SDR 了，这时再套一次 PQ 曲线只会把画面压暗。
 * 所以判据只认"解码器输出"的传输特性。
 */
class VideoColorTonemapTest {

    @Test
    fun `decoder still outputting PQ needs tonemap 1`() {
        assertEquals(1, VideoColor.tonemapModeForOutput(MediaFormat.COLOR_TRANSFER_ST2084))
    }

    @Test
    fun `decoder still outputting HLG needs tonemap 2`() {
        assertEquals(2, VideoColor.tonemapModeForOutput(MediaFormat.COLOR_TRANSFER_HLG))
    }

    @Test
    fun `decoder already tone mapped to SDR means no tonemap`() {
        assertEquals(0, VideoColor.tonemapModeForOutput(MediaFormat.COLOR_TRANSFER_SDR_VIDEO))
    }

    @Test
    fun `unknown or missing transfer is left alone`() {
        // 0 = 键不存在 / 未定义：按最保守的处理，不动画面。
        assertEquals(0, VideoColor.tonemapModeForOutput(0))
        assertEquals(0, VideoColor.tonemapModeForOutput(MediaFormat.COLOR_TRANSFER_LINEAR))
    }

    @Test
    fun `source metadata still flags HDR for the log`() {
        // 片源侧的告警逻辑不变（只用于日志）。
        assertEquals(
            true,
            VideoColor.needsToneMapping(
                MediaFormat.COLOR_STANDARD_BT2020,
                MediaFormat.COLOR_TRANSFER_ST2084,
            ),
        )
    }
}
