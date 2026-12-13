package com.tgclone.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreUnitTest {

    @Test
    fun testEncryptedBackupRoundtrip() {
        val original = """{"schema_version":2,"bots":[{"username":"demo_bot","token":"123:ABC"}]}"""
        val encrypted = SecureVault.encryptBackupWithPassword(original, "StrongPass@2026")
        assertTrue(encrypted.startsWith("OTGRAM_ENC_V1:"))
        val decrypted = SecureVault.decryptBackupWithPassword(encrypted, "StrongPass@2026")
        assertEquals(original, decrypted)
    }

    @Test(expected = javax.crypto.AEADBadTagException::class)
    fun testEncryptedBackupRejectsWrongPassword() {
        val original = """{"schema_version":2}"""
        val encrypted = SecureVault.encryptBackupWithPassword(original, "RightPassword1")
        SecureVault.decryptBackupWithPassword(encrypted, "WrongPassword2")
    }
}
