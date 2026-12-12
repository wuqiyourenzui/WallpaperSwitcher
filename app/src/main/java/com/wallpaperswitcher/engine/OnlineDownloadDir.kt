package com.wallpaperswitcher.engine

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.wallpaperswitcher.util.AppLog
import java.io.File

/**
 * 网盘（WebDAV）下载文件的落点：应用私有目录 `files/online/<源 id>/`，或用户自选的
 * SAF 目录 —— **和订阅导入用同一个目录设置**（[RssDownloadDir.KEY]）。
 *
 * 以前这里是独立的 `webdav_download_dir` 键，用户得在设置里改两处才能让两类文件
 * 落到一起；现在只有一处。旧键的值由 [RssDownloadDir.load] 在首次读取时并进来。
 *
 * 只保留"把私有文件复制进树"这一份网盘专属逻辑。
 */
object OnlineDownloadDir {

    /** 与订阅共用同一个键 —— 网盘下载位置不再单独设置。 */
    const val KEY = RssDownloadDir.KEY

    suspend fun load(context: Context): String = RssDownloadDir.load(context)

    suspend fun save(context: Context, treeUri: String) = RssDownloadDir.save(context, treeUri)

    fun persist(context: Context, treeUri: Uri) = SafTreeDir.persist(context, treeUri)

    /** 设置页显示的目录名（空串 = 用应用私有目录）。 */
    fun displayName(treeUri: String): String = SafTreeDir.displayName(treeUri)

    /**
     * 把已下载到私有目录的 [file] 复制进用户选的目录，返回 `content://` 地址。
     *
     * 失败（没权限/目录被删）返回 null，调用方保留私有文件即可 —— 不因为"挪不过去"
     * 而丢掉已经下好的几百 MB。
     */
    fun copyIntoTree(
        context: Context,
        treeUri: String,
        file: File,
        displayName: String,
        mime: String,
    ): Uri? {
        if (treeUri.isBlank() || !file.exists()) {
            AppLog.d(TAG, "skip copy: treeBlank=${treeUri.isBlank()} fileExists=${file.exists()}")
            return null
        }
        // createDocument 只接受**具体** MIME：`image/*` / `video/*` 这种通配符在多数
        // DocumentsProvider 上直接抛 IllegalArgumentException —— 之前就是这么静默失败、
        // 用户看到"文件没进目录"。
        val concreteMime = concreteMimeOf(file, displayName, mime)
        return try {
            val tree = Uri.parse(treeUri)
            // createDocument 要的是**文档** URI，而设置里存的是**树** URI
            // （content://…/tree/primary%3A解压）。直接传树 URI 会抛
            // "IllegalArgumentException: Invalid URI"（真机日志原话），文件就永远进不去。
            // 先把树 ID 转成"该树根目录"的文档 URI。
            val rootDocId = DocumentsContract.getTreeDocumentId(tree)
            val parentDoc = DocumentsContract.buildDocumentUriUsingTree(tree, rootDocId)
            val doc = DocumentsContract.createDocument(
                context.contentResolver,
                parentDoc,
                concreteMime,
                displayName,
            ) ?: run {
                AppLog.w(TAG, "createDocument returned null (mime=$concreteMime)")
                return null
            }
            context.contentResolver.openOutputStream(doc)?.use { out ->
                // 1MB 一块（理由同 RssMediaImporter.publishToTree：SAF 每次 write 都是
                // 一次 binder 调用，8KB 默认缓冲下大视频的"复制"比下载还慢）。
                file.inputStream().use { input ->
                    val buffer = ByteArray(1 shl 20)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                }
            } ?: run {
                AppLog.w(TAG, "openOutputStream returned null for $doc")
                return null
            }
            AppLog.d(TAG, "copied ${file.length() / 1024}KB -> $doc (mime=$concreteMime)")
            doc
        } catch (t: Throwable) {
            AppLog.w(TAG, "copyIntoTree failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /** 从文件名/给定 MIME 推一个**具体**类型；推不出用 application/octet-stream。 */
    private fun concreteMimeOf(file: File, displayName: String, hint: String): String {
        if (hint.isNotBlank() && !hint.contains('*')) return hint
        val ext = displayName.substringAfterLast('.', "")
            .ifBlank { file.extension }
            .lowercase()
        val byMap = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        if (!byMap.isNullOrBlank()) return byMap
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "m4v" -> "video/x-m4v"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> "application/octet-stream"
        }
    }

    private const val TAG = "OnlineDownloadDir"
}
