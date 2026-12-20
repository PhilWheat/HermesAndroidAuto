package com.wheat.hermesauto.car

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Speaks Hermes replies through the car's voice-assistant audio channel
 * (on-device TextToSpeech, ducking whatever else plays). The notification
 * companion covers the not-in-app case; this covers the in-app case, where
 * Android Auto does not relay notifications.
 *
 * [preferredVoice] is consulted once the engine initializes: the saved
 * voice name from settings, or null for the system default.
 */
class CarSpeaker(
    private val context: Context,
    private val preferredVoice: () -> String?,
) {

    private val utterances = AtomicLong(0)

    private val audioManager = context.getSystemService(AudioManager::class.java)

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready = false

    private var focusRequest: AudioFocusRequest? = null

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts
                if (engine != null) {
                    engine.language = Locale.US
                    engine.setAudioAttributes(speechAttributes)
                    applyPreferredVoice(engine)
                    engine.setOnUtteranceProgressListener(
                        object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}

                            override fun onDone(utteranceId: String?) {
                                abandonFocus()
                            }

                            override fun onError(utteranceId: String?) {
                                abandonFocus()
                            }
                        },
                    )
                    ready = true
                }
            }
        }
    }

    /** The voices this device's engine offers, for the settings picker. */
    fun availableVoices(): List<String> =
        tts?.voices?.map { it.name }?.sorted() ?: emptyList()

    private fun applyPreferredVoice(engine: TextToSpeech) {
        val wanted = preferredVoice() ?: return
        val match = engine.voices.firstOrNull { it.name == wanted } ?: return
        engine.setVoice(match)
    }

    /** Speaks [text], interrupting any previous utterance. */
    fun speak(text: String) {
        if (!ready || text.isBlank()) return
        requestFocus()
        val engine = tts ?: return
        engine.speak(
            text,
            TextToSpeech.QUEUE_FLUSH,
            null,
            "hermes_reply_${utterances.incrementAndGet()}",
        )
    }

    /** Stops any current speech. */
    fun stop() {
        tts?.stop()
        abandonFocus()
    }

    private fun requestFocus() {
        if (audioManager == null) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAttributes)
            .setOnAudioFocusChangeListener { loss ->
                if (loss == AudioManager.AUDIOFOCUS_LOSS) stop()
            }
            .build()
        focusRequest = request
        audioManager.requestAudioFocus(request)
    }

    private fun abandonFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        audioManager?.abandonAudioFocusRequest(request)
    }
}
