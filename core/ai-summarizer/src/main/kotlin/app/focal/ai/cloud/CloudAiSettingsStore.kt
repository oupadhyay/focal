package app.focal.ai.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persists non-secret AI preferences and the user's provider API keys.
 *
 * Keys are never logged and never leave the device except as the `Authorization` header of a
 * request to the provider the key belongs to.
 */
interface CloudAiSettingsStore {
    fun readPreferences(): CloudAiPreferences
    fun writePreferences(preferences: CloudAiPreferences)
    fun getApiKey(provider: CloudAiProvider): String?
    fun setApiKey(provider: CloudAiProvider, apiKey: String?)
    fun isAiPromptDismissed(): Boolean
    fun setAiPromptDismissed(dismissed: Boolean)
}

/** Connected providers in a stable order (Gemini first, then OpenRouter). */
fun CloudAiSettingsStore.connectedProviders(): List<CloudAiProvider> =
    CloudAiProvider.entries.filter { !getApiKey(it).isNullOrBlank() }

/**
 * Resolves the cloud target summaries should use, or `null` when the user prefers on-device
 * summaries or has not connected any provider.
 */
fun CloudAiSettingsStore.resolveActiveTarget(): CloudAiTarget? {
    val prefs = readPreferences()
    if (prefs.engineMode == AssistantEngineMode.ON_DEVICE_ONLY) return null
    val candidates = buildList {
        prefs.activeProvider?.let { add(it) }
        addAll(CloudAiProvider.entries.filter { it != prefs.activeProvider })
    }
    for (provider in candidates) {
        val key = getApiKey(provider)?.takeIf { it.isNotBlank() } ?: continue
        val modelId = when (provider) {
            CloudAiProvider.GEMINI -> prefs.geminiModelId
            CloudAiProvider.OPENROUTER -> prefs.openRouterModelId
        }
        return CloudAiTarget(model = CloudAiCatalog.resolveModel(provider, modelId), apiKey = key)
    }
    return null
}

/** Volatile store for tests and previews. */
class InMemoryCloudAiSettingsStore(
    private var preferences: CloudAiPreferences = CloudAiPreferences(),
) : CloudAiSettingsStore {
    private val keys = mutableMapOf<CloudAiProvider, String>()
    private var promptDismissed = false

    @Synchronized override fun readPreferences(): CloudAiPreferences = preferences

    @Synchronized override fun writePreferences(preferences: CloudAiPreferences) {
        this.preferences = preferences
    }

    @Synchronized override fun getApiKey(provider: CloudAiProvider): String? = keys[provider]

    @Synchronized override fun setApiKey(provider: CloudAiProvider, apiKey: String?) {
        if (apiKey.isNullOrBlank()) keys.remove(provider) else keys[provider] = apiKey.trim()
    }

    @Synchronized override fun isAiPromptDismissed(): Boolean = promptDismissed

    @Synchronized override fun setAiPromptDismissed(dismissed: Boolean) {
        promptDismissed = dismissed
    }
}

/**
 * `MODE_PRIVATE` preferences with API keys sealed by a hardware-backed `AndroidKeyStore`
 * AES-256-GCM key (same envelope as Focal's sync session store: `ivLen || iv || ciphertext+tag`).
 * Never backed up: the app manifest sets `android:allowBackup="false"`.
 */
class AndroidKeyStoreCloudAiSettingsStore(context: Context) : CloudAiSettingsStore {

    companion object {
        private const val PREFS_NAME = "focal_cloud_ai_prefs"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "focal_cloud_ai_keys_aes256_v1"
        private const val PREF_ENGINE = "engine_mode"
        private const val PREF_ACTIVE_PROVIDER = "active_provider"
        private const val PREF_OPENROUTER_MODEL = "openrouter_model_id"
        private const val PREF_GEMINI_MODEL = "gemini_model_id"
        private const val PREF_PROMPT_DISMISSED = "ai_prompt_dismissed"
        private fun keyPref(provider: CloudAiProvider) = "sealed_key_${provider.id}"
    }

    private val appContext = context.applicationContext
    private val prefs by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    // Decrypting on every summarize is cheap, but cache to keep the UI thread free of keystore IPC.
    private val keyCache = mutableMapOf<CloudAiProvider, String?>()

    @Synchronized
    override fun readPreferences(): CloudAiPreferences {
        val openRouterModel = prefs.getString(PREF_OPENROUTER_MODEL, null)
            ?.takeIf { CloudAiCatalog.isFreeOpenRouterModelId(it) }
            ?: CloudAiCatalog.OPENROUTER_GEMMA_4_31B_FREE_ID
        val geminiModel = prefs.getString(PREF_GEMINI_MODEL, null)
            ?.takeIf { CloudAiCatalog.isAllowedGeminiModelId(it) }
            ?: CloudAiCatalog.GEMINI_HYDROGEN_ID
        return CloudAiPreferences(
            engineMode = AssistantEngineMode.fromId(prefs.getString(PREF_ENGINE, null)),
            activeProvider = CloudAiProvider.fromId(prefs.getString(PREF_ACTIVE_PROVIDER, null)),
            openRouterModelId = openRouterModel,
            geminiModelId = geminiModel,
        )
    }

    @Synchronized
    override fun writePreferences(preferences: CloudAiPreferences) {
        prefs.edit()
            .putString(PREF_ENGINE, preferences.engineMode.id)
            .putString(PREF_ACTIVE_PROVIDER, preferences.activeProvider?.id)
            .putString(PREF_OPENROUTER_MODEL, preferences.openRouterModelId)
            .putString(PREF_GEMINI_MODEL, preferences.geminiModelId)
            .apply()
    }

    @Synchronized
    override fun getApiKey(provider: CloudAiProvider): String? {
        if (keyCache.containsKey(provider)) return keyCache[provider]
        val sealed = prefs.getString(keyPref(provider), null)
        val key = sealed?.let { unseal(it) }
        keyCache[provider] = key
        return key
    }

    @Synchronized
    override fun setApiKey(provider: CloudAiProvider, apiKey: String?) {
        val trimmed = apiKey?.trim()
        if (trimmed.isNullOrEmpty()) {
            prefs.edit().remove(keyPref(provider)).apply()
            keyCache[provider] = null
            return
        }
        val sealed = seal(trimmed)
        if (sealed != null) {
            prefs.edit().putString(keyPref(provider), sealed).apply()
        }
        // Keep the key usable for this process even if the keystore is momentarily unavailable.
        keyCache[provider] = trimmed
    }

    @Synchronized
    override fun isAiPromptDismissed(): Boolean = prefs.getBoolean(PREF_PROMPT_DISMISSED, false)

    @Synchronized
    override fun setAiPromptDismissed(dismissed: Boolean) {
        prefs.edit().putBoolean(PREF_PROMPT_DISMISSED, dismissed).apply()
    }

    private fun seal(plaintext: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val packed = ByteArray(1 + iv.size + ciphertext.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ciphertext, 0, packed, 1 + iv.size, ciphertext.size)
        Base64.encodeToString(packed, Base64.NO_WRAP or Base64.URL_SAFE)
    } catch (_: Exception) {
        null
    }

    private fun unseal(encoded: String): String? = try {
        val packed = Base64.decode(encoded, Base64.NO_WRAP or Base64.URL_SAFE)
        val ivLen = packed[0].toInt() and 0xFF
        if (ivLen !in 12..16 || packed.size <= 1 + ivLen + 16) {
            null
        } else {
            val iv = packed.copyOfRange(1, 1 + ivLen)
            val ciphertext = packed.copyOfRange(1 + ivLen, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
