package com.wallpaperswitcher.engine

/**
 * PKZIP 传统加密（ZipCrypto）。
 *
 * ## 为什么需要它
 *
 * 网盘上这批图包是 **ZipCrypto 加密**的：`flags=9`（bit0 加密 + bit3 数据描述符），
 * 条目数据前 12 字节是随机加密头，后面才是被加密的 deflate 流。不做解密就只能
 * 报"打不开"——真机日志里 `inflate` 抛 `DataFormatException`、`head=` 全是随机
 * 字节，就是这一种。
 *
 * 注意它**不是** AES（WinZip AES 的 method 是 99，本条是 8）。两者的头部结构
 * 完全不同，别混。
 *
 * ## 算法
 *
 * 三个 32 位密钥，用密码逐字节初始化，之后每解一个字节都推进一次状态。
 * 公开算法（PKWARE APPNOTE 6.1），纯整数运算，可单测。
 */
object ZipCrypto {

    private val crcTable = IntArray(256) { i ->
        var c = i
        repeat(8) {
            c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1
        }
        c
    }

    /** 加密头长度：解密后这 12 字节要丢掉，剩下的才是压缩数据。 */
    const val HEADER_BYTES = 12

    /** 一次解密用的密钥状态；一个条目一份。 */
    class Keys(password: ByteArray) {
        private var k0 = 0x12345678
        private var k1 = 0x23456789
        private var k2 = 0x34567890

        init {
            for (b in password) updateKeys(b.toInt() and 0xFF)
        }

        private fun updateKeys(c: Int) {
            k0 = crc32(k0, c)
            k1 = (k1 + (k0 and 0xFF)) * 134775813 + 1
            k2 = crc32(k2, (k1 ushr 24) and 0xFF)
        }

        private fun decryptByte(): Int {
            val temp = (k2 or 2) and 0xFFFF
            return ((temp * (temp xor 1)) ushr 8) and 0xFF
        }

        /** 原地解密（密文 → 明文）。 */
        fun decrypt(buffer: ByteArray) {
            for (i in buffer.indices) {
                val c = buffer[i].toInt() and 0xFF
                val p = (c xor decryptByte()) and 0xFF
                updateKeys(p)
                buffer[i] = p.toByte()
            }
        }
    }

    private fun crc32(crc: Int, c: Int): Int =
        (crc ushr 8) xor crcTable[(crc xor c) and 0xFF]

    /**
     * 只校验密码对不对：读 12 字节加密头解密，比对第 12 字节。
     *
     * PKZIP 允许两种校验字节：CRC 高字节，或修改时间高字节。不同打包器用的不一样，
     * 两种都认。这一步不读图，一次 Range 请求就能判断密码，进包时用它。
     */
    fun verifyPassword(
        encryptedHeader: ByteArray,
        password: String,
        crc: Long,
        modTime: Int,
    ): Boolean {
        if (encryptedHeader.size < HEADER_BYTES) return false
        val buf = encryptedHeader.copyOf(HEADER_BYTES)
        Keys(password.toByteArray(Charsets.UTF_8)).decrypt(buf)
        val check = buf[HEADER_BYTES - 1].toInt() and 0xFF
        val byCrc = (crc ushr 24).toInt() and 0xFF
        val byTime = (modTime ushr 8) and 0xFF
        return check == byCrc || check == byTime
    }

    /**
     * 解密一个条目，返回**去掉 12 字节加密头之后**的数据。
     *
     * 这里不做口令校验字节的比对：PKZIP 允许用 CRC 高字节**或**修改时间高字节做
     * 校验，不同打包器（zip / 7-Zip / 各家手机工具）用的不一样，按 CRC 硬比会把
     * "密码对的包"判成密码错。真正的判定交给下一层 `inflate`：
     * 解得出就是密码对，解不出就是密码错。
     */
    fun decryptEntry(encrypted: ByteArray, password: String): ByteArray {
        if (encrypted.size <= HEADER_BYTES) throw ZipFormatException("encrypted_too_short")
        val buf = encrypted.copyOf()
        Keys(password.toByteArray(Charsets.UTF_8)).decrypt(buf)
        return buf.copyOfRange(HEADER_BYTES, buf.size)
    }
}
