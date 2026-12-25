package support.ankita.core.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/**
 * The "Listen" button: reads text aloud with the phone's own text-to-speech (no network, nothing leaves the phone).
 * When the phone has no voice for the language (common for Telugu on cheap phones), [speak] answers
 * [Outcome.LANGUAGE_UNAVAILABLE] and the caller plays server clips instead ([ClipPlayer], `/v1/me/schemes/{code}/listen`).
 */
class Speaker(context: Context) {
    enum class Outcome { SPOKEN, LANGUAGE_UNAVAILABLE, ENGINE_UNAVAILABLE, STOPPED }

    private val ready = CompletableDeferred<Boolean>()
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        ready.complete(status == TextToSpeech.SUCCESS)
    }
    private val pending = HashMap<String, (Outcome) -> Unit>()

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finish(utteranceId, Outcome.SPOKEN)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId, Outcome.STOPPED)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finish(utteranceId, Outcome.ENGINE_UNAVAILABLE)
            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, Outcome.ENGINE_UNAVAILABLE)
        })
    }

    private fun finish(id: String?, outcome: Outcome) {
        val cb = synchronized(pending) { pending.remove(id) } ?: return
        cb(outcome)
    }

    /** True when an on-device voice for [lang] is installed. */
    suspend fun canSpeak(lang: String): Boolean {
        if (!ready.await()) return false
        val r = tts.isLanguageAvailable(localeOf(lang))
        return r == TextToSpeech.LANG_AVAILABLE || r == TextToSpeech.LANG_COUNTRY_AVAILABLE || r == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
    }

    /** The first of [langs] this phone has a voice for (a language can be read by the voice of a near one: Bhojpuri by the Hindi voice). */
    suspend fun voiceFor(langs: List<String>): String? = langs.firstOrNull { canSpeak(it) }

    /** Speaks [text] in the app language [lang] with the best voice this phone has for it. */
    suspend fun read(text: String, lang: String): Outcome {
        if (!ready.await()) return Outcome.ENGINE_UNAVAILABLE
        return speak(text, voiceFor(voicesOf(lang)) ?: return Outcome.LANGUAGE_UNAVAILABLE)
    }

    suspend fun speak(text: String, lang: String): Outcome {
        if (!ready.await()) return Outcome.ENGINE_UNAVAILABLE
        if (!canSpeak(lang)) return Outcome.LANGUAGE_UNAVAILABLE
        val set = tts.setLanguage(localeOf(lang))
        if (set == TextToSpeech.LANG_MISSING_DATA || set == TextToSpeech.LANG_NOT_SUPPORTED) return Outcome.LANGUAGE_UNAVAILABLE
        tts.setSpeechRate(0.9f)
        return suspendCancellableCoroutine { cont ->
            val id = UUID.randomUUID().toString()
            synchronized(pending) { pending[id] = { if (cont.isActive) cont.resume(it) } }
            val chunks = text.chunked(TextToSpeech.getMaxSpeechInputLength() - 1)
            chunks.forEachIndexed { i, chunk ->
                val uid = if (i == chunks.lastIndex) id else "$id-$i"
                tts.speak(chunk, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, uid)
            }
            cont.invokeOnCancellation { tts.stop() }
        }
    }

    fun stop() {
        tts.stop()
    }

    fun shutdown() {
        tts.shutdown()
    }

    companion object {
        /** A near voice is better than none: Hindi reads Bhojpuri, and Urdu where the words are the same (the website does this too). */
        fun voicesOf(lang: String): List<String> = when (lang) {
            "bho" -> listOf("bho", "hi")
            "ur" -> listOf("ur", "hi")
            else -> listOf(lang)
        }

        fun localeOf(lang: String): Locale = Locale.forLanguageTag(lang.substringBefore('-') + "-IN")
    }
}

/** Plays server-rendered clips (presigned URLs) one after another. Streams; nothing is stored on the phone. */
class ClipPlayer {
    private var player: MediaPlayer? = null

    suspend fun play(urls: List<String>) {
        for (url in urls) playOne(url)
    }

    private suspend fun playOne(url: String) = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mp.setOnPreparedListener { it.start() }
            mp.setOnCompletionListener {
                it.release()
                player = null
                if (cont.isActive) cont.resume(Unit)
            }
            mp.setOnErrorListener { p, _, _ ->
                p.release()
                player = null
                if (cont.isActive) cont.resume(Unit)
                true
            }
            try {
                mp.setDataSource(url)
                mp.prepareAsync()
            } catch (e: Exception) {
                mp.release()
                player = null
                cont.resume(Unit)
            }
            cont.invokeOnCancellation {
                runCatching { mp.stop() }
                mp.release()
                player = null
            }
        }
    }

    fun stop() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
    }
}
