package com.wallpaperswitcher.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.wallpaperswitcher.R

/**
 * 视频"全屏播放"的公共实现（订阅视频与网盘/WebDAV 视频共用）。
 *
 * 为什么需要它：两处播放器都是把 `PlayerView` 放在页面里的一个 Box 里，
 * 画面永远只有那一块大小 —— 竖屏时上下黑边、也不能横过来看。
 *
 * 做法：
 *  - 全屏时用一个**不占平台默认宽度**的 Dialog 铺满整屏，背景纯黑；
 *  - 把宿主 Activity 切成横屏（`SENSOR_LANDSCAPE`，可反向横屏），
 *    退出时恢复原来的方向；
 *  - 隐藏状态栏/导航栏（沉浸式），下滑可临时唤出；
 *  - 退出路径：右上角按钮、返回键（Dialog 的 onDismissRequest）。
 *
 * 播放器实例由调用方持有，这里只负责"把画面放到更大的容器里"。
 */
@Composable
fun VideoFullscreenOverlay(
    onExit: () -> Unit,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    // 进入：横屏 + 沉浸式；退出：原样恢复（包括原本就是横屏的情况）。
    DisposableEffect(Unit) {
        val activity = context.findHostActivity()
        val previousOrientation = activity?.requestedOrientation
        val controller = activity?.let {
            WindowCompat.getInsetsController(it.window, it.window.decorView)
        }
        try {
            // MainActivity 已在 manifest 里声明 configChanges="orientation|screenSize|…"，
            // 所以这次转屏**不会重建 Activity**（重建正是上一版"点了全屏就退回主界面"的原因）。
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } catch (_: Throwable) {
            // 有些 ROM 在分屏/固定方向下会抛：不转屏也照样铺满窗口（下面 Dialog 全屏）。
        }
        try {
            controller?.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        } catch (_: Throwable) {
        }
        onDispose {
            try {
                controller?.show(WindowInsetsCompat.Type.systemBars())
                activity?.requestedOrientation = previousOrientation
                    ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            } catch (_: Throwable) {
            }
        }
    }
    Dialog(
        onDismissRequest = onExit,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        // 把 Dialog 的**窗口**显式撑满并贴左上。
        //
        // 只依赖 `usePlatformDefaultWidth = false` 是不够的：MIUI 上这个窗口
        // 仍然会按内容尺寸 wrap 并贴底/居中，结果是"视频跑到下面、上面大片黑"。
        val dialogView = androidx.compose.ui.platform.LocalView.current
        DisposableEffect(dialogView) {
            val window = (dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
            if (window != null) {
                window.setLayout(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                )
                window.setGravity(android.view.Gravity.TOP or android.view.Gravity.START)
                window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0xFF000000.toInt()))
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            }
            onDispose { }
        }
        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            content()
            TextButton(
                onClick = onExit,
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
            ) {
                Text(stringResource(R.string.video_exit_fullscreen), color = Color.White)
            }
        }
    }
}

/** 从 Compose 的 Context 里找宿主 Activity（Dialog/ContextWrapper 情况下逐层向上）。 */
internal fun Context.findHostActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}
