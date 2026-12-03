package com.wallpaperswitcher.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ZipCrypto（PKZIP 传统加密）解密。
 *
 * 真机图包是这种加密：`flags=9`、`head=` 随机字节、`inflate` 抛 DataFormatException。
 * 测试资源 `zipcrypto.zip` 是用 `zip -P secret123` 生成的真实加密包（不是自己加密
 * 自己解，避免算法写错还自洽）。
 */
class ZipCryptoTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun encryptedZip(): File {
        val bytes = javaClass.classLoader!!.getResourceAsStream("zipcrypto.zip")
            ?.readBytes() ?: error("测试资源 zipcrypto.zip 丢失")
        val file = File(tmp.root, "enc.zip")
        file.writeBytes(bytes)
        return file
    }

    @Test
    fun `right password decrypts the entry`() {
        val file = encryptedZip()
        val src = FileRangeSource(file)
        try {
            val entry = RemoteZip.entries(src).first { it.leaf == "a.txt" }
            assertTrue("资源包应当带加密位", entry.isEncrypted)
            val bytes = RemoteZip.read(src, entry, password = "secret123")
            assertEquals("hello zipcrypto 你好 world\n", String(bytes, Charsets.UTF_8))
        } finally {
            src.close()
        }
    }

    @Test
    fun `wrong password is reported as wrong_password`() {
        val file = encryptedZip()
        val src = FileRangeSource(file)
        try {
            val entry = RemoteZip.entries(src).first { it.leaf == "a.txt" }
            var message: String? = null
            try {
                RemoteZip.read(src, entry, password = "nope")
            } catch (t: ZipFormatException) {
                message = t.message
            }
            assertEquals("wrong_password", message)
        } finally {
            src.close()
        }
    }

    @Test
    fun `missing password is reported as password_required`() {
        val file = encryptedZip()
        val src = FileRangeSource(file)
        try {
            val entry = RemoteZip.entries(src).first { it.leaf == "a.txt" }
            var message: String? = null
            try {
                RemoteZip.read(src, entry)
            } catch (t: ZipFormatException) {
                message = t.message
            }
            assertEquals("password_required", message)
        } finally {
            src.close()
        }
    }
}
