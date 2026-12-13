package com.example

import com.example.data.SecurityHelper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityHelperTest {

    @Test
    fun `password hashing uses salted PBKDF2 and constant-time verify`() {
        val hash1 = SecurityHelper.hashSecret("StrongPass!23")
        val hash2 = SecurityHelper.hashSecret("StrongPass!23")

        assertTrue(SecurityHelper.isHashedSecret(hash1))
        assertTrue(SecurityHelper.isHashedSecret(hash2))
        assertNotEquals(hash1, hash2) // Unique per-hash salt
        assertTrue(SecurityHelper.verifySecret("StrongPass!23", hash1))
        assertFalse(SecurityHelper.verifySecret("WrongPass!23", hash1))
        assertFalse(SecurityHelper.verifySecret("", hash1))
    }

    @Test
    fun `security answer hashing normalizes whitespace and case`() {
        val storedHash = SecurityHelper.hashSecurityAnswer("  Quetta City ")
        assertTrue(SecurityHelper.isHashedSecret(storedHash))
        assertTrue(SecurityHelper.verifySecurityAnswer("quetta city", storedHash))
        assertTrue(SecurityHelper.verifySecurityAnswer("QUETTA CITY", storedHash))
        assertFalse(SecurityHelper.verifySecurityAnswer("Karachi", storedHash))
    }

    @Test
    fun `encrypt and decrypt string round-trip handles blank and non-encrypted inputs safely`() {
        assertEquals("", SecurityHelper.encryptString(""))
        assertEquals("", SecurityHelper.decryptString(""))
        val sample = "secret-token-value-123"
        val encrypted = SecurityHelper.encryptString(sample)
        assertEquals(sample, SecurityHelper.decryptString(encrypted))
    }

    @Test
    fun `safe HTTPS and OAuth redirect URL checks block unsafe schemes and mismatched hosts`() {
        assertTrue(SecurityHelper.isSafeHttpsUrl("https://cashbook-pro.example.com/auth"))
        assertFalse(SecurityHelper.isSafeHttpsUrl("http://cashbook-pro.example.com/auth"))
        assertFalse(SecurityHelper.isSafeHttpsUrl("javascript:alert(1)"))
        assertFalse(SecurityHelper.isSafeHttpsUrl("file:///etc/passwd"))
        assertFalse(SecurityHelper.isSafeHttpsUrl("https://user:pass@example.com/auth"))

        assertTrue(SecurityHelper.isTrustedGoogleOAuthUrl("https://accounts.google.com/o/oauth2/v2/auth"))
        assertTrue(SecurityHelper.isTrustedGoogleOAuthUrl("https://cashbook.firebaseapp.com/__/auth/handler"))
        assertFalse(SecurityHelper.isTrustedGoogleOAuthUrl("https://evil-phish.example.com/login"))
        assertFalse(SecurityHelper.isTrustedGoogleOAuthUrl("http://accounts.google.com/auth"))

        val configured = "https://cashbook.web.app/oauth2callback"
        assertTrue(
            SecurityHelper.isValidOAuthRedirectMatch(
                "https://cashbook.web.app/oauth2callback?code=abc123&state=xyz",
                configured
            )
        )
        assertFalse(
            SecurityHelper.isValidOAuthRedirectMatch(
                "https://attacker.com/?next=https://cashbook.web.app/oauth2callback",
                configured
            )
        )
        assertFalse(
            SecurityHelper.isValidOAuthRedirectMatch(
                "https://cashbook.web.app/other-path?code=abc123",
                configured
            )
        )
    }

    @Test
    fun `ephemeral password generation and email masking behave securely`() {
        val p1 = SecurityHelper.generateEphemeralPassword()
        val p2 = SecurityHelper.generateEphemeralPassword()
        assertTrue(p1.length >= 24)
        assertNotEquals(p1, p2)

        assertEquals("rb***@live.com", SecurityHelper.maskEmail("rbmengal@live.com"))
        assertEquals("a***@example.com", SecurityHelper.maskEmail("a@example.com"))
    }
}
