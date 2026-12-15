package com.tgclone.app

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

object FastAes {
    private const val BLOCK_SIZE = 16

    private fun runIgeBlocks(data: ByteArray, key: ByteArray, iv: ByteArray, encrypt: Boolean): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))

        val iv1 = iv.copyOfRange(0, BLOCK_SIZE)
        val iv2 = iv.copyOfRange(BLOCK_SIZE, BLOCK_SIZE * 2)

        val rem = data.size % BLOCK_SIZE
        val work = if (rem == 0) data else data.copyOf(data.size + (BLOCK_SIZE - rem))
        val out = ByteArray(work.size)
        val xored = ByteArray(BLOCK_SIZE)

        var offset = 0
        while (offset < work.size) {
            if (encrypt) {
                for (i in 0 until BLOCK_SIZE) {
                    xored[i] = (work[offset + i].toInt() xor iv1[i].toInt()).toByte()
                }
                val enc = cipher.doFinal(xored)
                for (i in 0 until BLOCK_SIZE) {
                    val c = (enc[i].toInt() xor iv2[i].toInt()).toByte()
                    out[offset + i] = c
                    iv1[i] = c
                    iv2[i] = work[offset + i]
                }
            } else {
                for (i in 0 until BLOCK_SIZE) {
                    xored[i] = (work[offset + i].toInt() xor iv2[i].toInt()).toByte()
                }
                val dec = cipher.doFinal(xored)
                for (i in 0 until BLOCK_SIZE) {
                    val p = (dec[i].toInt() xor iv1[i].toInt()).toByte()
                    out[offset + i] = p
                    iv1[i] = work[offset + i]
                    iv2[i] = p
                }
            }
            offset += BLOCK_SIZE
        }
        return if (rem == 0) out else out.copyOfRange(0, data.size)
    }

    @JvmStatic
    fun encryptIge(plainText: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        return runIgeBlocks(plainText, key, iv, encrypt = true)
    }

    @JvmStatic
    fun decryptIge(cipherText: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        return runIgeBlocks(cipherText, key, iv, encrypt = false)
    }
}
