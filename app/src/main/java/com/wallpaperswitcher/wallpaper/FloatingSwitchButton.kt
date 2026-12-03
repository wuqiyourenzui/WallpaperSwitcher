package com.wallpaperswitcher.wallpaper

import com.wallpaperswitcher.engine.FloatingButtonContent
import com.wallpaperswitcher.engine.FloatingButtonContentPolicy
import com.wallpaperswitcher.util.AppLog
import com.wallpaperswitcher.util.LogText

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.wallpaperswitcher.service.WallpaperSwitchService
import kotlin.math.hypot

/**
 * Small draggable floating button that switches the wallpaper on a single tap.
 *
 * The live wallpaper engine normally receives home-screen touches itself, but
 * some Android 16/17 launchers no longer forward them to the wallpaper window,
 * which makes engine-side touch switching unreliable. This button is a
 * launcher-independent fallback: it is a real window above every app, so a tap
 * always reaches it. Drag the button to move it anywhere (a drag never fires a
 * switch).
 *
 * ## One window per process, attached once
 *
 * [obtain] returns the process-wide instance and the overlay window is created on
 * the first [showOnDesktop] and then **kept attached** for the rest of the
 * process: [hideOverlay] only makes the view invisible + not touchable. The old
 * per-engine `addView`/`removeView` cycling was wrong on two counts (both
 * measured on the Xiaomi phone, 09-30):
 *
 * 1. `removeView` reported no error yet the window stayed alive - `dumpsys window`
 *    showed THREE of our `ty=APPLICATION_OVERLAY` windows (all `isVisible=true`)
 *    while the log had matching `shown`/`hidden` pairs, so invisible duplicates
 *    accumulated (and only the instance the engine last held received the live
 *    text/picture updates).
 * 2. Every add/remove is a window-stack change, which made the ROM report the
 *    wallpaper as covered for 250-400ms and then visible again; the engine
 *    paused/resumed on each blip (~5 per hour, see 4.9.43). With a stable window
 *    that churn cannot happen at all.
 *
 * Appearance (base color + rest-state opacity), the text label and an optional
 * custom picture are configured from Settings and can all be updated live via
 * [setAppearance] / [setContent]. A picture REPLACES the label (see
 * [FloatingButtonContentPolicy]).
 */
class FloatingSwitchButton private constructor(context: Context) {

    companion object {
        private const val TAG = "FloatingSwitchButton"
        // Touch target (48dp = Android's minimum comfortable target), while the
        // visible circle is smaller and sits inside it.
        /** 默认触摸区（48dp = Android 建议的最小点击尺寸），可由设置改成 36–72。 */
        private const val DEFAULT_SIZE_DP = 48
        const val MIN_SIZE_DP = 36
        const val MAX_SIZE_DP = 72
        /** 可见圆 = 触摸区的 5/6（48 → 40dp），跟着尺寸一起缩放。 */
        private const val VISUAL_RATIO = 5f / 6f
        /**
         * 双击窗口：两次 **按下** 的间隔在这之内才算双击。
         *
         * 250ms（以前 350ms，且另有一条 800ms 的"补救窗口"）。那条补救窗口是
         * 「连续快速单击想连切两张，结果退回上一张」的直接原因：第一下切完、
         * 800ms 内的第二下都会被当成双击的第二下。现在**只按 250ms 判双击**，
         * 单次点击只为其等待 250ms，超过就是两次独立的"下一张"。
         */
        internal const val DOUBLE_TAP_MS = 250L
        private const val DRAG_SLOP_PX = 8f
        private const val EDGE_MARGIN_DP = 24
        private const val BOTTOM_MARGIN_DP = 120
        private const val PREFS_NAME = "floating_button"
        private const val KEY_POS_X = "pos_x"
        private const val KEY_POS_Y = "pos_y"
        // Default appearance (matches the original hard-coded look): blue base,
        // 10% opacity at rest = a faint hint of the hotspot without
        // obstructing the wallpaper.
        const val DEFAULT_COLOR = 0xFF1E88E5.toInt()
        const val DEFAULT_OPACITY = 10
        // While the finger is down the circle brightens to ~38% opacity and the
        // text to ~90% so the hit area is clearly confirmed.
        private const val FEEDBACK_CIRCLE_ALPHA = 96
        private const val FEEDBACK_TEXT_ALPHA = 0xE6
        private const val FEEDBACK_IMAGE_ALPHA = 1f

        /** The one button of this process (see the class comment). */
        @Volatile
        private var shared: FloatingSwitchButton? = null

        /**
         * Hide the process-wide button without going through the engine.
         *
         * The activity used to ask the engine (`dismissFloatingButtonIfAny`), which
         * is a no-op while no engine is alive - and because the button is now
         * process-wide it outlives an engine restart, so a button created by a
         * previous engine instance stayed on screen after opening the app (user
         * report: it did not disappear when entering the app). Hiding it directly
         * also removes the delay, since the engine's own visibility callback only
         * arrives after the activity window has been drawn.
         */
        fun hideShared() {
            val instance = shared
            if (instance == null) {
                AppLog.d(TAG, "hideShared: no button instance in this process")
                return
            }
            AppLog.d(TAG, "hideShared: hiding (id=${System.identityHashCode(instance)})")
            instance.hideNow()
        }

        /**
         * The process-wide button. Engines come and go (the wallpaper is
         * re-applied, the picker's preview engine starts, ...); the overlay window
         * must not be re-created for each of them.
         */
        fun obtain(context: Context): FloatingSwitchButton =
            shared ?: synchronized(this) {
                shared ?: FloatingSwitchButton(context.applicationContext).also { shared = it }
            }

        /** Parse a "#RRGGBB" string into an opaque ARGB int. */
        fun parseColor(hex: String?): Int =
            com.wallpaperswitcher.util.parseHexColorInt(hex) ?: DEFAULT_COLOR
    }

    private val appContext: Context = context
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var button: View? = null

    /** 触摸区尺寸（dp）。设置里可调，见 [setSizeDp]。 */
    private var sizeDp = DEFAULT_SIZE_DP

    /**
     * 已应用的可见圆直径（px）。
     *
     * [applySize] 用它判断"尺寸真的变了吗"：以前拿 `circleView.width` 比，而
     * 隐藏（GONE）时这个值是 0 —— 于是每次回到桌面显示都会白跑一次
     * `updateViewLayout`（窗口重排），正是会闪一下的来源。
     */
    private var appliedVisualPx = 0

    /** 上一次"按下"的时间：用来在 [DOUBLE_TAP_MS] 内识别双击。 */
    private var lastDownAt = 0L

    /** 这一次按下是否已经判定为"双击的第二下"。 */
    private var downIsSecondTap = false

    /** 第一下的那次"下一张"是否已经真的执行过（仅用于诊断日志）。 */
    private var singleTapFired = false

    /** 延迟执行的单击（双击到来时取消它）。 */
    private var pendingSingleTap: Runnable? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var circleView: FrameLayout? = null
    private var labelView: TextView? = null
    private var imageView: ImageView? = null
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var dragging = false
    /** Finger position inside the button when the drag started. */
    private var grabOffsetX = 0f
    private var grabOffsetY = 0f
    /** True when this ROM reports rawX/rawY in display space (see handleTouch). */
    private var useAbsoluteDrag = false
    /** Window position in SCREEN coordinates when the drag started. */
    private var windowAtDownX = 0
    private var windowAtDownY = 0
    /**
     * ROM offset between layoutParams.x/y and the real screen position of the
     * window (0 on devices where they already match; e.g. the status bar height
     * on MIUI). Measured on every drag start.
     */
    private var gravityOffsetX = 0
    private var gravityOffsetY = 0
    /** Y the window was parked at by [hideOverlay] (null while shown). */
    private var hiddenY: Int? = null

    /** URI currently loaded into [imageView] (or being loaded). */
    private var activeImageUri: String? = null
    /** URI whose decode failed: draw the label instead of an empty circle. */
    private var failedImageUri: String? = null
    /** Last content written to the log, so a slider drag cannot spam it. */
    private var loggedContent: FloatingButtonContent? = null

    /** 自定义图片的最低不透明度（低于这个值图片等于看不见）。 */
    private val IMAGE_ALPHA_FLOOR = 0.45f

    /** 超过这个体积的自定义图片不再整张读进内存，退回两次打开解码。 */
    private val MAX_IN_MEMORY_BYTES = 48L * 1024 * 1024

    private var colorArgb: Int = DEFAULT_COLOR
    private var opacityPercent: Int = DEFAULT_OPACITY
    private var textValue: String? = FloatingButtonContentPolicy.DEFAULT_TEXT
    private var imageUri: String? = null


    // Rest-state colors, derived from the current appearance. The drawable's fill
    // color carries the alpha (never Drawable.setAlpha, which would multiply
    // instead of replace it).
    private var restCircleColor: Int = buildCircleColor(colorArgb, opacityPercent)
    private var restTextColor: Int = buildTextColor(opacityPercent)

    private fun alphaFor(opacityPercent: Int): Int =
        (255 * opacityPercent.coerceIn(0, 100) / 100).coerceIn(0, 255)

    private fun buildCircleColor(colorArgb: Int, opacityPercent: Int): Int =
        (alphaFor(opacityPercent) shl 24) or (colorArgb and 0x00FFFFFF)

    private fun buildTextColor(opacityPercent: Int): Int =
        (alphaFor(opacityPercent) shl 24) or 0x00FFFFFF

    /**
     * 自定义图片的不透明度。
     *
     * 不再跟着圆底一比一（圆底是"淡淡的底"，图片是"内容"）：用户把滑块拉到
     * 10~16% 时，圆底还看得出轮廓，图片却整个融进壁纸，看起来就是"设置了图片
     * 但悬钮里什么都没有"。所以给图片一个下限，淡背景 + 看得清的图标。
     */
    private fun imageAlpha(opacityPercent: Int): Float =
        (opacityPercent.coerceIn(1, 100) / 100f).coerceAtLeast(IMAGE_ALPHA_FLOOR)

    /** True while the overlay window is attached and shown. */
    val isShown: Boolean
        get() = button != null && button?.visibility == View.VISIBLE

    /**
     * Show the button on the desktop: attach the window on first use, then only
     * make it visible + touchable.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun showOnDesktop() {
        val existing = button
        if (existing != null) {
            // The ROM may have dropped the window while the view was hidden (MIUI
            // does): re-attach the SAME view instead of building a new one, so the
            // process can never end up with two windows.
            if (!existing.isAttachedToWindow) {
                try {
                    windowManager.addView(existing, layoutParams)
                    AppLog.d(
                        TAG,
                        "Floating button re-attached (id=${System.identityHashCode(this)})"
                    )
                } catch (e: Exception) {
                    AppLog.w(TAG, "Re-attaching the floating button failed", e)
                }
            }
            if (existing.visibility != View.VISIBLE) {
                existing.visibility = View.VISIBLE
                setTouchable(true)
                // Undo what hideOverlay() did to the window (see there): the ROM
                // keeps drawing a hidden overlay's last buffer, so hiding parks the
                // window transparent and off-screen.
                layoutParams?.let { lp ->
                    lp.alpha = 1f
                    lp.y = hiddenY ?: lp.y
                    hiddenY = null
                    try {
                        windowManager.updateViewLayout(existing, lp)
                    } catch (t: Exception) {
                        // The window can be gone (the engine was recreated while
                        // this ran): log it - a silently failed restore is exactly
                        // the "floating button is invisible / stuck" report.
                        AppLog.d(TAG, "show: updateViewLayout failed: ${t.message}")
                    }
                }
                AppLog.d(TAG, "Floating button shown (id=${System.identityHashCode(this)})")
            }
            // 窗口复用：把当前设置的大小再对一次（用户改过大小 / 进程里换过设置）。
            applySize()
            return
        }
        if (!Settings.canDrawOverlays(appContext)) {
            AppLog.w(TAG, "Overlay permission not granted, button hidden")
            return
        }
        val density = appContext.resources.displayMetrics.density
        val sizePx = (sizeDp * density).toInt()
        val visualPx = (sizeDp * VISUAL_RATIO * density).toInt()
        val initialLabel = FloatingButtonContentPolicy.clampText(textValue)
        val label = TextView(appContext).apply {
            text = initialLabel
            textSize = scaledTextSp(initialLabel)
            setTextColor(restTextColor)
            gravity = Gravity.CENTER
            maxLines = 1
        }
        val picture = ImageView(appContext).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        // The circle is the oval background; clipToOutline (backed by the oval
        // GradientDrawable) crops the picture into the same shape, so no
        // pre-rounded bitmap is needed and live updates stay cheap.
        val circle = FrameLayout(appContext).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(restCircleColor)
            }
            clipToOutline = true
            addView(
                picture,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                label,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        labelView = label
        imageView = picture
        circleView = circle
        applyContent()
        val view = FrameLayout(appContext).apply {
            // 圆用 gravity 居中 + 固定宽高：以前用四边 margin 把一个更小的圆"挤"在
            // 中间，任何一次重排（按下/系统重新测量）都可能把它按旧尺寸再放一次，
            // 用户看到的就是"调到最大后一按就变小"。
            addView(
                circle,
                FrameLayout.LayoutParams(visualPx, visualPx, Gravity.CENTER),
            )
        }
        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 屏幕真实尺寸（含状态栏/导航栏），不是应用窗口高度：MIUI 上
            // resources.displayMetrics 给的是应用可用高度，用它当上限会导致
            // 悬浮按钮永远拖不到屏幕下方（用户报告）。
            val screen = screenSizePx()
            val maxX = (screen.x - sizePx).coerceAtLeast(0)
            val maxY = (screen.y - sizePx).coerceAtLeast(0)
            val savedX = prefs.getInt(KEY_POS_X, -1)
            val savedY = prefs.getInt(KEY_POS_Y, -1)
            if (savedX >= 0 && savedY >= 0) {
                // Restore the position the user dragged the button to, so
                // returning to the desktop never resets it.
                x = savedX.coerceIn(0, maxX)
                y = savedY.coerceIn(0, maxY)
            } else {
                // Default: bottom-right corner, above the dock/nav area.
                x = (screen.x - sizePx - (EDGE_MARGIN_DP * density).toInt())
                    .coerceIn(0, maxX)
                y = (screen.y - sizePx - (BOTTOM_MARGIN_DP * density).toInt())
                    .coerceIn(0, maxY)
            }
        }
        view.setOnTouchListener { v, event -> handleTouch(v, event) }
        try {
            windowManager.addView(view, lp)
            button = view
            layoutParams = lp
            appliedVisualPx = visualPx
            AppLog.d(TAG, "Floating button shown (id=${System.identityHashCode(this)})")
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to show floating button", e)
        }
    }

    /**
     * Hide the button while keeping the window attached (no `removeView`, see the
     * class comment): the view goes invisible and stops accepting touches.
     *
     * A `GONE` view is not enough on MIUI: measured on the phone, the overlay
     * window survived and kept the button visible over the app even though the
     * hide ran 1ms after the activity started (the user report: the button did not
     * disappear when entering the app). So the *window* is made invisible as well -
     * alpha 0 plus parked above the screen - and `updateViewLayout` pushes the
     * change through. [showOnDesktop] restores both.
     */
    fun hideOverlay() {
        val v = button ?: return
        if (v.visibility == View.GONE) return
        layoutParams?.let { persistPosition(it.x, it.y) }
        v.visibility = View.GONE
        setTouchable(false)
        layoutParams?.let { lp ->
            if (hiddenY == null) hiddenY = lp.y
            lp.alpha = 0f
            lp.y = -lp.height
            try {
                windowManager.updateViewLayout(v, lp)
            } catch (t: Exception) {
                AppLog.d(TAG, "hide: updateViewLayout failed: ${t.message}")
            }
        }
        AppLog.d(TAG, "Floating button hidden (id=${System.identityHashCode(this)})")
    }

    /** Hide from any thread (the activity's lifecycle callbacks use this). */
    fun hideNow() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideOverlay()
        } else {
            mainHandler.post { hideOverlay() }
        }
    }

    /**
     * Really remove the window. Only for "the user turned the feature off" and
     * for a final teardown - a normal hide must use [hideOverlay].
     *
     * The view reference is kept when the ROM did not actually detach it (MIUI
     * has been seen to report no error while the window stayed alive), so a later
     * [showOnDesktop] reuses that same window instead of adding a second one.
     */
    fun removeOverlay() {
        val v = button ?: return
        layoutParams?.let { persistPosition(it.x, it.y) }
        try {
            windowManager.removeView(v)
        } catch (e: Exception) {
            AppLog.w(TAG, "removeView failed for the floating button", e)
        }
        if (v.isAttachedToWindow) {
            // The window survived the removal: keep the reference and let the next
            // show reuse it - dropping it here would make the next show add a
            // duplicate.
            v.visibility = View.GONE
            setTouchable(false)
            AppLog.w(TAG, "Floating button window survived removeView; keeping it for reuse")
            return
        }
        button = null
        layoutParams = null
        circleView = null
        labelView = null
        imageView = null
        activeImageUri = null
        AppLog.d(TAG, "Floating button removed (id=${System.identityHashCode(this)})")
    }

    private fun setTouchable(touchable: Boolean) {
        val lp = layoutParams ?: return
        val v = button ?: return
        val notTouchable = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val newFlags = if (touchable) lp.flags and notTouchable.inv() else lp.flags or notTouchable
        if (newFlags == lp.flags) return
        lp.flags = newFlags
        try {
            windowManager.updateViewLayout(v, lp)
        } catch (t: Exception) {
            AppLog.d(TAG, "setTouchable: updateViewLayout failed: ${t.message}")
        }
    }

    /**
     * Live-update the button appearance (called from the engine when the user
     * changes the settings). Cheap: only recolors the existing views, never
     * rebuilds the window, so a slider drag updates the desktop in real time.
     */
    fun setAppearance(colorArgb: Int, opacityPercent: Int) {
        this.colorArgb = colorArgb
        this.opacityPercent = opacityPercent.coerceIn(0, 100)
        restCircleColor = buildCircleColor(this.colorArgb, this.opacityPercent)
        restTextColor = buildTextColor(this.opacityPercent)
        val circle = circleView ?: return
        try {
            (circle.background as? android.graphics.drawable.GradientDrawable)?.setColor(restCircleColor)
            labelView?.setTextColor(restTextColor)
            imageView?.alpha = imageAlpha(this.opacityPercent)
        } catch (_: Exception) {}
    }

    /**
     * 设置按钮大小（触摸区 dp，[MIN_SIZE_DP]–[MAX_SIZE_DP]）。
     *
     * 窗口已经挂着时立刻按新尺寸重排（窗口宽高 + 可见圆 + 标签字号），
     * 不需要重启引擎；还没挂窗口时就只记下来，[showOnDesktop] 会用新尺寸创建。
     */
    fun setSizeDp(dp: Int) {
        val clamped = dp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)
        if (clamped == sizeDp) return
        sizeDp = clamped
        applySize()
    }

    /** 标签字号：基准字号随按钮大小等比缩放（48dp 为基准）。 */
    private fun scaledTextSp(label: String?): Float =
        FloatingButtonContentPolicy.textSizeSp(label.orEmpty()) *
            (sizeDp.toFloat() / DEFAULT_SIZE_DP)

    /** 把当前 [sizeDp] 应用到已经存在的窗口与圆上（还没显示时什么也不做）。 */
    private fun applySize() {
        val lp = layoutParams ?: return
        val host = button ?: return
        val density = appContext.resources.displayMetrics.density
        val sizePx = (sizeDp * density).toInt()
        val visualPx = (sizeDp * VISUAL_RATIO * density).toInt()
        // 尺寸没变就别碰窗口：每次点击/每次设置表失效都来一次 updateViewLayout，
        // 在部分 ROM 上会触发重新测量，看起来就是"点几下尺寸就变了"。
        if (lp.width == sizePx && lp.height == sizePx &&
            appliedVisualPx == visualPx
        ) {
            return
        }
        try {
            lp.width = sizePx
            lp.height = sizePx
            val screen = screenSizePx()
            lp.x = lp.x.coerceIn(0, (screen.x - sizePx).coerceAtLeast(0))
            lp.y = lp.y.coerceIn(0, (screen.y - sizePx).coerceAtLeast(0))
            windowManager.updateViewLayout(host, lp)
            circleView?.let { circle ->
                val params = (circle.layoutParams as? FrameLayout.LayoutParams)
                    ?: FrameLayout.LayoutParams(visualPx, visualPx, Gravity.CENTER)
                params.width = visualPx
                params.height = visualPx
                params.gravity = Gravity.CENTER
                circle.layoutParams = params
                circle.requestLayout()
            }
            labelView?.let {
                it.textSize = scaledTextSp(it.text?.toString())
                it.requestLayout()
            }
            appliedVisualPx = visualPx
            // 自定义图片是按当时的可见圆尺寸采样解码的（见 loadImage）：
            // 改大以后不重新解码就会发虚，改小则白占内存。让 applyContent()
            // 重新走一次加载即可（activeImageUri 置空 = 强制重解码）。
            if (activeImageUri != null) {
                activeImageUri = null
                applyContent()
            }
            AppLog.d(TAG, "size -> ${sizeDp}dp")
        } catch (t: Exception) {
            AppLog.d(TAG, "applySize failed: ${t.message}")
        }
    }

    /**
     * Live-update the button content: a custom picture (which replaces the
     * label) or the text label. No window rebuild, so the desktop updates as
     * soon as the user picks a picture or types a label.
     */
    fun setContent(text: String?, imageUri: String?) {
        val normalizedImage = imageUri?.trim().orEmpty()
        if (textValue == text && this.imageUri == normalizedImage) return
        textValue = text
        this.imageUri = normalizedImage
        if (button == null) return
        // A different picture (or none) invalidates the previous decode result.
        if (activeImageUri != normalizedImage) {
            activeImageUri = null
            failedImageUri = null
        }
        applyContent()
    }

    /** Draw whatever the current text/picture settings resolve to. */
    private fun applyContent() {
        val label = labelView ?: return
        val picture = imageView ?: return
        var content = FloatingButtonContentPolicy.resolve(textValue, imageUri)
        if (content is FloatingButtonContent.Image && content.uri == failedImageUri) {
            // The pick could not be decoded (deleted file, revoked permission):
            // fall back to the label so the button is never an empty circle.
            content = FloatingButtonContentPolicy.resolve(textValue, null)
        }
        if (content != loggedContent) {
            loggedContent = content
            AppLog.d(
                TAG,
                when (content) {
                    is FloatingButtonContent.Image ->
                        "Floating button content: image ${LogText.short(content.uri)}"
                    is FloatingButtonContent.Text ->
                        "Floating button content: text '${content.value}'"
                }
            )
        }
        when (content) {
            is FloatingButtonContent.Image -> {
                // A picture REPLACES the label (user requirement).
                //
                // 判据是"这张图**真的在 ImageView 里**"，不是"uri 字符串相同"：
                // 以前只比字符串，一旦某次加载的结果被丢弃（窗口重建、并发刷新），
                // activeImageUri 已经是这个 uri，后续每次 applyContent 都认为
                // "已经加载过"而跳过 —— 按钮就永久空白（用户报告）。
                val alreadyShown = activeImageUri == content.uri &&
                    picture.drawable != null &&
                    picture.visibility == View.VISIBLE
                if (alreadyShown) {
                    label.visibility = View.GONE
                    label.text = ""
                } else {
                    activeImageUri = content.uri
                    // 加载期间保留文字占位：以前先把 label 设 GONE 再异步解码，
                    // 那几十~几百毫秒里按钮是个空圆。
                    if (picture.drawable == null) label.visibility = View.VISIBLE
                    AppLog.d(
                        TAG,
                        "image load start: drawable=${picture.drawable != null} " +
                            "active=$activeImageUri",
                    )
                    loadImage(content.uri)
                }
            }
            is FloatingButtonContent.Text -> {
                activeImageUri = null
                failedImageUri = null
                picture.setImageDrawable(null)
                picture.visibility = View.GONE
                label.visibility = View.VISIBLE
                label.text = content.value
                label.textSize = scaledTextSp(content.value)
                label.setTextColor(restTextColor)
            }
        }
    }

    /**
     * Decode the picked picture on a helper thread (a modern camera photo is
     * 12-50MP; decoding it at full size just for a 40dp circle would be a
     * multi-megabyte bitmap) and install it on the main thread.
     */
    private fun loadImage(uriStr: String) {
        val targetPx = (sizeDp * VISUAL_RATIO * appContext.resources.displayMetrics.density)
            .toInt()
            .coerceAtLeast(1)
        val requested = uriStr
        Thread({
            var bitmap = decodeSampled(uriStr, targetPx)
            if (bitmap == null) {
                // documents provider 偶发读失败（忙 / 权限瞬时不可用）：隔一会儿再试
                // 一次。以前一次失败就永久回落文字（failedImageUri），用户看到的是
                // "图片有时候就没了"。
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                }
                bitmap = decodeSampled(uriStr, targetPx)
            }
            mainHandler.post {
                if (activeImageUri != requested) {
                    // A newer pick (or a text label) won while this decoded.
                    bitmap?.recycle()
                    return@post
                }
                val picture = imageView
                if (picture == null) {
                    bitmap?.recycle()
                    return@post
                }
                if (bitmap == null) {
                    AppLog.w(
                        TAG,
                        "Floating button image undecodable, falling back to text: " +
                            LogText.short(requested)
                    )
                    failedImageUri = requested
                    activeImageUri = null
                    applyContent()
                    return@post
                }
                picture.setImageBitmap(bitmap)
                picture.alpha = imageAlpha(opacityPercent)
                picture.visibility = View.VISIBLE
                // 图到了才收起文字占位。
                labelView?.let {
                    it.visibility = View.GONE
                    it.text = ""
                }
                AppLog.d(
                    TAG,
                    "image applied ${bitmap.width}x${bitmap.height} " +
                        "alpha=${picture.alpha} ${LogText.short(requested)}",
                )
            }
        }, "FloatingButtonImage").apply { isDaemon = true }.start()
    }

    /** Bounds + sample-size decode, so a huge photo costs a small bitmap. */
    /**
     * The real display size in pixels, including the status and navigation bars.
     *
     * `resources.displayMetrics` reports the APP's usable area, which on MIUI is
     * a few hundred pixels shorter than the screen - using it as the drag limit
     * left a dead zone at the bottom where the floating button could never be
     * placed. The maximum window metrics (API 30+) / `getRealSize` (older
     * devices) describe the whole display instead.
     */
    private fun screenSizePx(): android.graphics.Point {
        val fallback = android.graphics.Point(
            appContext.resources.displayMetrics.widthPixels,
            appContext.resources.displayMetrics.heightPixels,
        )
        return try {
            val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return fallback
            val size = android.graphics.Point()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                size.set(bounds.width(), bounds.height())
            } else {
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealSize(size)
            }
            if (size.x > 0 && size.y > 0) size else fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    /**
     * Bounds + sample-size decode.
     *
     * **只打开一次输入流**：老实现先 open 一次读尺寸、再 open 一次解码，而 MIUI
     * 文件管理器的 documents provider 第二次 open 偶发失败，于是图片时有时无。
     * 现在整张读进内存再解两次（几十 MB 以内），超过 [MAX_IN_MEMORY_BYTES] 才退回
     * 两次打开的老路，避免 50MP 原图把内存顶爆。
     */
    private fun decodeSampled(uriStr: String, targetPx: Int): Bitmap? {
        return try {
            val uri = Uri.parse(uriStr)
            val bytes = try {
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    val buffer = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(chunk)
                        if (read < 0) break
                        total += read
                        if (total > MAX_IN_MEMORY_BYTES) return decodeSampledTwoPass(uri, targetPx)
                        buffer.write(chunk, 0, read)
                    }
                    buffer.toByteArray()
                }
            } catch (t: Throwable) {
                AppLog.w(
                    TAG,
                    "Floating button image open failed: ${LogText.short(uriStr)} " +
                        "${t.javaClass.simpleName}",
                )
                null
            }
            if (bytes == null || bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, targetPx)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (t: Throwable) {
            AppLog.w(TAG, "Floating button image load failed: ${LogText.short(uriStr)} ${t.message}")
            null
        }
    }

    /** 超大图（> [MAX_IN_MEMORY_BYTES]）退回"两次打开"的旧路径。 */
    private fun decodeSampledTwoPass(uri: Uri, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        appContext.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, targetPx)
        }
        return appContext.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }

    private fun sampleSizeFor(width: Int, height: Int, targetPx: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= targetPx && height / (sample * 2) >= targetPx) {
            sample *= 2
        }
        return sample
    }

    private fun handleTouch(v: View, event: MotionEvent): Boolean {
        val x = event.rawX
        val y = event.rawY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = x
                lastRawY = y
                dragging = false
                // 双击判定放在**按下**这一拍：抬起时刻容易受手指停留影响，
                // 上一版按抬起算，手慢一点（300–400ms）就被当成两次单击 → 连切两张。
                val downAt = android.os.SystemClock.elapsedRealtime()
                val sinceDown = if (lastDownAt == 0L) Long.MAX_VALUE else downAt - lastDownAt
                // 只有"两下按下间隔 <= [DOUBLE_TAP_MS]"才算双击。
                //
                // 以前还允许"第一下已经执行后的 800ms 内"算双击（补救手慢的
                // 双击），代价是**连续快速单击会被吞成一次退回**：按快了就退回
                // 上一张（用户报告）。现在取消补救：超过 250ms 就是两次独立切换。
                downIsSecondTap = sinceDown <= DOUBLE_TAP_MS
                if (downIsSecondTap) {
                    // 第二下来了：把第一下排队的那次"下一张"撤掉（若还没执行）。
                    singleTapFired = false
                    lastDownAt = 0L
                    pendingSingleTap?.let { v.removeCallbacks(it) }
                    pendingSingleTap = null
                } else {
                    lastDownAt = downAt
                }
                // 手指在按钮内的落点：拖动时用"手指绝对位置 - 落点"直接摆放窗口，
                // 按钮就会严格跟着手指（增量累加在部分 ROM 上会因为坐标口径不同
                // 而漂移，用户报告"移动位置和手指位置不一致"）。
                grabOffsetX = event.x
                grabOffsetY = event.y
                // 少数 ROM 的 rawX/rawY 是窗口坐标而不是屏幕坐标；用
                // 窗口的真实屏幕位置（getLocationOnScreen）来判断：rawX - 落点
                // 应当正好等于窗口的屏幕左上角。成立就用绝对定位（最跟手），
                // 否则退回按 raw 位移的增量方式（不做二次纠偏，避免抖动）。
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                windowAtDownX = loc[0]
                windowAtDownY = loc[1]
                // 部分 ROM（MIUI 等）把悬浮窗的坐标原点放在状态栏下面：真实屏幕
                // 位置 = lp.x + 偏移。把这个偏移量测出来，绝对定位时再减掉，
                // 否则一开始拖动窗口就会"往下飘"一个状态栏的高度。
                gravityOffsetX = loc[0] - (layoutParams?.x ?: 0)
                gravityOffsetY = loc[1] - (layoutParams?.y ?: 0)
                useAbsoluteDrag = kotlin.math.abs((x - event.x) - loc[0]) <= 2f &&
                    kotlin.math.abs((y - event.y) - loc[1]) <= 2f
                AppLog.d(
                    TAG,
                    "drag start: raw=(${x.toInt()},${y.toInt()}) local=(${event.x.toInt()},${event.y.toInt()}) " +
                        "screen=(${loc[0]},${loc[1]}) offset=(${gravityOffsetX},${gravityOffsetY}) " +
                        "absolute=$useAbsoluteDrag"
                )
                showTouchFeedback()
                try {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } catch (_: Exception) {}
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastRawX
                val dy = y - lastRawY
                if (!dragging && hypot(dx, dy) > DRAG_SLOP_PX) dragging = true
                if (dragging) {
                    val lp = layoutParams ?: return true
                    // Keep the button fully on screen while dragging: an
                    // unclamped drag could push it off-screen with no way to
                    // grab it again.
                    // 真实屏幕尺寸，见上面 screenSizePx() 的说明。
                    val screen = screenSizePx()
                    val maxX = (screen.x - lp.width).coerceAtLeast(0)
                    val maxY = (screen.y - lp.height).coerceAtLeast(0)
                    if (useAbsoluteDrag) {
                        // 目标位置是"窗口左上角应在的屏幕坐标"；再减掉 ROM 的
                        // 坐标原点偏移才是 layoutParams 里的值。
                        val targetScreenX = (x - grabOffsetX + 0.5f).toInt()
                            .coerceIn(0, screen.x - lp.width)
                        val targetScreenY = (y - grabOffsetY + 0.5f).toInt()
                            .coerceIn(0, screen.y - lp.height)
                        lp.x = (targetScreenX - gravityOffsetX).coerceIn(0, maxX)
                        lp.y = (targetScreenY - gravityOffsetY).coerceIn(0, maxY)
                    } else {
                        // 增量方式：只按 raw 位移推进，不做任何二次纠偏（局部坐标
                        // 反馈会让窗口超前/滞后一步，看起来就是"抖动"）。
                        lp.x = (lp.x + dx).toInt().coerceIn(0, maxX)
                        lp.y = (lp.y + dy).toInt().coerceIn(0, maxY)
                    }
                    lastRawX = x
                    lastRawY = y
                    try {
                        windowManager.updateViewLayout(v, lp)
                        } catch (t: Exception) {
                            AppLog.d(TAG, "drag: updateViewLayout failed: ${t.message}")
                        }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                hideTouchFeedback()
                // 长按预览：松手 = 确认（拖开取消由 onMove 记在控制器里）。
                // **只有真的显示过预览**才吃掉这次按压：长按计时到点后取图/解码/
                // 建窗都需要时间，这段窗口里松手，以前什么都不做（无预览、无切换、
                // 无提示）—— 现在回落成一次普通切换。
                layoutParams?.let { persistPosition(it.x, it.y) }
                layoutParams?.let {
                    // 诊断行（真机拖动一次即可确认坐标口径与可用边界）:
                    // absolute=true 表示用"手指绝对位置"摆放，否则是旧的增量方式。
                    AppLog.d(
                        TAG,
                        "drag end: raw=(${x.toInt()},${y.toInt()}) " +
                            "pos=(${it.x},${it.y}) absolute=$useAbsoluteDrag " +
                            "max=(${(screenSizePx().x - it.width)},${(screenSizePx().y - it.height)})"
                    )
                }
                if (!dragging) {
                    if (downIsSecondTap) {
                        // 双击的第二下：立刻退上一张。
                        downIsSecondTap = false
                        performPrevious(v)
                    } else {
                        // 第一下：等窗口过去再执行"下一张"（期间来了第二下就撤掉）。
                        pendingSingleTap?.let { v.removeCallbacks(it) }
                        val action = Runnable {
                            pendingSingleTap = null
                            // 第一下已经执行：清掉"上一次按下"，这样紧接着的第二下
                            // 不会再被当成上一拍的双击（否则仍是"退回上一张"）。
                            lastDownAt = 0L
                            singleTapFired = true
                            performSwitch(v)
                        }
                        pendingSingleTap = action
                        v.postDelayed(action, DOUBLE_TAP_MS)
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                hideTouchFeedback()
                return true
            }
        }
        return true
    }

    private fun showTouchFeedback() {
        try {
            val feedbackAlpha = maxOf(FEEDBACK_CIRCLE_ALPHA, alphaFor(opacityPercent))
            (circleView?.background as? android.graphics.drawable.GradientDrawable)
                ?.setColor((feedbackAlpha shl 24) or (colorArgb and 0x00FFFFFF))
            labelView?.setTextColor((FEEDBACK_TEXT_ALPHA shl 24) or 0x00FFFFFF)
            imageView?.alpha = FEEDBACK_IMAGE_ALPHA
        } catch (_: Exception) {}
    }

    private fun hideTouchFeedback() {
        try {
            (circleView?.background as? android.graphics.drawable.GradientDrawable)?.setColor(restCircleColor)
            labelView?.setTextColor(restTextColor)
            imageView?.alpha = imageAlpha(opacityPercent)
        } catch (_: Exception) {}
    }

    /**
     * 快速双击：回到上一张壁纸。
     *
     * 没有历史（刚装好/刚重启）时退回普通切换 —— 双击永远要有个能看见的结果，
     * 而不是"点了没反应"。
     */
    private fun performPrevious(v: View) {
        AppLog.d(TAG, "Floating button double tap -> previous")
        try {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        } catch (_: Exception) {}
        val accepted = if (LiveWallpaperService.engineRunning) {
            LiveWallpaperService.requestPreviousFromOutside()
        } else {
            false
        }
        if (!accepted) {
            // 没有可退的历史（刚装 / 只有一张）时**不切图**，只提示一句：
            // 以前这里退回"下一张"，看起来就是"双击又往前切了一张"，
            // 反而让人以为双击坏了。
            AppLog.d(TAG, "previous not available (no history) -> hint only")
        }
        // 给一句可见的反馈：既让用户知道双击被识别了，也方便排查
        // （双击后什么都没出现 = 手势没被当成双击）。
        try {
            com.wallpaperswitcher.wallpaper.HintOverlay.show(
                appContext,
                appContext.getString(
                    if (accepted) com.wallpaperswitcher.R.string.floating_previous_ok
                    else com.wallpaperswitcher.R.string.floating_previous_none
                ),
                900L,
            )
        } catch (_: Throwable) {
        }
    }

    private fun performSwitch(v: View) {
        AppLog.d(TAG, "Floating button tap -> switch")
        try {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        } catch (_: Exception) {}
        if (LiveWallpaperService.engineRunning) {
            // Direct engine trigger: no broadcast round-trip, snappier feel.
            val dispatched = LiveWallpaperService.requestSwitchFromOutside(
                LiveWallpaperService.SOURCE_FLOATING
            )
            if (!dispatched) {
                // Engine instance vanished mid-gesture (e.g. wallpaper being
                // re-applied): fall back to the broadcast path.
                WallpaperSwitchService.switchNow(appContext)
            }
        } else {
            WallpaperSwitchService.switchNow(appContext)
        }
    }

    private fun persistPosition(x: Int, y: Int) {
        try {
            prefs.edit().putInt(KEY_POS_X, x).putInt(KEY_POS_Y, y).apply()
        } catch (_: Exception) {}
    }

    /** 窗口被移除/隐藏时的清理钩子（历史上用于长按预览，现在没有额外状态）。 */
    fun dismissPreviewIfAny() = Unit
}
