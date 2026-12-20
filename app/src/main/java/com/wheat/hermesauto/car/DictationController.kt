package com.wheat.hermesauto.car

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.wheat.hermesauto.R

/**
 * One dictation turn: the phone's microphone through on-device speech
 * recognition where the device offers it (network recognition otherwise).
 * This is the mechanism any voice app uses while Android Auto projects —
 * the car's own microphone is only routed to the head unit's assistant,
 * never to third-party apps (Snipd records the same way).
 *
 * The platform enforces the main thread for every SpeechRecognizer call —
 * creating one off the main thread throws — so the whole lifecycle runs on
 * the main looper. RecognitionListener callbacks arrive on a binder thread;
 * the volatile flags and the media service's main.post keep that safe.
 */
class DictationController(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
) {

    private val handler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null

    @Volatile
    var isListening: Boolean = false
        private set

    /** An intentional cancel must not surface its error as a failed dictation. */
    @Volatile
    private var cancelledByUser = false

    /** Starts listening; [onError] fires with the reason when the mic is missing or busy. */
    fun start() {
        handler.post {
            if (isListening) return@post
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                onError(context.getString(R.string.mic_missing))
                return@post
            }
            cancelledByUser = false
            try {
                // On-device first (the spec asks for on-device where possible),
                // falling back to the platform recognizer (which may use the
                // network) when there is none or it fails to create. Both
                // factories throw rather than returning null, and both enforce
                // the main thread — hence the catch and the main-looper handler.
                val rec = try {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } catch (_: Exception) {
                    null
                } ?: SpeechRecognizer.createSpeechRecognizer(context)
                recognizer = rec
                rec.setRecognitionListener(listener)
                rec.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH))
                isListening = true
            } catch (e: Exception) {
                // Never let an uncaught exception escape here: a crashed
                // process kills the car surface for the whole drive.
                isListening = false
                Log.w(TAG, "dictation failed to start", e)
                onError(context.getString(R.string.dictation_fail))
            }
        }
    }

    /** Cancels the current listening turn (the car's stop button). */
    fun cancel() {
        handler.post {
            if (!isListening) return@post
            cancelledByUser = true
            isListening = false
            recognizer?.cancel()
        }
    }

    fun release() {
        handler.post {
            isListening = false
            recognizer?.destroy()
            recognizer = null
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults.spokenText()?.let(onPartial)
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            val text = results.spokenText()
            Log.i(TAG, "recognition finished: ${text?.length ?: 0} chars")
            if (text != null) {
                onFinal(text)
            } else {
                fail()
            }
        }

        override fun onError(error: Int) {
            isListening = false
            Log.w(TAG, "recognizer error: $error")
            fail(messageFor(error))
        }
    }

    private fun fail(message: String? = null) {
        if (cancelledByUser) {
            cancelledByUser = false
            return
        }
        onError(message ?: context.getString(R.string.dictation_fail))
    }

    private fun messageFor(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> context.getString(R.string.mic_missing)
        SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            context.getString(R.string.mic_busy)
        else -> context.getString(R.string.dictation_fail)
    }

    @Suppress("UNCHECKED_CAST")
    private fun Bundle?.spokenText(): String? {
        this ?: return null
        val list = get(SpeechRecognizer.RESULTS_RECOGNITION) as? ArrayList<String>
        return list?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val TAG = "HermesAuto"
    }
}