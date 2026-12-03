package com.wallpaperswitcher.engine

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * SMB 的端到端用例：真的连一个 SMB 服务列目录、下文件。
 *
 * 默认环境（CI / 手机上跑单测）没有 SMB 服务，这条用例会**跳过**；开发机上可以这样起一个：
 *
 * ```sh
 * apt-get install -y samba
 * mkdir -p /srv/smbtest/2026   # 放几张图 + 子目录
 * # smb.conf: [test] path=/srv/smbtest read only=yes guest ok=yes
 * /usr/sbin/smbd -F --no-process-group
 * ```
 *
 * 它检查的是 jcifs 那一层真正容易出错的地方：guest 认证、目录/文件区分、
 * 中文/特殊名字、长度与 `lastModified`，以及流式下载的字节数。
 */
class SmbIntegrationTest {

    private fun serverUp(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 445), 700) }
        true
    } catch (_: Throwable) {
        false
    }

    @Test
    fun `lists and downloads through a real smb server`() {
        assumeTrue("本地 445 没有 SMB 服务，跳过 SMB 端到端用例", serverUp())
        val base = SmbClient.normalizeBase("smb://127.0.0.1/test/")
        assertTrue("base 规范化失败", base != null)
        val root = SmbClient.list(base!!, "", "", "")
        assertTrue("应能看到子目录 2026", root.any { it.isDir && it.name == "2026" })
        assertTrue("应能看到 01-red.jpg", root.any { it.name == "01-red.jpg" && !it.isDir })
        // 隐藏文件不进列表
        assertTrue("隐藏文件应被过滤", root.none { it.name.startsWith(".") })
        // 目录在前
        assertEquals("目录应排在文件前", true, root.first().isDir)

        val sub = SmbClient.list(base, "2026", "", "")
        assertTrue(sub.any { it.name == "03-blue.jpg" })
        assertTrue(sub.any { it.name == "04-gray.png" })

        // 流式下载 + 大小/摘要
        val target = Files.createTempFile("smb-it", ".jpg").toFile()
        try {
            val digest = Hashes.sha256Digest()
            var lastDone = 0L
            SmbClient.download(
                url = base + "01-red.jpg",
                user = "",
                password = "",
                sink = target,
                maxBytes = 50L * 1024 * 1024,
                onProgress = { done, _ -> lastDone = done },
                digest = digest,
            )
            val expected = root.first { it.name == "01-red.jpg" }.size
            assertTrue("下载为空", target.length() > 0L)
            assertEquals("字节数应与列表一致", expected, target.length())
            assertEquals("进度应到末字节", target.length(), lastDone)
            assertEquals("摘要应为 64 位 hex", 64, Hashes.finishHex(digest).length)
        } finally {
            target.delete()
        }
    }

    @Test
    fun `data source seeks and reads the requested byte range`() {
        assumeTrue("本地 445 没有 SMB 服务，跳过 SMB 端到端用例", serverUp())
        // 用本地副本做基准：这条用例只在"测试机就是 SMB 服务端"时跑（见类注释）。
        val local = java.io.File("/srv/smbtest/2026/03-blue.jpg")
        assumeTrue("本机没有 /srv/smbtest 的测试文件，跳过", local.isFile)
        val expected = local.readBytes()
        // 用 SmbRangeReader（media3 DataSource 的核心）而不是 DataSpec：
        // DataSpec 内部用 android.net.Uri，在 JVM 单测里是桩。
        val reader = SmbRangeReader()
        try {
            // 模拟 ExoPlayer 的一次 Range 读取：偏移 100，长度 50
            assertEquals(
                "open 应返回可用字节数",
                50L,
                reader.open("smb://127.0.0.1/test/2026/03-blue.jpg", 100L, 50L, "", ""),
            )
            val buffer = ByteArray(50)
            var read = 0
            while (read < 50) {
                val n = reader.readInto(buffer, read, 50 - read)
                if (n <= 0) break
                read += n
            }
            assertEquals("应读满 50 字节", 50, read)
            org.junit.Assert.assertArrayEquals(
                "Seek 之后读到的内容必须和本地文件对应偏移一致",
                expected.copyOfRange(100, 150),
                buffer,
            )
        } finally {
            reader.close()
        }
    }

    @Test
    fun `data source reports the whole file when length is unknown`() {
        assumeTrue("本地 445 没有 SMB 服务，跳过 SMB 端到端用例", serverUp())
        val local = java.io.File("/srv/smbtest/2026/03-blue.jpg")
        assumeTrue("本机没有 /srv/smbtest 的测试文件，跳过", local.isFile)
        val reader = SmbRangeReader()
        try {
            // length = -1（media3 的 LENGTH_UNSET）：open 应回整份文件大小
            //（ExoPlayer 用它算总时长与进度条）
            assertEquals(
                local.length(),
                reader.open("smb://127.0.0.1/test/2026/03-blue.jpg", 0L, -1L, "", ""),
            )
        } finally {
            reader.close()
        }
    }

    @Test
    fun `lists with NTLM credentials`() {
        assumeTrue("本地 445 没有 SMB 服务，跳过 SMB 端到端用例", serverUp())
        val base = SmbClient.normalizeBase("smb://127.0.0.1/test/")!!
        // 这条用例覆盖 NTLM 那条路（匿名走的是同一套协商，但账号/密码会真正
        // 触发 MD4 口令散列 —— 真机上的 NoSuchAlgorithmException: MD4 就是这里）。
        val entries = SmbClient.list(base, "", "smbtest", "smbtest123")
        assertTrue("凭据登录后应能看到文件", entries.any { it.name == "01-red.jpg" })
    }

    @Test
    fun `wrong password is reported as auth`() {
        assumeTrue("本地 445 没有 SMB 服务，跳过 SMB 端到端用例", serverUp())
        val base = SmbClient.normalizeBase("smb://127.0.0.1/test/")!!
        val error = runCatching {
            SmbClient.list(base, "", "smbtest", "definitely-wrong")
        }.exceptionOrNull()
        assertTrue("应抛 SmbBrowseException，实际 $error", error is SmbClient.SmbBrowseException)
        assertEquals("auth", (error as SmbClient.SmbBrowseException).reason)
    }

    @Test
    fun `missing directory reports not_found instead of hanging`() {
        assumeTrue("本地 445 没有 SMB 服务，跳过 SMB 端到端用例", serverUp())
        val base = SmbClient.normalizeBase("smb://127.0.0.1/test/")!!
        val error = runCatching { SmbClient.list(base, "no-such-dir", "", "") }
            .exceptionOrNull()
        assertTrue("应抛 SmbBrowseException，实际 $error", error is SmbClient.SmbBrowseException)
        assertEquals("not_found", (error as SmbClient.SmbBrowseException).reason)
    }
}
