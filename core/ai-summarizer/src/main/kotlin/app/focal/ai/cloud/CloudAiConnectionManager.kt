package app.focal.ai.cloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Result of validating a key without spending any model quota. */
sealed interface KeyValidationResult {
    data class Valid(val statusLine: String) : KeyValidationResult
    data class Invalid(val message: String) : KeyValidationResult
}

/** In-flight OpenRouter PKCE request. The verifier never leaves the device. */
data class OpenRouterPkceRequest(
    val authorizationUrl: String,
    val codeVerifier: String,
    val state: String,
)

/**
 * Connects Gemini (AI Studio API key) and OpenRouter (OAuth PKCE or pasted key).
 *
 * Validation uses metadata endpoints (`GET /models/{id}` and `GET /api/v1/key`) so connecting
 * never consumes free-tier request quota.
 */
class CloudAiConnectionManager(
    private val transport: CloudHttpTransport = UrlConnectionCloudTransport(),
    private val random: SecureRandom = SecureRandom(),
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        /** Loopback callback (explicitly supported by OpenRouter). Focal intercepts it in-WebView. */
        const val OPENROUTER_CALLBACK_URL = "http://localhost:51735/focal/openrouter/callback"
        const val OPENROUTER_AUTH_BASE = "https://openrouter.ai/auth"
        const val OPENROUTER_KEY_EXCHANGE_URL = "https://openrouter.ai/api/v1/auth/keys"
        const val OPENROUTER_KEY_INFO_URL = "https://openrouter.ai/api/v1/key"
        const val GEMINI_GET_KEY_URL = "https://aistudio.google.com/apikey"
        const val OPENROUTER_PRIVACY_URL = "https://openrouter.ai/settings/privacy"
        private const val GEMINI_MODELS_URL = "https://generativelanguage.googleapis.com/v1beta/models/"

        fun isOpenRouterCallbackUrl(url: String): Boolean =
            url.startsWith(OPENROUTER_CALLBACK_URL, ignoreCase = true)

        /** Extracts `code` / `state` query params from the loopback callback URL. */
        fun parseCallback(url: String): Pair<String?, String?> {
            val query = url.substringAfter('?', "").substringBefore('#')
            var code: String? = null
            var state: String? = null
            query.split('&').forEach { pair ->
                val key = pair.substringBefore('=')
                val value = java.net.URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
                when (key) {
                    "code" -> code = value.takeIf { it.isNotBlank() }
                    "state" -> state = value.takeIf { it.isNotBlank() }
                }
            }
            return code to state
        }

        fun looksLikeOpenRouterKey(key: String): Boolean =
            key.startsWith("sk-or-") && key.length >= 24 && key.none { it.isWhitespace() }

        fun looksLikeGeminiKey(key: String): Boolean =
            key.length in 30..64 && key.none { it.isWhitespace() }
    }

    /** Builds a fresh S256 PKCE request. A tiny $0.01 credit cap is prefilled as a belt-and-braces guard. */
    fun createOpenRouterPkceRequest(): OpenRouterPkceRequest {
        val verifier = randomUrlSafe(32)
        val state = randomUrlSafe(16)
        val challenge = s256Challenge(verifier)
        val url = buildString {
            append(OPENROUTER_AUTH_BASE)
            append("?callback_url=").append(enc(OPENROUTER_CALLBACK_URL))
            append("&code_challenge=").append(challenge)
            append("&code_challenge_method=S256")
            append("&state=").append(state)
            append("&key_label=").append(enc("Focal Browser (free models)"))
            append("&limit=0.01")
        }
        return OpenRouterPkceRequest(authorizationUrl = url, codeVerifier = verifier, state = state)
    }

    /** Exchanges an authorization code for a user-controlled OpenRouter key. */
    suspend fun exchangeOpenRouterCode(code: String, codeVerifier: String): Result<String> =
        withContext(ioDispatcher) {
            try {
                val body = buildJsonObject {
                    put("code", code)
                    put("code_verifier", codeVerifier)
                    put("code_challenge_method", "S256")
                }.toString()
                val resp = transport.post(OPENROUTER_KEY_EXCHANGE_URL, emptyMap(), body)
                if (!resp.isSuccess) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            when (resp.status) {
                                403 -> "Sign-in expired. Please try again."
                                else -> "OpenRouter sign-in failed (${resp.status})."
                            },
                        ),
                    )
                }
                val key = (json.parseToJsonElement(resp.body) as? JsonObject)
                    ?.get("key")?.let { (it as? JsonPrimitive)?.contentOrNull }
                if (key.isNullOrBlank()) {
                    Result.failure(IllegalStateException("OpenRouter didn't return a key."))
                } else {
                    Result.success(key)
                }
            } catch (e: IOException) {
                Result.failure(IllegalStateException("Network error during sign-in."))
            } catch (e: Exception) {
                Result.failure(IllegalStateException("OpenRouter sign-in failed."))
            }
        }

    suspend fun validateKey(provider: CloudAiProvider, rawKey: String): KeyValidationResult =
        withContext(ioDispatcher) {
            val key = rawKey.trim()
            if (key.isEmpty()) return@withContext KeyValidationResult.Invalid("Paste a key first.")
            try {
                when (provider) {
                    CloudAiProvider.GEMINI -> validateGemini(key)
                    CloudAiProvider.OPENROUTER -> validateOpenRouter(key)
                }
            } catch (_: IOException) {
                KeyValidationResult.Invalid("Couldn't reach ${provider.displayName}. Check your connection.")
            } catch (_: Exception) {
                KeyValidationResult.Invalid("Couldn't verify this key.")
            }
        }

    private fun validateGemini(key: String): KeyValidationResult {
        if (!looksLikeGeminiKey(key)) {
            return KeyValidationResult.Invalid("That doesn't look like an AI Studio API key.")
        }
        val resp = transport.get(
            GEMINI_MODELS_URL + CloudAiCatalog.GEMINI_HYDROGEN_ID,
            mapOf("x-goog-api-key" to key),
        )
        return when {
            resp.isSuccess -> KeyValidationResult.Valid("Gemini 4 Hydrogen · Free tier")
            resp.status == 400 || resp.status == 401 || resp.status == 403 ->
                KeyValidationResult.Invalid("Google rejected this key.")
            resp.status == 404 -> KeyValidationResult.Invalid("Gemini 4 Hydrogen isn't available for this key.")
            resp.status == 429 -> KeyValidationResult.Valid("Gemini 4 Hydrogen · Rate limited right now")
            else -> KeyValidationResult.Invalid("Google returned ${resp.status}. Try again.")
        }
    }

    private fun validateOpenRouter(key: String): KeyValidationResult {
        if (!looksLikeOpenRouterKey(key)) {
            return KeyValidationResult.Invalid("OpenRouter keys start with sk-or-.")
        }
        val resp = transport.get(OPENROUTER_KEY_INFO_URL, mapOf("Authorization" to "Bearer $key"))
        if (!resp.isSuccess) {
            return if (resp.status == 401 || resp.status == 403) {
                KeyValidationResult.Invalid("OpenRouter rejected this key.")
            } else {
                KeyValidationResult.Invalid("OpenRouter returned ${resp.status}. Try again.")
            }
        }
        val data = (json.parseToJsonElement(resp.body) as? JsonObject)?.get("data") as? JsonObject
        val isFreeTier = (data?.get("is_free_tier") as? JsonPrimitive)?.booleanOrNull
        val status = when (isFreeTier) {
            true -> "Free models only · ~50 requests/day"
            false -> "Free models only · higher daily limit"
            null -> "Free models only"
        }
        return KeyValidationResult.Valid(status)
    }

    internal fun s256Challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun randomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
