package com.wheat.hermesauto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.wheat.hermesauto.car.DictationController
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * On-device probe for the car dictation failure ("Didn't catch that" the
 * instant Talk is pressed). Runs the exact SpeechRecognizer chain
 * DictationController uses, inside the app's own process, and logs every
 * step so logcat shows precisely where the chain breaks.
 *
 * SpeechRecognizer enforces the main thread, so creation and startListening
 * go through runOnMainSync; the test thread waits on the callbacks.
 *
 * Read the results with:  adb logcat -d -s HermesRepro
 */
class DictationProbeTest {

    @Test
    fun probeRecognitionChain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val tag = "HermesRepro"
        val t0 = SystemClock.elapsedRealtime()

        // 1. Package visibility: can the app see any recognition service?
        val pm = ctx.packageManager
        val byRecognize = pm.queryIntentServices(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0,
        )
        Log.i(tag, "queryIntentServices(ACTION_RECOGNIZE_SPEECH): ${byRecognize.size}")
        val byServiceAction = pm.queryIntentServices(
            Intent("android.speech.RecognitionService"), 0,
        )
        Log.i(tag, "queryIntentServices(RecognitionService action): ${byServiceAction.size}")
        byServiceAction.forEach {
            Log.i(tag, "  service: ${it.serviceInfo.packageName}/${it.serviceInfo.name}")
        }

        // 2. Mic permission as the app sees it.
        val granted = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        Log.i(tag, "RECORD_AUDIO granted: $granted")

        // 3. Raw platform recognizer on the main thread: does it bind, open
        //    the mic, and what error code ends a silent session?
        rawProbe(ctx, tag, t0)

        // 4. The real DictationController end-to-end (on-device first, then
        //    platform fallback — exactly the production path).
        controllerProbe(ctx, tag, t0)

        Log.i(tag, "probe done in ${SystemClock.elapsedRealtime() - t0}ms")
    }

    /** Starts a raw platform recognizer on main, logs callbacks, waits up to 8 s. */
    private fun rawProbe(ctx: Context, tag: String, t0: Long) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val latch = CountDownLatch(1)
        var rec: SpeechRecognizer? = null
        instrumentation.runOnMainSync {
            rec = try {
                SpeechRecognizer.createSpeechRecognizer(ctx)
            } catch (e: Throwable) {
                Log.w(tag, "[raw] create threw: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            rec?.let { r ->
                r.setRecognitionListener(listener(tag, "raw", t0, latch))
                try {
                    r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH))
                    Log.i(tag, "[raw] startListening returned normally (main thread)")
                } catch (e: Throwable) {
                    Log.w(tag, "[raw] startListening threw: " +
                        "${e.javaClass.simpleName}: ${e.message}")
                    latch.countDown()
                }
            } ?: latch.countDown()
        }
        report(tag, "raw", latch, 8)
        rec?.let { r -> instrumentation.runOnMainSync { r.destroy() } }
    }

    /** Runs the production DictationController and waits for its outcome. */
    private fun controllerProbe(ctx: Context, tag: String, t0: Long) {
        val latch = CountDownLatch(1)
        val controller = DictationController(
            ctx,
            onPartial = { },
            onFinal = { text ->
                Log.i(tag, "[controller] +${SystemClock.elapsedRealtime() - t0}ms " +
                    "onFinal: $text")
                latch.countDown()
            },
            onError = { message ->
                Log.w(tag, "[controller] +${SystemClock.elapsedRealtime() - t0}ms " +
                    "onError: $message")
                latch.countDown()
            },
        )
        controller.start()
        report(tag, "controller", latch, 12)
        controller.release()
    }

    private fun listener(
        tag: String,
        label: String,
        t0: Long,
        latch: CountDownLatch,
    ) = object : RecognitionListener {
        private fun hit(name: String) {
            Log.i(tag, "[$label] +${SystemClock.elapsedRealtime() - t0}ms $name")
        }

        override fun onReadyForSpeech(params: Bundle?) {
            hit("onReadyForSpeech"); latch.countDown()
        }

        override fun onBeginningOfSpeech() = hit("onBeginningOfSpeech")
        override fun onRmsChanged(rmsdB: Float) = hit("onRmsChanged rms=$rmsdB")
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = hit("onEndOfSpeech")
        override fun onEvent(eventType: Int, params: Bundle?) = hit("onEvent $eventType")
        override fun onPartialResults(partialResults: Bundle?) = hit("onPartialResults")

        override fun onResults(results: Bundle?) {
            hit("onResults")
            latch.countDown()
        }

        override fun onError(error: Int) {
            Log.w(tag, "[$label] +${SystemClock.elapsedRealtime() - t0}ms onError code=$error")
            latch.countDown()
        }
    }

    private fun report(tag: String, label: String, latch: CountDownLatch, seconds: Long) {
        if (!latch.await(seconds, TimeUnit.SECONDS)) {
            Log.w(tag, "[$label] no callback within ${seconds}s (bind likely hanging)")
        }
    }
}