package com.wallpaperswitcher.engine

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * HLS 的 AES-128 加密分片：解析 `#EXT-X-KEY` 并解密单个分片。
 *
 * 为什么需要它：不少站点（Pornhub 这类）的 m3u8 是 `METHOD=AES-128` 的，key 放在
 * `#EXT-X-KEY` 的 `URI` 里、IV 要么显式给出、要么按 HLS 规范用"媒体序号"推出来。
 * 之前遇到加密清单直接放弃（`hls playlist is encrypted - skipped`），表现出来就是
 * 「添加到分组失败」—— 用户报的 Pornhub 源就是这个。
 *
 * 纯计算、不碰网络：取 key 由调用方做（它要带 Referer/Cookie），这里只负责
 * 拿 key + iv + 密文算出明文，便于单测（见 HlsCryptoTest）。
 */
internal object HlsCrypto {

    /** `#EXT-X-KEY` 解析结果。 */
    data class Key(
        /** NONE / AES-128 / SAMPLE-AES。 */
        val method: String,
        /** key 的地址（已按清单地址解析成绝对 URL）；METHOD=NONE 时为 null。 */
        val uri: String?,
        /** 清单里显式给的 IV（16 字节）；没给时为 null，要按序号推。 */
        val iv: ByteArray?,
    ) {
        val isNone: Boolean get() = method.equals("NONE", ignoreCase = true)
        val isAes128: Boolean get() = method.equals("AES-128", ignoreCase = true)
    }

    /**
     * 解析一行 `#EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x000102...`。
     *
     * @param resolve 把清单里的相对 URI 变成绝对地址（调用方传进来）。
     */
    fun parseKeyLine(line: String, resolve: (String) -> String): Key {
        val attrs = line.substringAfter("#EXT-X-KEY:", "")
        val method = attribute(attrs, "METHOD") ?: "AES-128"
        if (method.equals("NONE", ignoreCase = true)) return Key("NONE", null, null)
        val uri = attribute(attrs, "URI")?.let(resolve)
        val ivHex = attribute(attrs, "IV")
        return Key(method, uri, ivHex?.let(::hexToBytes))
    }

    /** 取 `name=value` / `name="value"`；找不到返回 null。 */
    fun attribute(attrs: String, name: String): String? {
        val match = Regex("""(?:^|,)\s*$name=("[^"]*"|[^,]*)""").find(attrs) ?: return null
        return match.groupValues[1].trim().trim('"').ifEmpty { null }
    }

    /** `0x000102…` / `000102…` → 字节数组；长度为奇数时左边补 0。 */
    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().removePrefix("0x").removePrefix("0X")
        val padded = if (clean.length % 2 == 0) clean else "0$clean"
        val out = ByteArray(padded.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(padded[i * 2], 16) shl 4) +
                Character.digit(padded[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    /**
     * 清单没给 IV 时，按 HLS 规范（RFC 8216 §5.2）用**媒体序号**当 IV：
     * 128 位大端整数。`baseSequence` 是清单里 `#EXT-X-MEDIA-SEQUENCE` 的值
     * （没有就是 0），[index] 是这一分片在清单里的下标。
     */
    fun sequenceIv(baseSequence: Long, index: Int): ByteArray {
        val sequence = baseSequence + index
        val iv = ByteArray(16)
        var value = sequence
        for (i in 15 downTo 8) {
            iv[i] = (value and 0xFF).toByte()
            value = value shr 8
        }
        return iv
    }

    /**
     * AES-128-CBC 解密一个分片。HLS 用 PKCS#7 填充（Java 的 PKCS5Padding 对
     * 16 字节分组来说就是同一个东西）。
     *
     * 失败（key 错、IV 错、分片不是加密的）抛异常，由调用方当作"这一片失败"处理。
     */
    fun decryptSegment(key: ByteArray, iv: ByteArray, cipherText: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(iv),
        )
        return cipher.doFinal(cipherText)
    }

    /** 和 [decryptSegment] 配对的加密实现，只给单测用（造真实样本）。 */
    internal fun encryptForTest(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    /** 校验 key 长度（AES-128 必须是 16 字节）。 */
    fun isValidAes128Key(key: ByteArray?): Boolean = key != null && key.size == 16

    /** 判断下载回来的"key"是不是真的 16 字节（有些站点会返回一段 HTML 错误页）。 */
    fun keyDigest(key: ByteArray?): String {
        if (key == null) return "null"
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }
}
