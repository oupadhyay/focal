package app.focal.feature.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ReaderSpeechTextTest {

    @Test
    fun shortBlocksStayWholeAndEmptyBlocksAreSkipped() {
        val chunks = ReaderSpeechText.chunks("Title", listOf("One.", "  ", "Two."), maxLength = 100)
        assertEquals(
            listOf(ReaderSpeechChunk(-1, "Title"), ReaderSpeechChunk(0, "One."), ReaderSpeechChunk(2, "Two.")),
            chunks,
        )
    }

    @Test
    fun longTextIsCutAtSentenceEnds() {
        assertEquals(listOf("First one. Second.", "Third sentence."), ReaderSpeechText.split("First one. Second. Third sentence.", 20))
    }

    @Test
    fun textWithoutSpacesStillFitsTheLimitAndLosesNothing() {
        val text = "x".repeat(95)
        val parts = ReaderSpeechText.split(text, 20)
        assertTrue(parts.all { it.length <= 20 })
        assertEquals(text, parts.joinToString(""))
    }

    @Test
    fun surrogatePairsAreNotBroken() {
        val text = "😀".repeat(15)
        val parts = ReaderSpeechText.split(text, 9)
        assertTrue(parts.none { Character.isHighSurrogate(it.last()) })
        assertEquals(text, parts.joinToString(""))
    }

    private fun voice(name: String, tag: String, onDevice: Boolean = true, quality: Int = 400) =
        ReaderVoiceOption(name, Locale.forLanguageTag(tag), quality, onDevice)

    @Test
    fun onlineVoicesAreNeverPicked() {
        val online = voice("es-net", "es-US", onDevice = false)
        assertNull(ReaderVoiceChoice.pick(listOf(online), online, Locale.forLanguageTag("es"), listOf("US")))
        assertEquals(
            "es-local",
            ReaderVoiceChoice.pick(listOf(online, voice("es-local", "es-ES")), online, Locale.forLanguageTag("es"), listOf("US"))?.name,
        )
    }

    @Test
    fun userVoiceWinsThenCountryThenQuality() {
        val voices = listOf(voice("a", "en-US"), voice("b", "en-GB"), voice("c", "en-US", quality = 500))
        fun pick(current: ReaderVoiceOption?, country: String) =
            ReaderVoiceChoice.pick(voices, current, Locale.forLanguageTag("en"), listOf(country))?.name
        assertEquals("a", pick(voices[0], "GB"))
        assertEquals("b", pick(null, "GB"))
        assertEquals("c", pick(null, "US"))
        assertNull(ReaderVoiceChoice.pick(voices, voices[0], Locale.forLanguageTag("fr"), listOf("US")))
    }
}
