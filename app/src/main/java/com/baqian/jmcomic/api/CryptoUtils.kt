package com.baqian.jmcomic.api

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import android.util.Base64

object CryptoUtils {
    private const val APP_TOKEN = "185Hcomic3PAPP7R"
    private const val APP_VERSION = "2.0.19"
    private const val CONFIG_KEY_STR = "diosfjckwpqpdfjkvnqQjsik"

    fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5")
        return digest.digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun makeToken(timestamp: Long): String = md5("$timestamp$APP_TOKEN")
    fun makeTokenParam(timestamp: Long): String = "$timestamp,$APP_VERSION"
    fun getVersion() = APP_VERSION

    fun decryptResponse(encryptedB64: String, timestamp: Long): String {
        if (encryptedB64.isEmpty()) return "{}"
        return aesEcbDecrypt(encryptedB64, md5("$timestamp$APP_TOKEN").toByteArray(Charsets.UTF_8))
    }

    fun decryptAdResponse(encryptedB64: String): String {
        if (encryptedB64.isEmpty()) return "{}"
        return aesEcbDecrypt(encryptedB64, md5(APP_TOKEN).toByteArray(Charsets.UTF_8))
    }

    fun decryptConfig(encryptedB64: String): String {
        return aesEcbDecrypt(encryptedB64, md5(CONFIG_KEY_STR).toByteArray(Charsets.UTF_8))
    }

    /** 去掉 BOM 与首尾空白（\uFEFF 可能出现在最前，也可能被 trim 后仍残留） */
    fun trimBom(raw: String): String {
        var s = raw.trim()
        while (s.isNotEmpty() && (s[0] == '\uFEFF' || s[0].isWhitespace())) s = s.substring(1)
        return s.trim()
    }

    /**
     * 配置文本解密：先剥 UTF-8 BOM 与首尾空白（官方 txt 带 BOM，直接 Base64 解码会失败），
     * 再走 AES-256-ECB。失败抛异常，由调用方决定是否换下一个配置源。
     */
    fun decryptConfigText(raw: String): String = decryptConfig(trimBom(raw))

    private fun aesEcbDecrypt(encryptedB64: String, key: ByteArray): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return String(cipher.doFinal(Base64.decode(encryptedB64, Base64.DEFAULT)), Charsets.UTF_8)
    }
}
