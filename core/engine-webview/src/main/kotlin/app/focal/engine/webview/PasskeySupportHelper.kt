package app.focal.engine.webview

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.view.autofill.AutofillManager
import android.webkit.WebSettings
import androidx.credentials.CredentialManager
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * Runtime diagnostics snapshot for Android 14+ Passkeys (Credential Manager) & WebAuthn bridging.
 */
data class PasskeyDiagnosticsSnapshot(
    val apiLevel: Int,
    val supportsThirdPartyCredentialProviders: Boolean,
    val webViewSupportsWebAuthentication: Boolean,
    val credentialManagerAvailable: Boolean,
    val autofillServiceEnabled: Boolean,
    val effectiveWebAuthnModeLabel: String,
)

/**
 * Configures Android 14+ Passkeys (Credential Manager) & WebAuthn bridging for Focal's `WebView`.
 *
 * - Regular tabs with passkeys enabled opt into [WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER],
 *   bridging `navigator.credentials.create/get({ publicKey })` to Android's Credential Manager
 *   (Bitwarden, 1Password, Proton Pass, KeePassDX, Google Password Manager).
 * - Private Aperture (`◎`) tabs strictly enforce [WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_NONE]
 *   so personal passkeys are never surfaced inside ephemeral browsing sessions.
 */
object PasskeySupportHelper {

    fun resolveWebAuthnSupportMode(
        isPrivate: Boolean,
        passkeysEnabled: Boolean,
    ): Int {
        if (isPrivate || !passkeysEnabled) {
            return WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_NONE
        }
        return WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER
    }

    @SuppressLint("RequiresFeature")
    fun applyWebAuthnSupport(
        settings: WebSettings,
        isPrivate: Boolean,
        passkeysEnabled: Boolean,
    ): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
            return false
        }
        val mode = resolveWebAuthnSupportMode(isPrivate = isPrivate, passkeysEnabled = passkeysEnabled)
        return runCatching {
            WebSettingsCompat.setWebAuthenticationSupport(settings, mode)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("RequiresFeature")
    fun inspectDiagnostics(
        context: Context,
        passkeysEnabled: Boolean,
    ): PasskeyDiagnosticsSnapshot {
        val apiLevel = Build.VERSION.SDK_INT
        val supportsThirdParty = apiLevel >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val webViewSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)
        }.getOrDefault(false)
        val credentialManagerReady = runCatching {
            CredentialManager.create(context.applicationContext)
            true
        }.getOrDefault(false)
        val autofillEnabled = runCatching {
            val afm = context.getSystemService(AutofillManager::class.java)
            afm != null && afm.isAutofillSupported && afm.hasEnabledAutofillServices()
        }.getOrDefault(false)

        val modeLabel = when {
            !passkeysEnabled -> "Disabled"
            !webViewSupported -> "WebView update required"
            supportsThirdParty && credentialManagerReady -> "Active (Android 14+ Credential Manager)"
            credentialManagerReady -> "Active (WebAuthn)"
            else -> "WebAuthn enabled"
        }

        return PasskeyDiagnosticsSnapshot(
            apiLevel = apiLevel,
            supportsThirdPartyCredentialProviders = supportsThirdParty,
            webViewSupportsWebAuthentication = webViewSupported,
            credentialManagerAvailable = credentialManagerReady,
            autofillServiceEnabled = autofillEnabled,
            effectiveWebAuthnModeLabel = modeLabel,
        )
    }
}
