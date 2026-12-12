package com.wallpaperswitcher.engine

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.File
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * SMB/CIFS（网上邻居）客户端：**只做三件事** —— 列一层目录、把文件流式下载下来、
 * 开一个随时可 seek 的随机读句柄（视频拖动 / zip 中央目录要用）。
 *
 * 为什么从 jcifs-ng 换成 smbj（2026-12-09，实测）：
 *
 *  - 用户的 Windows 主机 `//192.168.0.230/图片` 只允许**空密码的 guest 会话**。
 *    jcifs-ng 在密码为空时会把请求退化成"匿名"，服务端对匿名一律
 *    `STATUS_ACCESS_DENIED`；用户名填 guest 也报 `Logon failure`。同一个服务端，
 *    Samba 的 `smbclient -U guest% -m SMB3` 能正常列目录（274 个文件），说明是
 *    客户端实现的问题，不是权限问题。
 *  - smbj 用标准 NTLMv2 计算空密码响应，`user=guest / password 空` 在 SMB 3.1.1
 *    下直接通过（同一个 JVM 里实测 entries=274）。
 *  - 顺带拿到 SMB 3.1.1 与正确的 UTF-16 共享名处理，中文共享名 `图片` 不再出问题。
 *
 * 设计取舍：
 *  - **不缓存会话**：NAS/Windows 休眠、手机切网都会让会话失效，复用反而要处理过期。
 *    目录列表已经有磁盘缓存（[OnlineBrowseCache]），重复打开不会再连。
 *  - 超时全部交给 smbj 的 `withTimeout` / `withSoTimeout`：断线的 NAS 最多耗一次
 *    超时，不会把浏览界面挂死。
 *  - **空用户名 → 先按 guest 登录，失败才退回匿名**：Windows 不接受真正的匿名会话，
 *    而 Samba / 群晖上 guest 与匿名等价，这个顺序两边都能通。
 *
 * URI 形态：`smb://host/share/sub/dir/`（目录带尾部斜杠，和 WebDAV 的 href 习惯一致）。
 */
internal object SmbClient {

    const val SCHEME = "smb://"

    /** 连接/读超时：NAS 休眠唤醒通常 3~8s，20s 足够且不会让人等太久。 */
    private const val TIMEOUT_MS = 20_000L

    private const val COPY_BUFFER = 64 * 1024

    /** 一层目录里的原始条目（还没映射成浏览页的 Entry）。 */
    data class RawEntry(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modifiedMs: Long,
    )

    class SmbBrowseException(val reason: String) : Exception(reason)

    /** 这个 URL 是不是 SMB（其它协议一律返回 false，交回原有链路）。 */
    fun isSmb(url: String?): Boolean =
        url != null && url.trim().startsWith(SCHEME, ignoreCase = true)

    /**
     * 规范化来源地址：`smb://host/share[/sub]` → 末尾补 `/`。
     *
     * host 或 share 缺失、出现别的 scheme 时返回 null（界面会显示 bad_url）。
     */
    fun normalizeBase(url: String): String? {
        val trimmed = url.trim()
        if (!isSmb(trimmed)) return null
        val parts = trimmed.substring(SCHEME.length)
            .split('/')
            .filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val sb = StringBuilder(SCHEME)
        sb.append(parts[0]).append('/').append(parts[1]).append('/')
        if (parts.size > 2) sb.append(parts.drop(2).joinToString("/")).append('/')
        return sb.toString()
    }

    /**
     * 把来源里配置的"目录"规范成共享内的子目录。
     *
     * 地址里已经写了共享名时（`smb://host/图片`），用户很容易把共享名再填进
     * "目录"，于是拼出共享内的 `图片/图片`，服务端回 STATUS_OBJECT_NAME_NOT_FOUND，
     * 浏览页显示"读取失败：not_found"（2026-12-09 真机实测踩到）。这里把与共享名
     * 重复的前缀摘掉，两种填法都能落到共享根。
     */
    fun normalizeSubPath(url: String, configured: String): String {
        val raw = configured.trim().trim('/')
        val base = normalizeBase(url) ?: return raw
        // `smb://host/share/...` → 第 0 段是 host、第 1 段才是共享名。
        val share = base.removePrefix(SCHEME).trim('/').split('/').getOrNull(1) ?: return raw
        return when {
            share.isEmpty() -> raw
            raw == share -> ""
            raw.startsWith("$share/") -> raw.removePrefix("$share/")
            else -> raw
        }
    }

    /** `base` + 相对路径 → 目录 URL（保证尾部斜杠）。 */
    fun childUrl(base: String, path: String): String {
        val normalizedBase = normalizeBase(base) ?: return base
        val rel = path.trim().trim('/')
        return if (rel.isEmpty()) normalizedBase else normalizedBase + rel + "/"
    }

    /**
     * 随机读句柄：视频拖动（ExoPlayer 的 Range）与 zip 中央目录读取都走它。
     *
     * SMB2 支持带偏移的 READ，所以这里不需要"下载整段"；调用方只需给出
     * `(fileOffset, bufferOffset, length)`。[close] 会把 file / share / session /
     * connection 整条链路关掉（smbj 的会话是显式对象，漏关会积压连接）。
     */
    class RandomHandle internal constructor(
        private val connection: Connection,
        private val session: Session,
        private val share: DiskShare,
        private val file: com.hierynomus.smbj.share.File,
        private val endOfFile: Long,
    ) {
        /** 文件字节数。 */
        fun length(): Long = endOfFile

        /** 从 [fileOffset] 读 [length] 字节到 [buffer] 的 [bufferOffset]；返回实际读到的字节数。 */
        fun read(buffer: ByteArray, bufferOffset: Int, length: Int, fileOffset: Long): Int {
            if (length <= 0) return 0
            if (fileOffset >= endOfFile) return 0
            val capped = minOf(length.toLong(), endOfFile - fileOffset).toInt()
            return file.read(buffer, fileOffset, bufferOffset, capped)
        }

        fun close() {
            runCatching { file.close() }
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
        }
    }

    // ------------------------------------------------------------------ 内部

    private fun config(): SmbConfig = SmbConfig.builder()
        .withTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .withSoTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private class Target(val host: String, val share: String, val relPath: String)

    /** `smb://host/share/sub/dir/` → host / share / `sub/dir`。 */
    private fun parse(url: String): Target? {
        val trimmed = url.trim()
        if (!isSmb(trimmed)) return null
        val parts = trimmed.substring(SCHEME.length).split('/').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        return Target(
            host = parts[0],
            share = parts[1],
            relPath = if (parts.size > 2) parts.drop(2).joinToString("/") else "",
        )
    }

    /**
     * 建会话。用户名留空时先按 `guest` 试，失败再退回匿名。
     *
     * Windows 只接受带用户名的 guest 会话（空密码）；群晖 / Samba 上两者都能通。
     */
    private fun authenticate(client: SMBClient, host: String, user: String, password: String): Session {
        val name = user.trim()
        if (name.isNotEmpty()) {
            val conn = client.connect(host)
            return conn.authenticate(AuthenticationContext(name, password.toCharArray(), ""))
        }
        // 空用户名：guest 优先。
        val guestConn = client.connect(host)
        try {
            return guestConn.authenticate(AuthenticationContext("guest", CharArray(0), ""))
        } catch (_: SMBApiException) {
            runCatching { guestConn.close() }
        }
        val anonConn = client.connect(host)
        return anonConn.authenticate(AuthenticationContext.anonymous())
    }

    /** 打开 `url` 指向的共享，执行 [block]（参数是共享句柄与相对共享根的路径）。 */
    private fun <T> withShare(
        url: String,
        user: String,
        password: String,
        block: (DiskShare, String) -> T,
    ): T {
        val target = parse(url) ?: throw SmbBrowseException("bad_url")
        val client = SMBClient(config())
        var connection: Connection? = null
        var session: Session? = null
        var share: DiskShare? = null
        try {
            connection = client.connect(target.host)
            session = authenticate(client, target.host, user, password)
            share = try {
                session.connectShare(target.share) as? DiskShare
                    ?: throw SmbBrowseException("not_a_directory")
            } catch (e: SMBApiException) {
                throw SmbBrowseException(reasonOf(e))
            }
            return block(share, target.relPath)
        } catch (e: SmbBrowseException) {
            throw e
        } catch (e: SMBApiException) {
            throw SmbBrowseException(reasonOf(e))
        } catch (_: Throwable) {
            throw SmbBrowseException("network")
        } finally {
            runCatching { share?.close() }
            runCatching { session?.close() }
            runCatching { connection?.close() }
            runCatching { client.close() }
        }
    }

    /** smbj 的 NT 状态 → 界面用的稳定 reason。 */
    private fun reasonOf(e: SMBApiException): String {
        com.wallpaperswitcher.util.AppLog.w("SmbClient", "SMBApiException ${e.status} ${e.message}")
        return when (e.status) {
        com.hierynomus.mserref.NtStatus.STATUS_ACCESS_DENIED,
        com.hierynomus.mserref.NtStatus.STATUS_LOGON_FAILURE,
        com.hierynomus.mserref.NtStatus.STATUS_ACCOUNT_DISABLED,
        -> "auth"
        com.hierynomus.mserref.NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
        com.hierynomus.mserref.NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
        com.hierynomus.mserref.NtStatus.STATUS_BAD_NETWORK_NAME,
        -> "not_found"
        else -> "network"
        }
    }

    // ------------------------------------------------------------------ 对外

    /**
     * 列一层目录。
     *
     * @param baseUrl 已规范化的 `smb://host/share/`（[normalizeBase] 的产物）
     * @param path 相对共享根的目录路径（`""` = 共享根；`"a/b/"` 也可以）
     * @return 目录在前、按名字排序的条目；隐藏项（`.` 开头）已过滤
     */
    fun list(baseUrl: String, path: String, user: String, password: String): List<RawEntry> {
        val url = childUrl(baseUrl, path)
        return withShare(url, user, password) { share, relPath ->
            val dir = relPath.trim('/')
            val exists = try {
                share.folderExists(dir)
            } catch (e: SMBApiException) {
                throw SmbBrowseException(reasonOf(e))
            }
            if (!exists) throw SmbBrowseException("not_found")
            val infos: List<FileIdBothDirectoryInformation> = try {
                share.list(dir)
            } catch (e: SMBApiException) {
                throw SmbBrowseException(reasonOf(e))
            }
            val out = ArrayList<RawEntry>(infos.size)
            for (info in infos) {
                val name = info.fileName.trimEnd('/')
                if (name.isEmpty() || name == "." || name == "..") continue
                // 隐藏文件（`.DS_Store`、`.snapshot` 之类）不进列表。
                if (name.startsWith(".")) continue
                val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                out.add(
                    RawEntry(
                        name = name,
                        isDir = isDir,
                        size = if (isDir) 0L else info.endOfFile,
                        modifiedMs = runCatching { info.lastWriteTime.toEpochMillis() }.getOrDefault(0L),
                    )
                )
            }
            // 目录在前、同类按名字排序：浏览页的"目录 / 媒体"分组顺序因此稳定。
            out.sortWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
            out
        }
    }

    /**
     * 把 [url] 流式下载到 [sink]（调用方给的是临时文件，成功后自己改名）。
     *
     * 护栏与 WebDAV 下载一致：
     *  - `maxBytes > 0` 时超限立刻中止（图片 100MB / 视频不限）；
     *  - 服务端给了长度就必须下满，否则按"不完整"报错——半截视频存下来会变成
     *    黑屏但有声音。
     */
    fun download(
        url: String,
        user: String,
        password: String,
        sink: File,
        maxBytes: Long,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        /** 可选：边下边算内容摘要（入库去重键），省一遍读盘。 */
        digest: java.security.MessageDigest? = null,
    ) {
        withShare(url, user, password) { share, relPath ->
            val path = relPath.trim('/')
            if (path.isEmpty()) throw SmbBrowseException("not_found")
            val remote = try {
                share.openFile(
                    path,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                    SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                )
            } catch (e: SMBApiException) {
                throw SmbBrowseException(reasonOf(e))
            }
            try {
                val total = runCatching { remote.fileInformation.standardInformation.endOfFile }
                    .getOrDefault(0L)
                if (maxBytes > 0 && total > maxBytes) throw SmbBrowseException("too_large")
                remote.inputStream.use { input ->
                    sink.outputStream().use { output ->
                        val buffer = ByteArray(COPY_BUFFER)
                        var done = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest?.update(buffer, 0, read)
                            done += read
                            if (maxBytes > 0 && done > maxBytes) {
                                throw SmbBrowseException("too_large")
                            }
                            onProgress(done, total)
                        }
                        if (total > 0L && done != total) throw SmbBrowseException("incomplete")
                    }
                }
            } finally {
                runCatching { remote.close() }
            }
        }
    }

    /**
     * 打开随机读句柄（视频拖动 / zip 中央目录）。
     *
     * 连接与会话随句柄一起保留，[RandomHandle.close] 才释放——调用方必须关。
     */
    fun openRandom(url: String, user: String, password: String): RandomHandle {
        val target = parse(url) ?: throw SmbBrowseException("bad_url")
        val path = target.relPath.trim('/')
        if (path.isEmpty()) throw SmbBrowseException("not_found")
        val client = SMBClient(config())
        var connection: Connection? = null
        var session: Session? = null
        var share: DiskShare? = null
        var file: com.hierynomus.smbj.share.File? = null
        try {
            connection = client.connect(target.host)
            session = authenticate(client, target.host, user, password)
            share = session.connectShare(target.share) as? DiskShare
                ?: throw SmbBrowseException("not_a_directory")
            file = share.openFile(
                path,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
            )
            val size = runCatching { file.fileInformation.standardInformation.endOfFile }
                .getOrDefault(0L)
            return RandomHandle(connection, session, share, file, size)
        } catch (e: SmbBrowseException) {
            runCatching { file?.close() }
            runCatching { share?.close() }
            runCatching { session?.close() }
            runCatching { connection?.close() }
            runCatching { client.close() }
            throw e
        } catch (e: SMBApiException) {
            runCatching { file?.close() }
            runCatching { share?.close() }
            runCatching { session?.close() }
            runCatching { connection?.close() }
            runCatching { client.close() }
            throw SmbBrowseException(reasonOf(e))
        } catch (_: Throwable) {
            runCatching { file?.close() }
            runCatching { share?.close() }
            runCatching { session?.close() }
            runCatching { connection?.close() }
            runCatching { client.close() }
            throw SmbBrowseException("network")
        }
    }
}
