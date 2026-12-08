package com.tgclone.app

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

object FastAes {
    private val random = SecureRandom()
    private val cipherLocal = object : ThreadLocal<Cipher>() {
        override fun initialValue(): Cipher = Cipher.getInstance("AES/ECB/NoPadding")
    }

    @JvmStatic
    fun encryptIge(plainText: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        if (plainText.isEmpty()) return ByteArray(0)
        val rem = plainText.size % 16
        val input = if (rem != 0) {
            val pad = 16 - rem
            val padded = ByteArray(plainText.size + pad)
            System.arraycopy(plainText, 0, padded, 0, plainText.size)
            val rnd = ByteArray(pad)
            random.nextBytes(rnd)
            System.arraycopy(rnd, 0, padded, plainText.size, pad)
            padded
        } else {
            plainText
        }

        val cipher = cipherLocal.get() ?: Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))

        val out = ByteArray(input.size)
        val iv1 = ByteArray(16)
        val iv2 = ByteArray(16)
        System.arraycopy(iv, 0, iv1, 0, 16)
        System.arraycopy(iv, 16, iv2, 0, 16)

        val x = ByteArray(16)
        val y = ByteArray(16)

        var offset = 0
        while (offset + 16 <= input.size) {
            for (j in 0 until 16) {
                x[j] = (input[offset + j].toInt() xor iv1[j].toInt()).toByte()
            }
            cipher.update(x, 0, 16, y, 0)
            for (j in 0 until 16) {
                val c = (y[j].toInt() xor iv2[j].toInt()).toByte()
                out[offset + j] = c
                iv2[j] = input[offset + j]
                iv1[j] = c
            }
            offset += 16
        }
        return out
    }

    @JvmStatic
    fun decryptIge(cipherText: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        if (cipherText.isEmpty()) return ByteArray(0)
        val cipher = cipherLocal.get() ?: Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))

        val out = ByteArray(cipherText.size)
        val iv1 = ByteArray(16)
        val iv2 = ByteArray(16)
        System.arraycopy(iv, 0, iv1, 0, 16)
        System.arraycopy(iv, 16, iv2, 0, 16)

        val x = ByteArray(16)
        val y = ByteArray(16)

        var offset = 0
        while (offset + 16 <= cipherText.size) {
            for (j in 0 until 16) {
                x[j] = (cipherText[offset + j].toInt() xor iv2[j].toInt()).toByte()
            }
            cipher.update(x, 0, 16, y, 0)
            for (j in 0 until 16) {
                val p = (y[j].toInt() xor iv1[j].toInt()).toByte()
                out[offset + j] = p
                iv1[j] = cipherText[offset + j]
                iv2[j] = p
            }
            offset += 16
        }
        return out
    }
}
