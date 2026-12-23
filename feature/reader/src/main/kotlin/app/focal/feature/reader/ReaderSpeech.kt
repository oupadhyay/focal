package app.focal.feature.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.focal.engine.api.ReadableDocument
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ReaderSpeechState { IDLE, STARTING, SPEAKING, PAUSED, UNAVAILABLE }

/** One piece of speech. [blockIndex] is [TITLE_BLOCK] for the article title. */
internal data class ReaderSpeechChunk(val blockIndex: Int, val text: String) {
    companion object {
        const val TITLE_BLOCK = -1
    }
}

internal object ReaderSpeechText {

    /** Splits the article into pieces that fit the speech engine limit, at sentence ends if possible. */
    fun chunks(title: String, blocks: List<String>, maxLength: Int): List<ReaderSpeechChunk> = buildList {
        split(title, maxLength).forEach { add(ReaderSpeechChunk(ReaderSpeechChunk.TITLE_BLOCK, it)) }
        blocks.forEachIndexed { index, text ->
            split(text, maxLength).forEach { add(ReaderSpeechChunk(index, it)) }
        }
    }

    fun split(text: String, maxLength: Int): List<String> {
        var rest = text.trim()
        val parts = mutableListOf<String>()
        while (rest.length > maxLength) {
            val window = rest.substring(0, maxLength)
            val sentenceEnd = window.indexOfLast { it in SENTENCE_ENDS }
            val space = window.indexOfLast(Char::isWhitespace)
            val cut = when {
                sentenceEnd >= maxLength / 3 -> sentenceEnd + 1
                space > 0 -> space
                Character.isHighSurrogate(window.last()) -> maxLength - 1
                else -> maxLength
            }
            rest.substring(0, cut).trim().takeIf { it.isNotEmpty() }?.let(parts::add)
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) parts.add(rest)
        return parts
    }

    private const val SENTENCE_ENDS = ".!?。！？"
}

internal data class ReaderVoiceOption(
    val name: String,
    val locale: Locale,
    val quality: Int,
    val isOnDevice: Boolean,
)

internal object ReaderVoiceChoice {

    /**
     * Picks an on-device voice for [language], or null when there is none. The [current] voice wins
     * if it fits. Otherwise the order is preferred country, quality, then name for a stable result.
     */
    fun pick(
        voices: List<ReaderVoiceOption>,
        current: ReaderVoiceOption?,
        language: Locale,
        preferredCountries: List<String>,
    ): ReaderVoiceOption? {
        val usable = voices.filter { it.isOnDevice && iso3(it.locale) == iso3(language) }
        usable.firstOrNull { it.name == current?.name }?.let { return it }
        return usable.minWithOrNull(
            compareBy<ReaderVoiceOption> { voice ->
                preferredCountries.indexOf(voice.locale.country).let { if (it < 0) Int.MAX_VALUE else it }
            }
                .thenByDescending { it.quality }
                .thenBy { it.name },
        )
    }

    private fun iso3(locale: Locale): String =
        runCatching { locale.isO3Language }.getOrDefault(locale.language)
}

/**
 * Reads a Reader article aloud with the system speech engine. An on-device voice is always tried
 * first, and private articles never use any other voice. All state changes happen on the main thread.
 */
internal class ReaderSpeechController(
    context: Context,
    private val scope: CoroutineScope,
    private val document: ReadableDocument,
    private val isPrivate: Boolean,
) {
    var state by mutableStateOf(ReaderSpeechState.IDLE)
        private set

    /** Block that is being read now, or [NO_BLOCK]. */
    var currentBlock by mutableIntStateOf(NO_BLOCK)
        private set

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(audioAttributes)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change -> if (change < 0) pause() }, mainHandler)
        .build()

    private var engine: TextToSpeech? = null
    private var chunks: List<ReaderSpeechChunk> = emptyList()
    private var nextChunk = 0
    private var run = 0
    private var hasSpoken = false
    private var released = false

    fun toggle() {
        when (state) {
            ReaderSpeechState.STARTING -> stop()
            ReaderSpeechState.SPEAKING -> pause()
            ReaderSpeechState.PAUSED -> speakFrom(nextChunk)
            ReaderSpeechState.IDLE, ReaderSpeechState.UNAVAILABLE -> start()
        }
    }

    fun release() {
        released = true
        stop()
        engine?.shutdown()
        engine = null
    }

    private fun start() {
        state = ReaderSpeechState.STARTING
        nextChunk = 0
        if (engine != null) {
            speakFrom(0)
            return
        }
        engine = TextToSpeech(appContext) { status ->
            // The callback can run before the constructor returns, so continue on the next loop turn.
            mainHandler.post { onEngineReady(status) }
        }
    }

    private fun onEngineReady(status: Int) {
        val ready = engine
        if (released || ready == null) return
        if (status != TextToSpeech.SUCCESS) {
            ready.shutdown()
            engine = null
            state = ReaderSpeechState.UNAVAILABLE
            return
        }
        ready.setAudioAttributes(audioAttributes)
        ready.setOnUtteranceProgressListener(progressListener)
        chunks = ReaderSpeechText.chunks(
            title = document.title,
            blocks = document.effectiveBlocks.map { it.text },
            maxLength = TextToSpeech.getMaxSpeechInputLength().coerceAtMost(MAX_CHUNK_LENGTH),
        )
        scope.launch {
            val locale = withContext(Dispatchers.Default) { detectLocale() }
            if (released || state != ReaderSpeechState.STARTING) return@launch
            if (!selectVoice(ready, locale)) {
                fail()
                return@launch
            }
            speakFrom(0)
        }
    }

    /** Returns false when a private article has no on-device voice. */
    private fun selectVoice(ready: TextToSpeech, articleLocale: Locale?): Boolean {
        val current = runCatching { ready.voice }.getOrNull()
        val voices = runCatching { ready.voices }.getOrNull().orEmpty()
        val preferred = current?.locale ?: Locale.getDefault()
        val choice = ReaderVoiceChoice.pick(
            voices = voices.map { it.toOption() },
            current = current?.toOption(),
            language = articleLocale ?: preferred,
            preferredCountries = listOf(preferred.country, Locale.getDefault().country),
        )
        if (choice != null) {
            return ready.setVoice(voices.first { it.name == choice.name }) == TextToSpeech.SUCCESS || !isPrivate
        }
        if (isPrivate) return false
        if (articleLocale != null && ready.isLanguageAvailable(articleLocale) >= TextToSpeech.LANG_AVAILABLE) {
            ready.setLanguage(articleLocale)
        }
        return true
    }

    private fun Voice.toOption() = ReaderVoiceOption(
        name = name,
        locale = locale,
        quality = quality,
        isOnDevice = !isNetworkConnectionRequired &&
            features.orEmpty().none { it == TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED || it == ALIAS_VOICE_FEATURE },
    )

    private fun detectLocale(): Locale? = runCatching {
        val sample = document.effectiveBlocks.joinToString(" ") { it.text }.take(LANGUAGE_SAMPLE_LENGTH)
        val result = appContext.getSystemService(TextClassificationManager::class.java)
            .textClassifier
            .detectLanguage(TextLanguage.Request.Builder(sample).build())
        if (result.localeHypothesisCount == 0) return@runCatching null
        val detected = result.getLocale(0)
        detected.toLocale().takeIf { result.getConfidenceScore(detected) >= MIN_LANGUAGE_CONFIDENCE }
    }.getOrNull()

    private fun speakFrom(index: Int) {
        val ready = engine
        if (ready == null || index >= chunks.size) {
            stop()
            return
        }
        if (audioManager?.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            state = if (index == 0) ReaderSpeechState.IDLE else ReaderSpeechState.PAUSED
            return
        }
        run += 1
        nextChunk = index
        currentBlock = chunks[index].blockIndex
        state = ReaderSpeechState.SPEAKING
        for (position in index until chunks.size) {
            val mode = if (position == index) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            if (ready.speak(chunks[position].text, mode, null, "$run:$position") != TextToSpeech.SUCCESS) {
                fail()
                return
            }
        }
    }

    private fun pause() {
        if (state != ReaderSpeechState.SPEAKING) return
        run += 1
        engine?.stop()
        state = ReaderSpeechState.PAUSED
        audioManager?.abandonAudioFocusRequest(focusRequest)
    }

    private fun fail() {
        stop()
        state = ReaderSpeechState.UNAVAILABLE
    }

    private fun stop() {
        run += 1
        engine?.stop()
        nextChunk = 0
        currentBlock = NO_BLOCK
        state = ReaderSpeechState.IDLE
        audioManager?.abandonAudioFocusRequest(focusRequest)
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String) = onMain(utteranceId) { position ->
            hasSpoken = true
            nextChunk = position
            currentBlock = chunks[position].blockIndex
        }

        override fun onDone(utteranceId: String) = onMain(utteranceId) { position ->
            if (position == chunks.lastIndex) stop()
        }

        @Deprecated("Replaced by onError(String, Int)")
        override fun onError(utteranceId: String) = Unit

        override fun onError(utteranceId: String, errorCode: Int) = onMain(utteranceId) { position ->
            when {
                // The engine starts but its voice data is missing or damaged.
                !hasSpoken -> fail()
                position == chunks.lastIndex -> stop()
            }
        }

        private fun onMain(utteranceId: String, action: (position: Int) -> Unit) {
            mainHandler.post {
                val (utteranceRun, position) = utteranceId.split(':').map(String::toInt)
                if (utteranceRun == run && state == ReaderSpeechState.SPEAKING) action(position)
            }
        }
    }

    companion object {
        const val NO_BLOCK = -2

        /** Google's "default for this language" voices report offline use but can go online. */
        private const val ALIAS_VOICE_FEATURE = "legacySetLanguageVoice"
        private const val MAX_CHUNK_LENGTH = 1_500
        private const val LANGUAGE_SAMPLE_LENGTH = 1_000
        private const val MIN_LANGUAGE_CONFIDENCE = 0.6f
    }
}
