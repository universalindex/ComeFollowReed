package com.comefollowreed.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Proof-of-life for the bundled Kokoro model. Requires a device/emulator with
 * the native sherpa-onnx libs (arm64-v8a or x86_64) - run via:
 *   ./gradlew :app:connectedDebugAndroidTest
 * or the Run button with a device attached.
 */
@RunWith(AndroidJUnit4::class)
class KokoroTtsInstrumentedTest {

    @Test
    fun engineCreatesFromBundledAssets() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Surface the real failure cause instead of a bare null: runCatching inside
        // create() swallows it, so re-run the copy+config steps' error message via
        // the exception path by asserting on a direct call.
        val tts = try {
            KokoroTts.create(context)
        } catch (t: Throwable) {
            throw AssertionError("KokoroTts.create threw", t)
        }
        assertNotNull(
            "OfflineTts failed to initialize - see logcat tag KokoroTts for the cause",
            tts
        )
        tts!!.release()
    }

    @Test
    fun synthesizeProducesNonSilentAudio() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tts = KokoroTts.create(context) ?: return // covered by the test above
        val samples = tts.synthesize("Behold, the Messiah shall come.")
        assertTrue("no samples generated", samples.isNotEmpty())
        // Non-silent check: peak amplitude well above noise floor.
        val peak = samples.maxOf { kotlin.math.abs(it) }
        assertTrue("output is silent (peak=$peak)", peak > 0.01f)
        assertEquals(24000, tts.sampleRate)
        tts.release()
    }
}
