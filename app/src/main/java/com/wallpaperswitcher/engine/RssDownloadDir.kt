package com.wallpaperswitcher.engine

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.wallpaperswitcher.util.AppLog

/**
 * 下载目录（SAF 树 URI）：**订阅导入和网盘下载共用这一个设置**。
 *
 * 留空 = 各用各的应用私有目录（订阅 `files/rss/<源 id>/`、网盘 `files/online/`）；
 * 选了之后两边新落盘的文件都写进这个用户选的目录，在文件管理器/相册里可见。
 * 以前是两个键（`rss_download_dir` / `webdav_download_dir`），用户要在设置里改
 * 两次、还经常只改了一个；现在合并成一个。
 *
 * 读/存/授权/取显示名都委托给 [SafTreeDir]。
 */
object RssDownloadDir {

    const val KEY = "rss_download_dir"

    /** Persisted tree URI, or "" for the app-private default. */
    suspend fun load(context: Context): String = SafTreeDir.load(context, KEY)

    /**
     * 一次性迁移的决策（纯函数，便于单测）：旧「网盘下载位置」的值要不要并进 [KEY]。
     *
     * 返回非 null = 该写进 [KEY]；返回 null = 不用动（新键已有值，或者旧键本来就没值）。
     */
    fun mergeLegacyValue(shared: String?, legacy: String?): String? =
        if (shared.isNullOrBlank() && !legacy.isNullOrBlank()) legacy else null

    suspend fun save(context: Context, treeUri: String) = SafTreeDir.save(context, KEY, treeUri)

    /** Keeps the read/write grant across restarts (must be called from the picker). */
    fun persist(context: Context, treeUri: Uri) = SafTreeDir.persist(context, treeUri)

    /** Folder name shown in settings ("Download" / "壁纸" …). */
    fun displayName(treeUri: String): String = SafTreeDir.displayName(treeUri)

    /**
     * True when [childUri] is a document inside the [treeUri] tree. Used before
     * deleting: only files in the folder the user handed us are touched.
     */
    fun isInside(treeUri: String, childUri: String): Boolean {
        if (treeUri.isBlank() || !childUri.startsWith("content://")) return false
        return try {
            val treeId = DocumentsContract.getTreeDocumentId(Uri.parse(treeUri))
            val childId = DocumentsContract.getDocumentId(Uri.parse(childUri))
            treeId.isNotBlank() && (childId == treeId || childId.startsWith("$treeId/"))
        } catch (_: Throwable) {
            false
        }
    }
}
