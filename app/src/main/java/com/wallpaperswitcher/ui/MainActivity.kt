package com.wallpaperswitcher.ui

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wallpaperswitcher.util.AppLog
import com.wallpaperswitcher.wallpaper.FloatingSwitchButton
import com.wallpaperswitcher.wallpaper.LiveWallpaperService
import com.wallpaperswitcher.service.WallpaperSwitchService
import com.wallpaperswitcher.ui.theme.WallpaperSwitcherTheme
import com.wallpaperswitcher.ui.theme.ThemeMode
import com.wallpaperswitcher.viewmodel.WallpaperViewModel

class MainActivity : ComponentActivity() {

    /**
     * A pending 分享入库 payload (ACTION_SEND / ACTION_SEND_MULTIPLE). Read by
     * the composition and cleared once [WallpaperSwitcherApp] has taken it.
     */
    private val sharePayload = mutableStateOf<SharePayload?>(null)

    /**
     * Apply the chosen UI language to this Activity's resources (see [AppLocale]).
     * A language change recreates the Activity, so this runs again with the new
     * tag - no CompositionLocal overrides, which is what broke
     * `rememberLauncherForActivityResult` (see AppLocale's doc).
     */
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only on a cold start: a configuration change / process restore must
        // not re-open the dialog for an intent that was already handled.
        if (savedInstanceState == null) {
            sharePayload.value = parseShareIntent(intent)
        }

        // 帧耗时诊断（仅 debug 构建）：这里绑定输出文件，onStart/onStop 开关采样。
        // 汇总落在 Android/data/<包名>/files/framestats.log —— 本机读不到 logcat 里的
        // 第三方日志，落文件才能事后核对（见 FrameJank 的注释）。
        com.wallpaperswitcher.util.FrameJank.install(applicationContext)
        setContent {
            val vm: WallpaperViewModel = viewModel()
            val themeColor by vm.themeColor.collectAsStateWithLifecycle()
            val themeMode by vm.themeMode.collectAsStateWithLifecycle()

            // Ask for the notification permission on Android 13+: the timer is
            // a foreground service and its notification is the only visible
            // sign that automatic switching is running.
            val notificationPermissionLauncher =
                androidx.activity.compose.rememberLauncherForActivityResult(
                    androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
                ) { }
            androidx.compose.runtime.LaunchedEffect(Unit) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        this@MainActivity, android.Manifest.permission.POST_NOTIFICATIONS
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermissionLauncher.launch(
                        android.Manifest.permission.POST_NOTIFICATIONS
                    )
                }
            }

            // NOTE: the "engine is not running" warning is shown by the home
            // screen as a permanent card (it re-reads the engine state on every
            // ON_RESUME). A second Toast here only duplicated the same message
            // right on top of it.
            // "system" follows the phone, "light"/"dark" force one mode (see
            // ThemeMode). Anything else falls back to following the system.
            // Language first: everything inside (including the theme's own
            // string lookups) resolves against the chosen locale.
            WallpaperSwitcherTheme(
                darkTheme = ThemeMode.from(themeMode).isDark(),
                themeColorHex = themeColor
            ) {
                // Miuix 主题套在 Surface 外层：底栏等已迁移的 Miuix 组件从这里取
                // 自己的配色，未迁移的 Material3 组件继续用外层主题，两者共存。
                com.wallpaperswitcher.ui.theme.HiMiuixTheme(
                    darkTheme = ThemeMode.from(themeMode).isDark(),
                    accentHex = themeColor,
                ) {
                    // 卡片底色跟随当前壁纸：色值由 ViewModel 采样后提供，
                    // 取不到（视频 / 黑白图）时保持主题色。
                    val cardTint by vm.cardTint.collectAsStateWithLifecycle()
                    androidx.compose.runtime.CompositionLocalProvider(
                        com.wallpaperswitcher.ui.theme.LocalCardTint provides
                            cardTint.takeIf { it != 0 }?.let {
                                androidx.compose.ui.graphics.Color(it)
                            },
                    ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        // 页面底色跟随 Miuix 的 background（浅灰）：卡片是纯白，
                        // 这样卡片才有"浮起来"的层次（见 GroupCard / SettingsSection）。
                        color = top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.background
                    ) {
                        WallpaperSwitcherApp(
                            viewModel = vm,
                            sharePayload = sharePayload.value,
                            onShareHandled = { sharePayload.value = null },
                        )
                    }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseShareIntent(intent)?.let { sharePayload.value = it }
    }

    /**
     * Extracts the one payload kind the app understands. ACTION_SEND carries
     * either text (subscription URL) or one stream; SEND_MULTIPLE carries a
     * list. Unknown / empty payloads return null and are ignored.
     */
    private fun parseShareIntent(intent: Intent?): SharePayload? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                if (intent.type.orEmpty().startsWith("text/")) {
                    intent.getStringExtra(Intent.EXTRA_TEXT)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { SharePayload.Link(it) }
                } else {
                    val uri = androidx.core.content.IntentCompat
                        .getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                        ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                    uri?.let { SharePayload.Media(listOf(it)) }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = androidx.core.content.IntentCompat
                    .getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.let { clip ->
                        (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                    }
                uris?.takeIf { it.isNotEmpty() }?.let { SharePayload.Media(it) }
            }
            else -> null
        }
    }

    override fun onResume() {
        super.onResume()
        // Android 15+ can stop long-running foreground services in the
        // background. Self-heal the timer whenever the app is brought back to
        // the foreground (and on every app launch).
        WallpaperSwitchService.ensureRunning(this)
        // Hide the floating button the moment the app opens, so it never lingers
        // over the UI during the window transition.
        //
        // Two paths on purpose: the direct one works even when no wallpaper
        // engine is alive (the button is process-wide and outlives an engine
        // restart, so asking the engine used to leave it on screen), and the
        // engine one also re-evaluates its own bookkeeping.
        FloatingSwitchButton.hideShared()
        LiveWallpaperService.dismissFloatingButtonIfAny()
        // 这里再置一次"应用在前台"：有的 ROM 用"上滑手势 → 又滑回来"时
        // 不一定重新走 onStart，但 onResume 一定会来。少了这一句，引擎侧那个
        // 前台标志会停在 false，悬浮按钮的看门狗就可能把按钮放到本应用界面上
        // （用户报告："上滑不退出应用、悬钮不消失"）。
        LiveWallpaperService.setAppForeground(true)
        // Re-evaluate the floating button (e.g. right after the user granted
        // the overlay permission in system settings) so it appears without
        // having to leave and re-enter the desktop.
        LiveWallpaperService.refreshFloatingButtonIfAny()
    }

    override fun onStart() {
        super.onStart()
        // Back in front of the user: a pending "drop the thumbnails" timer (see
        // onStop) must not fire while the grid is on screen.
        (application as? com.wallpaperswitcher.WallpaperSwitcherApp)
            ?.cancelThumbnailCacheTrim()
        // Earliest chance to get the overlay out of the way: onStart runs before
        // the activity window is drawn, so hiding here removes the button before
        // the user ever sees it over the UI (the engine's visibility callback
        // only arrives after the window animation).
        AppLog.d(TAG, "onStart: hiding the floating button")
        FloatingSwitchButton.hideShared()
        // Tell the wallpaper engine our UI is in front RIGHT NOW: its own
        // visibility callback lags behind the window animation, so without this
        // the video's audio kept playing (and the floating button kept showing)
        // for a moment after the app opened. Also keeps the decode/render work
        // paused while the app covers the wallpaper.
        LiveWallpaperService.setAppForeground(true)
        // 同一件事的**进程级**版本：悬浮按钮的看门狗读的是 AppForegroundGate，
        // 别让它 4 秒后过期（见 appForegroundKeepAlive）。
        markAppForeground()
        appForegroundHandler.removeCallbacks(appForegroundKeepAlive)
        appForegroundHandler.postDelayed(appForegroundKeepAlive, APP_FOREGROUND_REFRESH_MS)
        // 帧耗时采样（见 FrameJank，release 里是空操作）。
        // 用 decorView.post 而不是直接 attach：onStart 时窗口可能还没 attach 到
        // WindowManager，addOnFrameMetricsAvailableListener 会抛异常并被吞掉 ——
        // 结果就是"一条采样都没有"，比报错更难查。
        window.decorView.post { com.wallpaperswitcher.util.FrameJank.attach(window) }
    }

    override fun onStop() {
        super.onStop()
        // onPause 已经解除过；这里只是**停掉续期循环**，防止 Activity 被
        // 系统直接 stop（没走 onPause）时定时器还在给闸门续期。
        appForegroundHandler.removeCallbacks(appForegroundKeepAlive)
        // 帧耗时采样随窗口离开前台结束（见 FrameJank，release 里是空操作）。
        com.wallpaperswitcher.util.FrameJank.detach()
        // The app keeps running in the background for the wallpaper timers, and
        // its decoded thumbnails used to stay cached the whole time (measured
        // 92-115MB with the launcher in front). Drop them a minute after the UI
        // disappears - cancelled in onStart() if the user comes straight back.
        (application as? com.wallpaperswitcher.WallpaperSwitcherApp)
            ?.scheduleThumbnailCacheTrim()
    }

    /**
     * The UI lost the foreground: the wallpaper is in front again as soon as the
     * next screen (the launcher) takes over, and that happens BEFORE [onStop].
     *
     * Measured on the Redmi tablet: `onStop` arrived **1104ms** after HOME (it
     * waits for the app's exit animation), so flipping the engine's
     * app-foreground flag there left the video frozen - or black on a freshly
     * created engine - for that whole second before playback resumed
     * (reports: 「设置视频为壁纸后，返回桌面要黑屏一会才开始播放」、
     * 「进入壁纸软件后，再退出，视频会卡一下再播放」). onPause fires with the
     * transition itself (~50ms), so the decode/audio resume together with the
     * launcher animation instead of after it.
     */
    override fun onPause() {
        super.onPause()
        AppLog.d(TAG, "onPause: UI left the foreground")
        LiveWallpaperService.setAppForeground(false)
        // 闸门同样要在**过场这一拍**解除（onStop 会晚 1 秒多），否则回到桌面后
        // 悬浮按钮要等闸门自然过期才回来。
        releaseAppForeground()
        // The desktop timer idles after its one switch while the app is in the
        // foreground (see the app-foreground gate in WallpaperSwitchService):
        // wake it now so the desktop resumes its normal interval immediately
        // instead of waiting for the loop's fallback re-check.
        WallpaperSwitchService.poke(this)
    }

    /**
     * 「本应用 UI 在前台」闸门的续期器。
     *
     * [com.wallpaperswitcher.engine.AppForegroundGate] 是一个**带时限**的闸门
     * （4 秒），而这个项目的重构里 `mark()` 曾经一个调用点都没有 —— 闸门永远是
     * false，悬浮按钮在应用界面里是否消失就只剩 UsageStats 一条路，而那条路在
     * "从桌面切回应用"时会沿用缓存里的 launcher，于是按钮一直盖在界面上
     * （用户报告：应用没完全退出，再进来悬钮一直出现）。
     *
     * onStart 里起、onStop 里停，每 2 秒续一次（闸门 4 秒，留一半余量）：只要
     * 界面在前台，闸门就不会过期。
     */
    private val appForegroundHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val appForegroundKeepAlive = object : Runnable {
        override fun run() {
            markAppForeground()
            appForegroundHandler.postDelayed(this, APP_FOREGROUND_REFRESH_MS)
        }
    }

    private fun markAppForeground() {
        com.wallpaperswitcher.engine.AppForegroundGate.mark(
            foreground = true,
            nowMs = android.os.SystemClock.elapsedRealtime(),
        )
    }

    private fun releaseAppForeground() {
        appForegroundHandler.removeCallbacks(appForegroundKeepAlive)
        com.wallpaperswitcher.engine.AppForegroundGate.mark(
            foreground = false,
            nowMs = android.os.SystemClock.elapsedRealtime(),
        )
    }

    private companion object {
        private const val TAG = "MainActivity"

        /** 闸门有效期 4 秒，2 秒续一次，前台期间不会过期。 */
        private const val APP_FOREGROUND_REFRESH_MS = 2_000L
    }
}
