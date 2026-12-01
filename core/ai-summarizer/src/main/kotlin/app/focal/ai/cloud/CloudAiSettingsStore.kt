package app.focal.ai.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.time.LocalDate
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val GEMINI_QUOTA_ZONE: ZoneId = ZoneId.of("America/Los_Angeles")

fun currentPacificQuotaDateIso(): String = LocalDate.now(GEMINI_QUOTA_ZONE).toString()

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
    fun readGeminiUsageToday(pacificDateIso: String = currentPacificQuotaDateIso()): Int = 0
    fun recordGeminiUsage(pacificDateIso: String = currentPacificQuotaDateIso()): Int = 0
}

/** Connected providers in a stable order (OpenRouter everyday first, then Gemini). */
fun CloudAiSettingsStore.connectedProviders(): List<CloudAiProvider> =
    listOf(CloudAiProvider.OPENROUTER, CloudAiProvider.GEMINI).filter { !getApiKey(it).isNullOrBlank() }

/**
 * Resolves the everyday cloud target for routine Pinch-to-Summarize and default follow-ups, or
 * `null` when the user prefers on-device summaries, has no everyday provider connected, or has
 * reserved Gemini 4 Hydrogen exclusively for explicit one-off Deep Analysis.
 */
fun CloudAiSettingsStore.resolveActiveTarget(): CloudAiTarget? {
    val prefs = readPreferences()
    if (prefs.engineMode == AssistantEngineMode.ON_DEVICE_ONLY) return null
    val allowedProviders = if (prefs.reserveGeminiForDeepAnalysis) {
        listOf(CloudAiProvider.OPENROUTER)
    } else {
        buildList {
            prefs.activeProvider?.let { add(it) }
            if (CloudAiProvider.OPENROUTER !in this) add(CloudAiProvider.OPENROUTER)
            if (CloudAiProvider.GEMINI !in this) add(CloudAiProvider.GEMINI)
        }
    }
    for (provider in allowedProviders) {
        val key = getApiKey(provider)?.takeIf { it.isNotBlank() } ?: continue
        val modelId = when (provider) {
            CloudAiProvider.GEMINI -> prefs.geminiModelId
            CloudAiProvider.OPENROUTER -> prefs.openRouterModelId
        }
        return CloudAiTarget(model = CloudAiCatalog.resolveModel(provider, modelId), apiKey = key)
    }
    return null
}

/**
 * Resolves Gemini 4 Hydrogen for explicit one-off Deep Analysis or a 1-shot Deep follow-up,
 * regardless of whether Gemini is reserved off the everyday summary path.
 */
fun CloudAiSettingsStore.resolveDeepAnalysisTarget(): CloudAiTarget? {
    val prefs = readPreferences()
    if (prefs.engineMode == AssistantEngineMode.ON_DEVICE_ONLY) return null
    val key = getApiKey(CloudAiProvider.GEMINI)?.takeIf { it.isNotBlank() } ?: return null
    return CloudAiTarget(
        model = CloudAiCatalog.resolveModel(CloudAiProvider.GEMINI, prefs.geminiModelId),
        apiKey = key,
    )
}

/** Volatile store for tests and previews. */
class InMemoryCloudAiSettingsStore(
    private var preferences: CloudAiPreferences = CloudAiPreferences(),
) : CloudAiSettingsStore {
    private val keys = mutableMapOf<CloudAiProvider, String>()
    private var promptDismissed = false
    private var geminiUsageDate: String? = null
    private var geminiUsageCount: Int = 0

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

    @Synchronized
    override fun readGeminiUsageToday(pacificDateIso: String): Int =
        if (geminiUsageDate == pacificDateIso) geminiUsageCount else 0

    @Synchronized
    override fun recordGeminiUsage(pacificDateIso: String): Int {
        if (geminiUsageDate != pacificDateIso) {
            geminiUsageDate = pacificDateIso
            geminiUsageCount = 1
        } else {
            geminiUsageCount += 1
        }
        return geminiUsageCount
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
        private const val PREF_RESERVE_GEMINI_DEEP = "reserve_gemini_deep_only"
        private const val PREF_GEMINI_USAGE_DATE = "gemini_usage_pt_date"
        private const val PREF_GEMINI_USAGE_COUNT = "gemini_usage_pt_count"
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
            reserveGeminiForDeepAnalysis = prefs.getBoolean(PREF_RESERVE_GEMINI_DEEP, true),
        )
    }

    @Synchronized
    override fun writePreferences(preferences: CloudAiPreferences) {
        prefs.edit()
            .putString(PREF_ENGINE, preferences.engineMode.id)
            .putString(PREF_ACTIVE_PROVIDER, preferences.activeProvider?.id)
            .putString(PREF_OPENROUTER_MODEL, preferences.openRouterModelId)
            .putString(PREF_GEMINI_MODEL, preferences.geminiModelId)
            .putBoolean(PREF_RESERVE_GEMINI_DEEP, preferences.reserveGeminiForDeepAnalysis)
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

    @Synchronized
    override fun readGeminiUsageToday(pacificDateIso: String): Int {
        val storedDate = prefs.getString(PREF_GEMINI_USAGE_DATE, null)
        return if (storedDate == pacificDateIso) prefs.getInt(PREF_GEMINI_USAGE_COUNT, 0) else 0
    }

    @Synchronized
    override fun recordGeminiUsage(pacificDateIso: String): Int {
        val nextCount = readGeminiUsageToday(pacificDateIso) + 1
        prefs.edit()
            .putString(PREF_GEMINI_USAGE_DATE, pacificDateIso)
            .putInt(PREF_GEMINI_USAGE_COUNT, nextCount)
            .apply()
        return nextCount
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
