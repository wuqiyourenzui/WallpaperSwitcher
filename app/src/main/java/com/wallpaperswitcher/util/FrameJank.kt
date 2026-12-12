package com.wallpaperswitcher.util

import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.Window
import com.wallpaperswitcher.BuildConfig
/**
 * 帧耗时诊断（默认关闭；用 `sh build.sh assembleRelease -PframeJank=true` 构建才生效）。
 *
 * 为什么需要它：本机（小米 25102RKBEC，120Hz 面板 → 每帧预算 8.3ms）没有可用的
 * `dumpsys gfxinfo` / simpleperf 通道，用户的"滑动不顺"只能靠肉眼描述。这里用
 * [Window.OnFrameMetricsAvailableListener] 拿到系统为每个**真实产出的帧**记录的
 * 总耗时（TOTAL_DURATION），每 5 秒往 AppLog 写一行汇总：
 *
 * ```
 * frames=1240 budget=8.3ms jank=0.6% jank2x=0.1% p50=8ms p90=9ms p99=17ms worst=31ms
 * ```
 *
 * 选择 FrameMetrics 而不是 Choreographer 回调循环，是因为后者要**每帧**被唤醒，
 * 等于让进程永远保持"有帧要画"，既费电又会干扰被测对象；FrameMetrics 只在窗口
 * 真正出帧时被调用，静止时零开销。
 *
 * 读数方法：logcat 过滤 `FrameJank`（AppLog 同时写 logcat 与 cache/logs/runtime.log）。
 * 判读：`jank` 是"单帧总耗时 > 一帧预算"的比例；p50/p90 贴着预算说明稳定满帧，
 * p99 明显偏高说明有零星长帧（典型：一次重组风暴、一次主线程 IO）。
 *
 * 注意：装机后头几次滑动含 ART/JIT 冷启动开销（本仓库曾因此得出过相反结论，
 * 见 docs/TECHNICAL_DOCUMENTATION.md 4.9.46），A/B 对比前先热几次再读数。
 */
object FrameJank {

    private const val TAG = "FrameJank"
    private const val REPORT_INTERVAL_MS = 5_000L
    /** 汇总文件放在应用外部私有目录，超过这个大小就重开（只留最近的一段）。 */
    private const val MAX_LOG_BYTES = 256L * 1024L

    private val handler = Handler(Looper.getMainLooper())
    private var stats = FrameStats(8_333_333L)
    private var listener: Window.OnFrameMetricsAvailableListener? = null
    private var window: Window? = null

    /**
     * 汇总文件（`Android/data/<pkg>/files/framestats.log`）。
     *
     * 为什么要落文件：这台机器上 `dumpsys gfxinfo` / perfetto 被设备策略挡住，而 MIUI 把
     * 第三方应用的 logcat 也过滤掉了（logcat 里只剩系统级 F 行）。写进应用自己的外部
     * 私有目录，就能被文件管理器 / 电脑直接读到，不用装 adb、也不用导出日志。
     * 写入走单线程执行器，不占主线程。
     */
    private var logFile: java.io.File? = null
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "FrameJankWriter").apply { isDaemon = true }
    }

    /** 绑定输出文件（只在 debug 生效；由 MainActivity 在 onCreate 里调用一次）。 */
    fun install(context: android.content.Context) {
        if (!BuildConfig.FRAME_JANK) return
        logFile = try {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            java.io.File(dir, "framestats.log").also {
                if (it.length() > MAX_LOG_BYTES) it.delete()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeLine(line: String) {
        val f = logFile ?: return
        writer.execute {
            try {
                val stamp = java.text.SimpleDateFormat(
                    "MM-dd HH:mm:ss", java.util.Locale.US,
                ).format(java.util.Date())
                f.appendText("$stamp $line\n")
            } catch (_: Throwable) {
            }
        }
    }

    private val report = object : Runnable {
        override fun run() {
            stats.takeSummary()?.let { line ->
                AppLog.d(TAG, line)
                writeLine(line)
            }
            handler.postDelayed(this, REPORT_INTERVAL_MS)
        }
    }

    /** 开始采样；重复调用（重建 Activity）是安全的。 */
    fun attach(target: Window) {
        if (!BuildConfig.FRAME_JANK) return
        if (window === target && listener != null) return
        detach()
        val budgetNs = try {
            val hz = target.windowManager.defaultDisplay.refreshRate
            if (hz > 1f) (1_000_000_000.0 / hz).toLong() else 16_666_667L
        } catch (_: Throwable) {
            16_666_667L
        }
        val l = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            // dropped：系统因为回调排队太久而丢掉的样本。必须计入并报出来，
            // 否则"最卡的帧被漏掉"会让 jank 百分比偏乐观（见 FrameStats.dropped）。
            stats.recordDropped(dropped)
            stats.record(metrics.getMetric(FrameMetrics.TOTAL_DURATION))
        }
        try {
            target.addOnFrameMetricsAvailableListener(l, handler)
        } catch (t: Throwable) {
            AppLog.w(TAG, "attach failed", t)
            return
        }
        stats = FrameStats(budgetNs)
        listener = l
        window = target
        handler.postDelayed(report, REPORT_INTERVAL_MS)
        AppLog.d(
            TAG,
            "frame metrics on, budget=${String.format(java.util.Locale.US, "%.1f", budgetNs / 1e6)}ms",
        )
    }

    /** 停止采样（窗口离开前台时调用）。 */
    fun detach() {
        handler.removeCallbacks(report)
        val l = listener ?: return
        val w = window
        listener = null
        window = null
        if (w != null) {
            try {
                w.removeOnFrameMetricsAvailableListener(l)
            } catch (_: Throwable) {
            }
        }
        stats.takeSummary()?.let { line ->
            AppLog.d(TAG, "final $line")
            writeLine("final $line")
        }
    }
}
