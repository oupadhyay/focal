package app.focal.engine.webview

import androidx.webkit.WebSettingsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PasskeyAndSlimTranslatorTest {

    @Test
    fun passkeySupportHelper_strictlyEnforcesNoneInPrivateApertureAndForBrowserInRegularMode() {
        assertEquals(
            WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER,
            PasskeySupportHelper.resolveWebAuthnSupportMode(isPrivate = false, passkeysEnabled = true),
        )
        assertEquals(
            WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_NONE,
            PasskeySupportHelper.resolveWebAuthnSupportMode(isPrivate = false, passkeysEnabled = false),
        )
        assertEquals(
            WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_NONE,
            PasskeySupportHelper.resolveWebAuthnSupportMode(isPrivate = true, passkeysEnabled = true),
        )
        assertEquals(
            WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_NONE,
            PasskeySupportHelper.resolveWebAuthnSupportMode(isPrivate = true, passkeysEnabled = false),
        )
    }

    @Test
    fun lightweightLanguageIdentifier_detectsMajorScriptsAndLatinLanguagesOffline() {
        assertEquals(
            "ja",
            LightweightLanguageIdentifier.identify("これは日本のニュース記事です。最新技術について説明します。"),
        )
        assertEquals(
            "ko",
            LightweightLanguageIdentifier.identify("이것은 한국어 뉴스 기사입니다. 최신 기술을 소개합니다."),
        )
        assertEquals(
            "zh",
            LightweightLanguageIdentifier.identify("这是一篇中文新闻报道，介绍最新的开源浏览器技术与性能优化。"),
        )
        assertEquals(
            "ru",
            LightweightLanguageIdentifier.identify("Это новостная статья на русском языке о современных браузерах."),
        )
        assertEquals(
            "de",
            LightweightLanguageIdentifier.identify("Der neue Browser und die schnelle Darstellung mit dem System auf der Seite sind nicht langsam."),
        )
        assertEquals(
            "fr",
            LightweightLanguageIdentifier.identify("Les nouvelles fonctionnalites dans ce navigateur pour vous avec les performances sur mobile sont rapides."),
        )
        assertEquals(
            "es",
            LightweightLanguageIdentifier.identify("Los nuevos navegadores para las paginas web con una interfaz rapida sobre todo para todos los usuarios."),
        )
        assertEquals(
            "en",
            LightweightLanguageIdentifier.identify("The modern mobile browser with fast rendering and privacy protection for your daily reading."),
        )
        assertNull(LightweightLanguageIdentifier.identify("12345"))
    }
}
