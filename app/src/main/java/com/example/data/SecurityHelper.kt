package com.example.data

import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

object SecurityHelper {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "cashbook_pro_keystore_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ENC_PREFIX = "enc_v1:"
    private const val HASH_PREFIX = "pbkdf2_v1$"
    private const val HASH_ALGORITHM_SHA256 = "PBKDF2WithHmacSHA256"
    private const val HASH_ALGORITHM_SHA1 = "PBKDF2WithHmacSHA1"
    private const val HASH_ITERATIONS = 100_000
    private const val HASH_KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128

    private val secureRandom = SecureRandom()
    private val keyLock = Any()

    private fun getOrCreateAesKey(): SecretKey? {
        synchronized(keyLock) {
            return try {
                val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
                keyStore.load(null)
                val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
                if (existing != null) return existing

                val keyGenerator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    KEYSTORE_PROVIDER
                )
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                keyGenerator.init(spec)
                keyGenerator.generateKey()
            } catch (e: Exception) {
                Log.w("SecurityHelper", "AndroidKeyStore unavailable in current runtime", e)
                null
            }
        }
    }

    fun encryptString(plaintext: String): String {
        if (plaintext.isBlank()) return ""
        if (plaintext.startsWith(ENC_PREFIX)) return plaintext
        val key = getOrCreateAesKey() ?: return plaintext
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            ENC_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e("SecurityHelper", "Failed to encrypt value", e)
            plaintext
        }
    }

    fun decryptString(storedValue: String): String {
        if (storedValue.isBlank()) return ""
        if (!storedValue.startsWith(ENC_PREFIX)) return storedValue
        val key = getOrCreateAesKey() ?: return ""
        return try {
            val payload = Base64.decode(storedValue.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
            if (payload.size <= GCM_IV_LENGTH) return ""
            val iv = payload.copyOfRange(0, GCM_IV_LENGTH)
            val ciphertext = payload.copyOfRange(GCM_IV_LENGTH, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e("SecurityHelper", "Failed to decrypt value", e)
            ""
        }
    }

    fun isEncrypted(value: String): Boolean = value.startsWith(ENC_PREFIX)

    fun isHashedSecret(value: String): Boolean = value.startsWith(HASH_PREFIX)

    private fun derivePbkdf2(secret: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(secret, salt, iterations, HASH_KEY_BITS)
        return try {
            try {
                SecretKeyFactory.getInstance(HASH_ALGORITHM_SHA256).generateSecret(spec).encoded
            } catch (_: NoSuchAlgorithmException) {
                SecretKeyFactory.getInstance(HASH_ALGORITHM_SHA1).generateSecret(spec).encoded
            }
        } finally {
            spec.clearPassword()
        }
    }

    fun hashSecret(secret: String): String {
        val trimmed = secret.trim()
        if (trimmed.isEmpty()) return ""
        if (isHashedSecret(trimmed)) return trimmed
        val salt = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(salt)
        val chars = trimmed.toCharArray()
        val derived = derivePbkdf2(chars, salt, HASH_ITERATIONS)
        chars.fill('\u0000')
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        val hashB64 = Base64.encodeToString(derived, Base64.NO_WRAP)
        return "$HASH_PREFIX$HASH_ITERATIONS$$saltB64$$hashB64"
    }

    fun verifySecret(candidate: String, stored: String): Boolean {
        val trimmedCandidate = candidate.trim()
        val trimmedStored = stored.trim()
        if (trimmedStored.isEmpty()) return false
        if (!isHashedSecret(trimmedStored)) {
            return MessageDigest.isEqual(
                trimmedCandidate.toByteArray(Charsets.UTF_8),
                trimmedStored.toByteArray(Charsets.UTF_8)
            )
        }
        return try {
            val parts = trimmedStored.split("$")
            if (parts.size != 4) return false
            val iterations = parts[1].toIntOrNull() ?: return false
            if (iterations < 10_000) return false
            val salt = Base64.decode(parts[2], Base64.NO_WRAP)
            val expected = Base64.decode(parts[3], Base64.NO_WRAP)
            val chars = trimmedCandidate.toCharArray()
            val actual = derivePbkdf2(chars, salt, iterations)
            chars.fill('\u0000')
            MessageDigest.isEqual(actual, expected)
        } catch (_: Exception) {
            false
        }
    }

    fun hashPin(pin: String): String = hashSecret(pin.trim())

    fun verifyPin(candidate: String, stored: String): Boolean =
        verifySecret(candidate.trim(), stored)

    fun hashSecurityAnswer(answer: String): String =
        hashSecret(answer.trim().lowercase(Locale.ROOT))

    fun verifySecurityAnswer(candidate: String, stored: String): Boolean {
        val normalizedCandidate = candidate.trim().lowercase(Locale.ROOT)
        if (normalizedCandidate.isEmpty() || stored.isBlank()) return false
        return if (isHashedSecret(stored)) {
            verifySecret(normalizedCandidate, stored)
        } else {
            verifySecret(normalizedCandidate, stored.trim().lowercase(Locale.ROOT))
        }
    }

    fun isSafeHttpsUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 32 }) return false
        return try {
            val uri = Uri.parse(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val host = uri.host?.trim()?.lowercase(Locale.ROOT)
            scheme == "https" && !host.isNullOrBlank() && host.contains('.') && uri.userInfo.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun isTrustedGoogleOAuthUrl(rawUrl: String): Boolean {
        if (!isSafeHttpsUrl(rawUrl)) return false
        return try {
            val host = Uri.parse(rawUrl.trim()).host?.lowercase(Locale.ROOT) ?: return false
            host == "accounts.google.com" ||
                host == "accounts.youtube.com" ||
                host == "ssl.gstatic.com" ||
                host == "gstatic.com" ||
                host == "apis.google.com" ||
                host.endsWith(".google.com") ||
                host.endsWith(".gstatic.com") ||
                host.endsWith(".googleusercontent.com") ||
                host.endsWith(".firebaseapp.com")
        } catch (_: Exception) {
            false
        }
    }

    fun isValidOAuthRedirectMatch(candidateUrl: String, configuredRedirectUri: String): Boolean {
        if (!isSafeHttpsUrl(candidateUrl) || !isSafeHttpsUrl(configuredRedirectUri)) return false
        return try {
            val candUri = Uri.parse(candidateUrl.trim())
            val confUri = Uri.parse(configuredRedirectUri.trim())
            val candHost = candUri.host?.lowercase(Locale.ROOT) ?: return false
            val confHost = confUri.host?.lowercase(Locale.ROOT) ?: return false
            val candPath = candUri.path.orEmpty()
            val confPath = confUri.path.orEmpty()
            candUri.scheme.equals("https", ignoreCase = true) &&
                candHost == confHost &&
                candUri.port == confUri.port &&
                candPath.startsWith(confPath)
        } catch (_: Exception) {
            false
        }
    }

    fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun generateEphemeralPassword(): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    fun maskEmail(email: String): String {
        val clean = email.trim()
        val atIdx = clean.indexOf('@')
        if (atIdx <= 0) return clean
        val local = clean.substring(0, atIdx)
        val domain = clean.substring(atIdx)
        val prefix = local.take(2)
        return "$prefix***$domain"
    }
}
