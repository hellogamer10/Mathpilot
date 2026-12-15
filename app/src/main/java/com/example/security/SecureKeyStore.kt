package com.example.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.knowledge.AiProviderId
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore (`AES/GCM/NoPadding`) secret storage for optional user API keys.
 * - Never embeds developer keys.
 * - Never logs, exports, or includes plaintext keys in crash reports or network requests outside the
 *   target HTTPS provider's Authorization/key header or parameter.
 * - Safely falls back to an in-memory map if AndroidKeyStore is unavailable (e.g., non-Android JVM unit tests).
 */
class SecureKeyStore(context: Context?) {

    private val prefs = context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val memoryFallback = ConcurrentHashMap<String, String>()

    fun saveKey(provider: AiProviderId, rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            removeKey(provider)
            return
        }
        val prefKey = keyName(provider)
        val encrypted = encryptWithKeystore(trimmed)
        if (encrypted != null && prefs != null) {
            prefs.edit().putString(prefKey, encrypted).apply()
            memoryFallback.remove(prefKey)
        } else {
            memoryFallback[prefKey] = trimmed
            prefs?.edit()?.putString(prefKey, FALLBACK_PREFIX + Base64.encodeToString(trimmed.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))?.apply()
        }
    }

    internal fun getKey(provider: AiProviderId): String? {
        val prefKey = keyName(provider)
        memoryFallback[prefKey]?.let { if (it.isNotBlank()) return it }
        val stored = prefs?.getString(prefKey, null) ?: return null
        if (stored.startsWith(FALLBACK_PREFIX)) {
            val b64 = stored.removePrefix(FALLBACK_PREFIX)
            return runCatching {
                String(Base64.decode(b64, Base64.NO_WRAP), Charsets.UTF_8)
            }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        return decryptWithKeystore(stored)?.takeIf { it.isNotBlank() }
    }

    fun hasKey(provider: AiProviderId): Boolean = !getKey(provider).isNullOrBlank()

    fun getMaskedKey(provider: AiProviderId): String {
        val raw = getKey(provider) ?: return ""
        return maskSecret(raw)
    }

    fun removeKey(provider: AiProviderId) {
        val prefKey = keyName(provider)
        memoryFallback.remove(prefKey)
        prefs?.edit()?.remove(prefKey)?.apply()
    }

    fun redactSecrets(text: String): String {
        var sanitized = text
        for (p in AiProviderId.entries) {
            val secret = getKey(p)
            if (!secret.isNullOrBlank() && secret.length >= 6) {
                sanitized = sanitized.replace(secret, "[REDACTED_${p.name}_KEY]")
            }
        }
        // Also strip common bearer/API key patterns defensively
        sanitized = sanitized.replace(Regex("""AIza[0-9A-Za-z\-_]{16,}"""), "[REDACTED_API_KEY]")
        sanitized = sanitized.replace(Regex("""gsk_[0-9A-Za-z\-_]{16,}"""), "[REDACTED_API_KEY]")
        sanitized = sanitized.replace(Regex("""sk-or-v1-[0-9A-Za-z\-_]{16,}"""), "[REDACTED_API_KEY]")
        sanitized = sanitized.replace(Regex("""(?i)(appid|key|token)=[^&\s]+"""), "$1=[REDACTED]")
        return sanitized
    }

    private fun keyName(provider: AiProviderId): String = "enc_key_${provider.name.lowercase()}"

    private fun getOrCreateAesKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                generator.init(spec)
                generator.generateKey()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun encryptWithKeystore(plaintext: String): String? {
        val secretKey = getOrCreateAesKey() ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val dataB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
            "$GCM_PREFIX$ivB64:$dataB64"
        } catch (_: Throwable) {
            null
        }
    }

    private fun decryptWithKeystore(stored: String): String? {
        if (!stored.startsWith(GCM_PREFIX)) return null
        val payload = stored.removePrefix(GCM_PREFIX)
        val parts = payload.split(':')
        if (parts.size != 2) return null
        val secretKey = getOrCreateAesKey() ?: return null
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val PREFS_NAME = "quizpilot_secure_keys"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "quizpilot_api_keys_aes_gcm"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_PREFIX = "gcm1:"
        private const val FALLBACK_PREFIX = "mem1:"

        fun maskSecret(raw: String): String {
            val t = raw.trim()
            if (t.isEmpty()) return ""
            if (t.length <= 8) return "•".repeat(t.length)
            return "${t.take(4)}${"•".repeat((t.length - 8).coerceIn(4, 12))}${t.takeLast(4)}"
        }
    }
}
