package com.wallpaperswitcher.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HLS AES-128：Pornhub 这类源的分片是加密的，之前"遇到加密清单就放弃"，
 * 表现是「添加到分组失败」。这里把解析、IV 推导、解密三件纯计算钉住。
 */
class HlsCryptoTest {

    private val key = ByteArray(16) { (it + 1).toByte() }

    @Test
    fun `parses METHOD URI and IV`() {
        val line = """#EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x000102030405060708090A0B0C0D0E0F"""
        val parsed = HlsCrypto.parseKeyLine(line) { base ->
            if (base.startsWith("http")) base else "https://cdn.example.com/hls/$base"
        }
        assertEquals("AES-128", parsed.method)
        assertTrue(parsed.isAes128)
        assertEquals("https://cdn.example.com/hls/key.bin", parsed.uri)
        assertEquals(16, parsed.iv?.size)
        assertEquals(0x0F.toByte(), parsed.iv!![15])
    }

    @Test
    fun `METHOD=NONE clears the key`() {
        val parsed = HlsCrypto.parseKeyLine("#EXT-X-KEY:METHOD=NONE") { it }
        assertTrue(parsed.isNone)
        assertEquals(null, parsed.uri)
        assertEquals(null, parsed.iv)
    }

    @Test
    fun `key line without IV leaves it null so sequence is used`() {
        val parsed = HlsCrypto.parseKeyLine("""#EXT-X-KEY:METHOD=AES-128,URI="k""") { it }
        assertEquals("k", parsed.uri)
        assertEquals(null, parsed.iv)
    }

    @Test
    fun `sequence iv is big endian 128 bit`() {
        val iv = HlsCrypto.sequenceIv(baseSequence = 0, index = 5)
        assertEquals(16, iv.size)
        assertEquals(5.toByte(), iv[15])
        assertEquals(0.toByte(), iv[0])
        val big = HlsCrypto.sequenceIv(baseSequence = 0x0100, index = 0)
        assertEquals(1.toByte(), big[14])
        assertEquals(0.toByte(), big[15])
    }

    @Test
    fun `decrypts a real aes-128-cbc payload`() {
        val plain = ByteArray(4096) { (it % 251).toByte() }
        val iv = HlsCrypto.sequenceIv(0, 0)
        val cipherText = HlsCrypto.encryptForTest(key, iv, plain)
        // PKCS#7 会补到 16 的整数倍，密文比明文长。
        assertTrue(cipherText.size > plain.size)
        assertArrayEquals(plain, HlsCrypto.decryptSegment(key, iv, cipherText))
    }

    @Test
    fun `rejects keys that are not 16 bytes`() {
        assertTrue(HlsCrypto.isValidAes128Key(key))
        assertTrue(!HlsCrypto.isValidAes128Key(ByteArray(8)))
        assertTrue(!HlsCrypto.isValidAes128Key(null))
    }

    @Test
    fun `hex parsing tolerates prefix and odd length`() {
        assertArrayEquals(byteArrayOf(0x0A, 0x0B), HlsCrypto.hexToBytes("0x0A0B"))
        assertArrayEquals(byteArrayOf(0x05), HlsCrypto.hexToBytes("5"))
    }
}
