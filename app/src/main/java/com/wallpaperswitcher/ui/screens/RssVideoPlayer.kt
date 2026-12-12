package com.wallpaperswitcher.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.wallpaperswitcher.R
import com.wallpaperswitcher.engine.RssHttp

/**
 * 订阅源视频播放的清晰度封顶：1080p。再高的档位（源的清单里常见 4K）在手机上和
 * 这类 CDN 上只会让播放一直卡在缓冲，画质收益也看不出来。
 */
private const val MAX_VIDEO_WIDTH = 1920
private const val MAX_VIDEO_HEIGHT = 1080

/**
 * 阅读-style video playback: Media3/ExoPlayer handles plain mp4 **and** HLS
 * (`media3-exoplayer-hls` is on the classpath), and the data source carries the
 * source's Referer / UA / Cookie so signed CDNs serve the stream.
 *
 * `@OptIn(UnstableApi::class)`：`PlayerView` 属于 Media3 的 unstable API，
 * 不标注时 lint 直接把它当**错误**（NewApi/UnsafeOptInUsageError），会让
 * `:app:lintDebug` 失败。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun RssVideoPlayer(
    url: String,
    headers: Map<String, String>,
    modifier: Modifier = Modifier,
    /**
     * 变化时重建播放器。重试同一地址（签名过期后重抓）时地址字符串可能一模一样，
     * 只按 [url] 记忆会复用那个已经报错的实例。
     */
    mediaKey: Int = 0,
    /** 播放失败时回调（调用方决定重抓正文还是就此作罢）。 */
    onError: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val player = remember(url, mediaKey) {
        val dataSource = DefaultHttpDataSource.Factory()
            .setUserAgent(RssHttp.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(60_000)
            .setDefaultRequestProperties(headers)
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            // 起播门槛调小：ExoPlayer 默认要攒够 2.5 秒的片子才开画（重缓冲后要 5 秒），
            // 这类小站点/慢 CDN 上就是"点了视频先黑几秒"。500ms 起播，
            // 卡了再补缓冲（宁可偶尔停顿，也不要一开始就干等）。
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        2_000,   // minBufferMs
                        8_000,   // maxBufferMs
                        500,     // bufferForPlaybackMs：攒够就能出第一帧
                        800,     // bufferForPlaybackAfterRebufferMs
                    )
                    .setPrioritizeTimeOverSizeThresholds(true)
                    .build()
            )
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        // Logged so a playback failure can be diagnosed later.
                        com.wallpaperswitcher.util.AppLog.w(
                            "RssVideo",
                            "playback failed: ${error.errorCodeName}: " +
                                "${error.message?.take(160).orEmpty()} ($url)"
                        )
                        onError?.invoke(error.errorCodeName)
                    }
                })
                setMediaItem(MediaItem.fromUri(url))
                // 不封顶的话 ExoPlayer 会一直挑清单里最高那档（源通常给 1080），
                // 带宽跟不上就一直转圈（真机实测 1080 档在这条网络上填不满缓冲）。
                // 封到 1080 让它在 720/480 里自适应，和阅读里播放器的行为一致。
                trackSelectionParameters = trackSelectionParameters
                    .buildUpon()
                    .setMaxVideoSize(MAX_VIDEO_WIDTH, MAX_VIDEO_HEIGHT)
                    .build()
                prepare()
                playWhenReady = true
            }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    // 全屏状态：true 时把同一个播放器实例放进全屏 Dialog（横屏 + 沉浸式）。
    var fullscreen by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        if (!fullscreen) {
            RssPlayerSurface(player, Modifier.fillMaxSize())
        }
        // 全屏按钮：**右上角**（右下角会压住播放器底部控制条）。
        if (!fullscreen) {
            TextButton(
                onClick = { fullscreen = true },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.35f), RoundedCornerShape(8.dp)),
            ) {
                Text(
                    text = stringResource(R.string.video_fullscreen),
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
    if (fullscreen) {
        com.wallpaperswitcher.ui.screens.VideoFullscreenOverlay(
            onExit = { fullscreen = false },
        ) {
            RssPlayerSurface(player, Modifier.fillMaxSize())
        }
    }
}

/** PlayerView 的薄封装：全屏与内嵌两处都用它，保证控件设置一致。 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun RssPlayerSurface(
    player: androidx.media3.exoplayer.ExoPlayer,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            (android.view.LayoutInflater.from(ctx).inflate(
                R.layout.view_player_texture,
                android.widget.FrameLayout(ctx),
                false,
            ) as PlayerView).apply {
                this.player = player
                useController = true
            }
        },
        onRelease = { view -> view.player = null },
    )
}
