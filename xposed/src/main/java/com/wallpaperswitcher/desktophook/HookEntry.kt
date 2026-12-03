package com.wallpaperswitcher.desktophook

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 桌面钩子：给壁纸切换提供两样桌面进程才知道的东西。
 *
 * 1. **桌面进入 / 离开**（Activity.onResume / onPause）
 *    壁纸 App 原来靠 UsageStats 猜"最前面是不是桌面"，切换瞬间有几百毫秒到几十秒
 *    的滞后（实测打开别的应用后悬浮按钮还盖了 53 秒）。桌面自己最清楚，一个广播
 *    就能把延迟降到毫秒级。
 *
 * 2. **双击桌面**（Activity.dispatchTouchEvent）
 *    澎湃 OS4 的桌面是 Flutter 重写的（APK 里没有 dex，只有 libapp.so），整个桌面
 *    被一个 FlutterView 吃掉触摸，直播壁纸的 WallpaperService.onTouchEvent 再也
 *    收不到 —— 壁纸 App 原来的"双击切换"因此失效。这里在 Activity 层自己统计双击。
 *
 *    为什么天然只对"空白处"生效：单击图标会立刻跳到别的应用，第二下根本落不回
 *    桌面，所以不会和"双击图标"冲突。
 *
 * hook 点全部在 framework 层（Activity 是系统类），不碰桌面内部实现，所以桌面
 * 继续用 Flutter 重构也不影响。
 *
 * 通信：广播到壁纸 App（setPackage），壁纸 App 收不到就退回原逻辑，天然兼容。
 */
class HookEntry : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "WsDesktopHook"
        private const val LAUNCHER_PKG = "com.miui.home"
        private const val APP_PKG = "com.wallpaperswitcher"

        private const val ACTION_DESKTOP_STATE = "com.wallpaperswitcher.DESKTOP_STATE"
        private const val ACTION_DOUBLE_TAP = "com.wallpaperswitcher.DESKTOP_DOUBLE_TAP"
        private const val EXTRA_ON_DESKTOP = "on_desktop"

        /** 两次点击间隔窗口（毫秒）。 */
        private const val DOUBLE_TAP_MIN_MS = 80L
        private const val DOUBLE_TAP_MAX_MS = 400L

        /** 两次点击的最大位移（dp）。 */
        private const val DOUBLE_TAP_SLOP_DP = 40f

        @Volatile private var lastDownAt = 0L
        @Volatile private var lastDownX = 0f
        @Volatile private var lastDownY = 0f
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != LAUNCHER_PKG) return
        Log.i(TAG, "loaded in ${lpparam.packageName} (pid=${android.os.Process.myPid()})")
        XposedBridge.log("$TAG: loaded in ${lpparam.packageName}")

        hookLifecycle("onResume", true)
        hookLifecycle("onPause", false)
        hookDoubleTap()
    }

    /** 桌面 Activity 的前后台切换 → 广播。 */
    private fun hookLifecycle(method: String, onDesktop: Boolean) {
        try {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                method,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        if (activity.packageName != LAUNCHER_PKG) return
                        val label = if (onDesktop) "enter" else "exit"
                        Log.i(TAG, "desktop $label (${activity.javaClass.name})")
                        val intent = Intent(ACTION_DESKTOP_STATE).apply {
                            setPackage(APP_PKG)
                            putExtra(EXTRA_ON_DESKTOP, onDesktop)
                        }
                        runCatching { activity.sendBroadcast(intent) }
                    }
                },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "hook $method failed", t)
            XposedBridge.log("$TAG: hook $method failed: $t")
        }
    }

    /** 桌面上的双击 → 广播。 */
    private fun hookDoubleTap() {
        try {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "dispatchTouchEvent",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        if (activity.packageName != LAUNCHER_PKG) return
                        val event = param.args[0] as? MotionEvent ?: return
                        if (event.actionMasked != MotionEvent.ACTION_DOWN) return
                        detectDoubleTap(activity, event)
                    }
                },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "hook dispatchTouchEvent failed", t)
            XposedBridge.log("$TAG: hook double tap failed: $t")
        }
    }

    private fun detectDoubleTap(activity: Activity, event: MotionEvent) {
        val now = SystemClock.elapsedRealtime()
        val x = event.rawX
        val y = event.rawY
        val density = activity.resources.displayMetrics.density
        val slop = DOUBLE_TAP_SLOP_DP * density
        val previousAt = lastDownAt
        if (previousAt != 0L &&
            now - previousAt in DOUBLE_TAP_MIN_MS..DOUBLE_TAP_MAX_MS &&
            kotlin.math.hypot((x - lastDownX).toDouble(), (y - lastDownY).toDouble()) < slop
        ) {
            // 消费掉这一拍，避免三连击再触发一次。
            lastDownAt = 0L
            Log.i(TAG, "double tap at ($x, $y)")
            val intent = Intent(ACTION_DOUBLE_TAP).apply { setPackage(APP_PKG) }
            runCatching { activity.sendBroadcast(intent) }
            return
        }
        lastDownAt = now
        lastDownX = x
        lastDownY = y
    }
}
