package com.tgclone.app

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

object FastAes {
    @JvmStatic
    fun encryptIge(plainText: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val blockSize = 16
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))

        val iv1 = iv.copyOfRange(0, blockSize)
        val iv2 = iv.copyOfRange(blockSize, blockSize * 2)
        val out = ByteArray(plainText.size)

        var offset = 0
        val xored = ByteArray(blockSize)
        while (offset < plainText.size) {
            for (i in 0 until blockSize) {
                xored[i] = (plainText[offset + i].toInt() xor iv1[i].toInt()).toByte()
            }
            val enc = cipher.doFinal(xored)
            for (i in 0 until blockSize) {
                val c = (enc[i].toInt() xor iv2[i].toInt()).toByte()
                out[offset + i] = c
                iv1[i] = c
                iv2[i] = plainText[offset + i]
            }
            offset += blockSize
        }
        return out
    }

    @JvmStatic
    fun decryptIge(cipherText: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val blockSize = 16
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))

        val iv1 = iv.copyOfRange(0, blockSize)
        val iv2 = iv.copyOfRange(blockSize, blockSize * 2)
        val out = ByteArray(cipherText.size)

        var offset = 0
        val xored = ByteArray(blockSize)
        while (offset < cipherText.size) {
            for (i in 0 until blockSize) {
                xored[i] = (cipherText[offset + i].toInt() xor iv2[i].toInt()).toByte()
            }
            val dec = cipher.doFinal(xored)
            for (i in 0 until blockSize) {
                val p = (dec[i].toInt() xor iv1[i].toInt()).toByte()
                out[offset + i] = p
                iv1[i] = cipherText[offset + i]
                iv2[i] = p
            }
            offset += blockSize
        }
        return out
    }
}
