package com.example.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.knowledge.AiProviderId
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Non-secret metadata for a single stored API key. Never contains plaintext secrets.
 */
data class StoredApiKeyMeta(
    val id: String,
    val provider: AiProviderId,
    val label: String,
    val isPreferred: Boolean,
    val createdAtMillis: Long,
    val maskedPreview: String,
    val selectedModel: String = ""
)

/**
 * Abstraction for secret encryption so Android uses hardware-backed Android Keystore
 * (`AES/GCM/NoPadding`) and JVM unit tests can inject an in-process AES-GCM cipher
 * without ever writing plaintext keys to SharedPreferences.
 */
interface KeyCipher {
    fun encrypt(plaintext: String): String?
    fun decrypt(ciphertext: String): String?
}

/**
 * Hardware-backed Android Keystore (`AES/GCM/NoPadding`) multi-key storage for optional user API keys.
 * - Supports multiple independent keys per provider (e.g., Gemini Key 1, Key 2, Key 3).
 * - Automatically migrates legacy single-key entries (`enc_key_<provider>`) without data loss.
 * - Never embeds developer keys, never writes plaintext secrets to disk, and never logs keys.
 */
class SecureKeyStore(
    context: Context?,
    private val cipher: KeyCipher = AndroidKeyStoreCipher()
) {

    private val prefs = context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val memoryOnlySecrets = ConcurrentHashMap<String, String>()
    private val metaLock = Any()

    @Volatile
    private var migrationDone = false

    @Volatile
    private var cachedMeta: List<StoredApiKeyMeta> = emptyList()

    init {
        ensureMigratedAndLoaded()
    }

    fun listKeys(provider: AiProviderId? = null): List<StoredApiKeyMeta> {
        ensureMigratedAndLoaded()
        val snapshot = synchronized(metaLock) { cachedMeta }
        return if (provider == null) snapshot else snapshot.filter { it.provider == provider }
    }

    fun getKeyMeta(id: String): StoredApiKeyMeta? {
        ensureMigratedAndLoaded()
        return synchronized(metaLock) { cachedMeta.firstOrNull { it.id == id } }
    }

    fun addKey(
        provider: AiProviderId,
        label: String,
        rawKey: String,
        setPreferred: Boolean = false,
        selectedModel: String = ""
    ): StoredApiKeyMeta? {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) return null
        ensureMigratedAndLoaded()
        val id = "${provider.name.lowercase()}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val existingForProvider = synchronized(metaLock) { cachedMeta.filter { it.provider == provider } }
        val resolvedLabel = label.trim().ifBlank {
            "${providerShortName(provider)} Key ${nextKeyNumber(provider, existingForProvider)}"
        }
        val shouldBePreferred = setPreferred || existingForProvider.isEmpty() || existingForProvider.none { it.isPreferred }
        val meta = StoredApiKeyMeta(
            id = id,
            provider = provider,
            label = resolvedLabel,
            isPreferred = shouldBePreferred,
            createdAtMillis = System.currentTimeMillis(),
            maskedPreview = maskSecret(trimmed),
            selectedModel = selectedModel.trim()
        )
        storeSecretForId(id, trimmed)
        synchronized(metaLock) {
            val updated = cachedMeta.map {
                if (shouldBePreferred && it.provider == provider) it.copy(isPreferred = false) else it
            } + meta
            saveMetadataLocked(updated)
        }
        return meta
    }

    fun updateKey(
        id: String,
        label: String? = null,
        rawKey: String? = null,
        selectedModel: String? = null
    ): StoredApiKeyMeta? {
        ensureMigratedAndLoaded()
        val existing = getKeyMeta(id) ?: return null
        val trimmedSecret = rawKey?.trim()
        if (!trimmedSecret.isNullOrEmpty()) {
            storeSecretForId(id, trimmedSecret)
        }
        val updatedMeta = existing.copy(
            label = label?.trim()?.takeIf { it.isNotEmpty() } ?: existing.label,
            maskedPreview = if (!trimmedSecret.isNullOrEmpty()) maskSecret(trimmedSecret) else existing.maskedPreview,
            selectedModel = selectedModel?.trim() ?: existing.selectedModel
        )
        synchronized(metaLock) {
            val updated = cachedMeta.map { if (it.id == id) updatedMeta else it }
            saveMetadataLocked(updated)
        }
        return updatedMeta
    }

    fun setPreferredKey(provider: AiProviderId, id: String): Boolean {
        ensureMigratedAndLoaded()
        synchronized(metaLock) {
            if (cachedMeta.none { it.id == id && it.provider == provider }) return false
            val updated = cachedMeta.map {
                if (it.provider == provider) it.copy(isPreferred = it.id == id) else it
            }
            saveMetadataLocked(updated)
        }
        return true
    }

    fun removeKeyById(id: String): Boolean {
        ensureMigratedAndLoaded()
        synchronized(metaLock) {
            val target = cachedMeta.firstOrNull { it.id == id } ?: return false
            val remaining = cachedMeta.filterNot { it.id == id }.toMutableList()
            val provider = target.provider
            if (remaining.any { it.provider == provider } && remaining.none { it.provider == provider && it.isPreferred }) {
                val firstIdx = remaining.indexOfFirst { it.provider == provider }
                if (firstIdx >= 0) remaining[firstIdx] = remaining[firstIdx].copy(isPreferred = true)
            }
            saveMetadataLocked(remaining)
        }
        deleteSecretForId(id)
        return true
    }

    internal fun getKeyById(id: String): String? {
        ensureMigratedAndLoaded()
        return readSecretForId(id)
    }

    fun getPreferredKeyMeta(provider: AiProviderId): StoredApiKeyMeta? {
        val list = listKeys(provider)
        return list.firstOrNull { it.isPreferred } ?: list.firstOrNull()
    }

    internal fun getPreferredKey(provider: AiProviderId): String? {
        val meta = getPreferredKeyMeta(provider) ?: return null
        return readSecretForId(meta.id)
    }

    // -------------------------------------------------------------------------
    // Backwards-compatible single-key helpers (delegated to preferred key)
    // -------------------------------------------------------------------------

    fun saveKey(provider: AiProviderId, rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            removeKey(provider)
            return
        }
        ensureMigratedAndLoaded()
        val preferred = getPreferredKeyMeta(provider)
        if (preferred != null) {
            updateKey(preferred.id, rawKey = trimmed)
        } else {
            addKey(provider, "${providerShortName(provider)} Key 1", trimmed, setPreferred = true)
        }
    }

    internal fun getKey(provider: AiProviderId): String? = getPreferredKey(provider)

    fun hasKey(provider: AiProviderId): Boolean = listKeys(provider).any { !readSecretForId(it.id).isNullOrBlank() }

    fun getMaskedKey(provider: AiProviderId): String {
        val preferred = getPreferredKeyMeta(provider) ?: return ""
        val raw = readSecretForId(preferred.id) ?: return preferred.maskedPreview
        return maskSecret(raw)
    }

    fun removeKey(provider: AiProviderId) {
        ensureMigratedAndLoaded()
        val idsToRemove = synchronized(metaLock) {
            val ids = cachedMeta.filter { it.provider == provider }.map { it.id }
            val remaining = cachedMeta.filterNot { it.provider == provider }
            saveMetadataLocked(remaining)
            ids
        }
        idsToRemove.forEach(::deleteSecretForId)
        // Ensure legacy slot is also cleaned
        memoryOnlySecrets.remove(legacyKeyName(provider))
        prefs?.edit()?.remove(legacyKeyName(provider))?.apply()
    }

    fun redactSecrets(text: String): String {
        if (text.isEmpty()) return text
        var sanitized = text
        val allMetas = listKeys()
        for (meta in allMetas) {
            val secret = readSecretForId(meta.id)
            if (!secret.isNullOrBlank() && secret.length >= 6) {
                sanitized = sanitized.replace(secret, "[REDACTED_${meta.provider.name}_KEY]")
            }
        }
        // Defensively strip common API key, header, and query token patterns
        sanitized = sanitized.replace(Regex("""AIza[0-9A-Za-z\-_]{16,}"""), "[REDACTED_API_KEY]")
        sanitized = sanitized.replace(Regex("""gsk_[0-9A-Za-z\-_]{16,}"""), "[REDACTED_API_KEY]")
        sanitized = sanitized.replace(Regex("""sk-or-v1-[0-9A-Za-z\-_]{16,}"""), "[REDACTED_API_KEY]")
        sanitized = sanitized.replace(Regex("""(?i)(Bearer\s+)[A-Za-z0-9\-._~+/=]{8,}"""), "$1[REDACTED]")
        sanitized = sanitized.replace(Regex("""(?i)(x-goog-api-key[:=]\s*)[^\s,;]+"""), "$1[REDACTED]")
        sanitized = sanitized.replace(Regex("""(?i)(appid|key|token)=[^&\s]+"""), "$1=[REDACTED]")
        return sanitized
    }

    private fun storeSecretForId(id: String, raw: String) {
        val prefKey = multiSecretPrefKey(id)
        val encrypted = cipher.encrypt(raw)
        if (encrypted != null && prefs != null) {
            prefs.edit().putString(prefKey, encrypted).apply()
            memoryOnlySecrets.remove(prefKey)
        } else {
            // Do not write unencrypted plaintext to SharedPreferences; keep in memory for this session only.
            memoryOnlySecrets[prefKey] = raw
            prefs?.edit()?.remove(prefKey)?.apply()
        }
    }

    private fun readSecretForId(id: String): String? {
        val prefKey = multiSecretPrefKey(id)
        memoryOnlySecrets[prefKey]?.let { if (it.isNotBlank()) return it }
        val stored = prefs?.getString(prefKey, null) ?: return null
        if (stored.startsWith(LEGACY_FALLBACK_PREFIX)) {
            val b64 = stored.removePrefix(LEGACY_FALLBACK_PREFIX)
            return runCatching {
                String(Base64.decode(b64, Base64.NO_WRAP), Charsets.UTF_8)
            }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        return cipher.decrypt(stored)?.takeIf { it.isNotBlank() }
    }

    private fun deleteSecretForId(id: String) {
        val prefKey = multiSecretPrefKey(id)
        memoryOnlySecrets.remove(prefKey)
        prefs?.edit()?.remove(prefKey)?.apply()
    }

    private fun ensureMigratedAndLoaded() {
        if (migrationDone) return
        synchronized(metaLock) {
            if (migrationDone) return
            cachedMeta = loadMetadataLocked()
            val migrated = mutableListOf<StoredApiKeyMeta>()
            for (provider in AiProviderId.entries) {
                val legacyName = legacyKeyName(provider)
                val legacyRaw = readLegacySecret(legacyName)
                if (!legacyRaw.isNullOrBlank()) {
                    val alreadyHasProviderKey = cachedMeta.any { it.provider == provider }
                    if (!alreadyHasProviderKey) {
                        val id = "${provider.name.lowercase()}_migrated_1"
                        val meta = StoredApiKeyMeta(
                            id = id,
                            provider = provider,
                            label = "${providerShortName(provider)} Key 1",
                            isPreferred = true,
                            createdAtMillis = System.currentTimeMillis(),
                            maskedPreview = maskSecret(legacyRaw),
                            selectedModel = ""
                        )
                        storeSecretForId(id, legacyRaw)
                        migrated.add(meta)
                    }
                    // Clear legacy slot only after migrating (or if multi-key already exists)
                    prefs?.edit()?.remove(legacyName)?.apply()
                    memoryOnlySecrets.remove(legacyName)
                }
            }
            if (migrated.isNotEmpty()) {
                saveMetadataLocked(cachedMeta + migrated)
            }
            migrationDone = true
        }
    }

    private fun readLegacySecret(prefKey: String): String? {
        memoryOnlySecrets[prefKey]?.let { if (it.isNotBlank()) return it }
        val stored = prefs?.getString(prefKey, null) ?: return null
        if (stored.startsWith(LEGACY_FALLBACK_PREFIX)) {
            val b64 = stored.removePrefix(LEGACY_FALLBACK_PREFIX)
            return runCatching {
                String(Base64.decode(b64, Base64.NO_WRAP), Charsets.UTF_8)
            }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        return cipher.decrypt(stored)?.takeIf { it.isNotBlank() }
    }

    private fun loadMetadataLocked(): List<StoredApiKeyMeta> {
        val raw = prefs?.getString(META_PREF_KEY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val provStr = obj.optString("provider").trim()
                    val provider = AiProviderId.entries.firstOrNull { it.name == provStr } ?: continue
                    if (id.isEmpty()) continue
                    add(
                        StoredApiKeyMeta(
                            id = id,
                            provider = provider,
                            label = obj.optString("label").ifBlank { "${providerShortName(provider)} Key ${i + 1}" },
                            isPreferred = obj.optBoolean("isPreferred", false),
                            createdAtMillis = obj.optLong("createdAtMillis", 0L),
                            maskedPreview = obj.optString("maskedPreview", ""),
                            selectedModel = obj.optString("selectedModel", "")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveMetadataLocked(list: List<StoredApiKeyMeta>) {
        cachedMeta = list
        if (prefs == null) return
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("provider", item.provider.name)
                    put("label", item.label)
                    put("isPreferred", item.isPreferred)
                    put("createdAtMillis", item.createdAtMillis)
                    put("maskedPreview", item.maskedPreview)
                    put("selectedModel", item.selectedModel)
                }
            )
        }
        prefs.edit().putString(META_PREF_KEY, arr.toString()).apply()
    }

    private fun nextKeyNumber(provider: AiProviderId, existing: List<StoredApiKeyMeta>): Int {
        val prefix = "${providerShortName(provider)} Key "
        val used = existing.mapNotNull { meta ->
            meta.label.removePrefix(prefix).toIntOrNull()?.takeIf { meta.label.startsWith(prefix) }
        }.toSet()
        var n = 1
        while (n in used) n++
        return n
    }

    private fun providerShortName(provider: AiProviderId): String = when (provider) {
        AiProviderId.WOLFRAM_ALPHA -> "Wolfram"
        AiProviderId.GEMINI -> "Gemini"
        AiProviderId.GROQ -> "Groq"
        AiProviderId.OPENROUTER -> "OpenRouter"
    }

    private fun legacyKeyName(provider: AiProviderId): String = "enc_key_${provider.name.lowercase()}"
    private fun multiSecretPrefKey(id: String): String = "enc_multi_$id"

    companion object {
        const val PREFS_NAME = "quizpilot_secure_keys"
        private const val META_PREF_KEY = "api_keys_metadata_v2"
        private const val LEGACY_FALLBACK_PREFIX = "mem1:"

        fun maskSecret(raw: String): String {
            val t = raw.trim()
            if (t.isEmpty()) return ""
            if (t.length <= 8) return "•".repeat(t.length)
            return "${t.take(4)}${"•".repeat((t.length - 8).coerceIn(4, 12))}${t.takeLast(4)}"
        }
    }
}

class AndroidKeyStoreCipher : KeyCipher {
    override fun encrypt(plaintext: String): String? {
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

    override fun decrypt(ciphertext: String): String? {
        if (!ciphertext.startsWith(GCM_PREFIX)) return null
        val payload = ciphertext.removePrefix(GCM_PREFIX)
        val parts = payload.split(':')
        if (parts.size != 2) return null
        val secretKey = getOrCreateAesKey() ?: return null
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val data = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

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

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "quizpilot_api_keys_aes_gcm"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_PREFIX = "gcm1:"
    }
}
