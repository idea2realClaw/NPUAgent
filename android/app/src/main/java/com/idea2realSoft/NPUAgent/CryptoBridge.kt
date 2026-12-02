package com.idea2realSoft.NPUAgent

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * OpenSSL / CryptoJS compatible AES(passphrase) bridge backed only by Android's
 * javax.crypto. No pip packages, no extra native code, no app-permission changes.
 *
 * Wire format (byte-identical to the desktop crypto_secret.py and crypto.html):
 *   base64( "Salted__" (8 bytes) || salt (8 bytes) || AES-256-CBC ciphertext )
 * Key/IV derivation: EVP_BytesToKey(MD5, passphrase, salt, keyLen=32, ivLen=16)
 */
object CryptoBridge {
    private const val MAGIC = "Salted__"
    private const val KEY_LEN = 32
    private const val IV_LEN = 16
    private const val BLOCK_SIZE = 16
    private const val TRANSFORMATION = "AES/CBC/PKCS5Padding"

    /** Read-only diagnostics, safe to call without any opt-in switch. */
    @JvmStatic
    fun probe(): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        return "provider=" + cipher.provider.name +
            "; algorithm=" + cipher.algorithm +
            "; md5=" + MessageDigest.getInstance("MD5").provider.name +
            "; maxKeyLen=" + Cipher.getMaxAllowedKeyLength("AES")
    }

    @JvmStatic
    fun encrypt(text: String, passphrase: String): String {
        require(passphrase.isNotEmpty()) { "共享密钥不能为空" }
        val salt = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val (key, iv) = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        val prefix = MAGIC.toByteArray(Charsets.US_ASCII)
        return Base64.getEncoder().encodeToString(prefix + salt + encrypted)
    }

    @JvmStatic
    fun decrypt(cipherText: String, passphrase: String): String {
        require(passphrase.isNotEmpty()) { "共享密钥不能为空" }
        val raw = try {
            Base64.getDecoder().decode(cipherText.trim())
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("密文不是合法 Base64", e)
        }
        require(raw.size > 16) { "密文过短，不是有效的 Salted__ 格式" }
        val magic = String(raw.copyOfRange(0, 8), Charsets.US_ASCII)
        require(magic == MAGIC) { "密文不是受支持的 Salted__ 格式（应以 U2FsdGVkX1 开头）" }
        val salt = raw.copyOfRange(8, 16)
        val encrypted = raw.copyOfRange(16, raw.size)
        require(encrypted.isNotEmpty() && encrypted.size % BLOCK_SIZE == 0) {
            "密文长度非法，AES-CBC 数据必须是 16 字节整数倍"
        }
        val (key, iv) = evpBytesToKey(passphrase.toByteArray(Charsets.UTF_8), salt)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = try {
            cipher.doFinal(encrypted)
        } catch (e: Exception) {
            throw IllegalArgumentException("解密失败，共享密钥可能错误（${e.javaClass.simpleName}）", e)
        }
        return String(plain, Charsets.UTF_8)
    }

    /** EVP_BytesToKey(MD5) — identical to CryptoJS/OpenSSL's passphrase KDF. */
    private fun evpBytesToKey(passphrase: ByteArray, salt: ByteArray): Pair<ByteArray, ByteArray> {
        val md5 = MessageDigest.getInstance("MD5")
        var previous = ByteArray(0)
        var output = ByteArray(0)
        while (output.size < KEY_LEN + IV_LEN) {
            md5.reset()
            md5.update(previous)
            md5.update(passphrase)
            md5.update(salt)
            previous = md5.digest()
            output += previous
        }
        return output.copyOfRange(0, KEY_LEN) to output.copyOfRange(KEY_LEN, KEY_LEN + IV_LEN)
    }
}
