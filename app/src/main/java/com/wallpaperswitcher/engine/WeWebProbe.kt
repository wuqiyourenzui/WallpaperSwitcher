package com.wallpaperswitcher.engine

import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * 识别 Wallpaper Engine 的**松散 web 工程 zip**（作者导出的 `*_raw.zip`）。
 *
 * 这类包的结构是 `index.html` + `assets/`（Spine 骨骼、图集、脚本）+ `preview.gif`，
 * 画面只能靠浏览器引擎（WebWallGL）实时渲染，没有可静态提取的成片。
 *
 * 本版本已**取消 web 类型壁纸支持**：整条烘焙链路（WebView 挂载 → 逐帧抓取 →
 * MediaCodec 编码）连同 `assets/we/` 那 40 MB 引擎一起删除。导入时遇到这类包
 * **整包跳过、不落任何记录**。
 *
 * 为什么必须显式识别而不是让它落到通用解包：通用压缩包导入会把 `assets/` 里的
 * Spine 图集切片当成独立图片全部抽出来，白占十几 MB，分组里还多出一堆
 * 看不出是什么的碎片图（真机踩过）。
 */
internal object WeWebProbe {

    private const val TAG = "WeWebProbe"

    /** `project.json` / `index.html` 的读取上限：样本都在 40 KB 量级。 */
    private const val MAX_ENTRY_BYTES = 1L * 1024 * 1024

    /**
     * 这个 zip 是不是 WE web 工程。
     *
     * 判定顺序：
     *  1. `project.json` 的 `type` 为 `web`；
     *  2. `project.json` 的 `file` 以 `.html` 结尾；
     *  3. 没有可用的 project.json，但包里有 `index.html`（残包也按 web 处理）。
     */
    fun isWebProject(open: () -> InputStream): Boolean {
        val project = readEntry(open, "project.json")
        if (project != null) {
            val text = String(project, Charsets.UTF_8)
            if (field(text, "type").equals("web", ignoreCase = true)) return true
            if (field(text, "file").endsWith(".html", ignoreCase = true)) return true
        }
        return readEntry(open, "index.html") != null
    }

    /** 取 `project.json` 里某个字符串字段（带引号写法）。 */
    private fun field(json: String, key: String): String =
        Regex("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE)
            .find(json)?.groupValues?.get(1)?.trim().orEmpty()

    /** 在 zip 里按叶子名取一条内容；读不到返回 null。 */
    private fun readEntry(open: () -> InputStream, leafName: String): ByteArray? = try {
        ZipInputStream(open().buffered()).use { zip ->
            var e = zip.nextEntry
            var out: ByteArray? = null
            while (e != null) {
                val leaf = e.name.orEmpty().replace('\\', '/').substringAfterLast('/')
                if (leaf.equals(leafName, ignoreCase = true)) {
                    out = readBounded(zip, MAX_ENTRY_BYTES)
                    break
                }
                zip.closeEntry()
                e = zip.nextEntry
            }
            out
        }
    } catch (t: Throwable) {
        null
    }

    /** 读到结束，超过 [limit] 就放弃（返回 null）。 */
    private fun readBounded(zip: ZipInputStream, limit: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = try {
                zip.read(buf)
            } catch (t: Throwable) {
                return null
            }
            if (n <= 0) break
            total += n
            if (total > limit) return null
            out.write(buf, 0, n)
        }
        return if (out.size() <= 0) null else out.toByteArray()
    }
}
