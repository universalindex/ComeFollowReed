package com.comefollowreed.core

import android.media.AudioAttributes
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Wraps the ML Kit GenAI Text-to-Speech API.
 *
 * ML Kit TTS runs on-device via AICore (Gemini Nano) and is ~50x faster than
 * real-time on supported devices (Pixel 8+, Galaxy S25+). It streams audio as
 * PCM chunks via Flow, which we collect into a single FloatArray for compatibility
 * with the existing PlaybackController pipeline.
 *
 * Falls back gracefully: [create] returns null on unsupported devices,
 * and callers should use [KittenTts] instead.
 */
class MlKitTts private constructor(
    private val client: com.google.mlkit.genai.texttospeech.SpeechSynthesizer,
) : TtsEngine {
    companion object {
        private const val TAG = "MlKitTts"

        /** ML Kit voice IDs and their descriptions. */
        val VOICE_NAMES = listOf(
            "star02", "star04", "star05", "star08",
            "star11", "star12", "star13", "star16",
        )

        val VOICE_DESCRIPTIONS = mapOf(
            "star02" to "Female, medium pitch",
            "star04" to "Male, medium-high pitch",
            "star05" to "Male, low pitch",
            "star08" to "Female, low pitch",
            "star11" to "Male, medium pitch (younger)",
            "star12" to "Female, medium-high pitch",
            "star13" to "Male, medium pitch",
            "star16" to "Female, medium-low pitch",
        )

        /**
         * Check if ML Kit TTS is available on this device and initialize.
         * Returns null if unavailable or initialization fails.
         */
        fun create(context: android.content.Context, voiceId: String = "star02"): MlKitTts? = runCatching {
            // Avoid the Kotlin DSL `speechSynthesizerOptions()` which has a binary-incompatible
            // $default bridge between alpha versions. Use the Builder directly instead.
            val options = com.google.mlkit.genai.texttospeech.SpeechSynthesizerOptions.Builder(Locale.US).build()
            val client = com.google.mlkit.genai.texttospeech.SpeechSynthesis.getClient(options)

            // Pass locale explicitly to avoid $default bridge binary incompat.
            val voices = runBlocking { client.getSupportedVoices(Locale.US) }
            val voice = voices.find { it.name == voiceId } ?: voices.firstOrNull() ?: return null

            // Check status.
            val status = runBlocking { client.checkStatus(voice) }
            Log.i(TAG, "checkStatus($voiceId): ${status.status} reason=${status.unavailableReason}")

            when (status.status) {
                com.google.mlkit.genai.common.FeatureStatus.AVAILABLE -> {
                    Log.i(TAG, "ML Kit TTS available with voice: ${voice.name}")
                    MlKitTts(client)
                }
                com.google.mlkit.genai.common.FeatureStatus.DOWNLOADABLE -> {
                    Log.i(TAG, "Voice ${voice.name} is downloadable, attempting download...")
                    runBlocking {
                        client.download(voice).collect { dlStatus ->
                            Log.d(TAG, "Download status: $dlStatus")
                        }
                    }
                    val recheck = runBlocking { client.checkStatus(voice) }
                    if (recheck.status == com.google.mlkit.genai.common.FeatureStatus.AVAILABLE) {
                        Log.i(TAG, "ML Kit TTS available after download: ${voice.name}")
                        MlKitTts(client)
                    } else {
                        Log.w(TAG, "Download completed but voice still not available")
                        null
                    }
                }
                else -> {
                    Log.w(TAG, "ML Kit TTS unavailable: ${status.status}")
                    null
                }
            }
        }.onFailure { Log.e(TAG, "MlKitTts.create failed", it) }.getOrNull()
    }

    override val sampleRate: Int = 24000
    override val cacheTag: String = "mlkit"
    override val numSpeakers: Int get() = VOICE_NAMES.size
    override val voiceNames: List<String> get() = VOICE_NAMES

    override fun voiceName(sid: Int): String {
        val id = VOICE_NAMES.getOrNull(sid) ?: return "Voice $sid"
        return VOICE_DESCRIPTIONS[id] ?: id
    }

    /**
     * Synthesize [text] to mono PCM floats in [-1, 1] at [sampleRate] Hz.
     * Blocking - call from a background thread.
     */
    override fun synthesize(
        text: String,
        sid: Int,
        speed: Float,
    ): FloatArray {
        val voiceId = VOICE_NAMES.getOrNull(sid) ?: VOICE_NAMES.first()
        return synthesizeWithVoice(text, voiceId)
    }

    override fun synthesizeFast(
        text: String,
        sid: Int,
        speed: Float,
    ): FloatArray = synthesize(text, sid, speed)

    private fun synthesizeWithVoice(text: String, voiceId: String): FloatArray {
        val voices = runBlocking { client.getSupportedVoices(Locale.US) }
        val voice = voices.find { it.name == voiceId } ?: voices.firstOrNull() ?: return FloatArray(0)

        // AudioAttributes are required by the SDK. ML Kit may auto-play audio
        // through its own AudioTrack when USAGE_MEDIA is set. Use USAGE_ASSISTANCE_SONIFICATION
        // which is a low-priority, non-media usage that shouldn't trigger audible playback
        // while still being a valid AudioAttributes for the request.
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        // Use pure reflection for SpeechSynthesizerRequest to avoid $default bridge
        // binary incompat between compile-time stubs and runtime DEX in alpha SDK.
        val inputClass = Class.forName("com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest\$Input\$Text")
        Log.w(TAG, "Input.Text constructors:")
        for (c in inputClass.constructors) {
            Log.w(TAG, "  ${c.parameterTypes.joinToString { it.simpleName }}")
        }
        val inputCtor = inputClass.constructors.firstOrNull { c ->
            c.parameterTypes.size == 2 &&
            c.parameterTypes[0] == String::class.java
        } ?: inputClass.constructors.first()
        val inputText = inputCtor.newInstance(text, voice)

        val requestClass = Class.forName("com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest")
        Log.w(TAG, "SpeechSynthesizerRequest constructors:")
        for (c in requestClass.constructors) {
            Log.w(TAG, "  ${c.parameterTypes.joinToString { it.simpleName }}")
        }
        // Runtime DEX has a 3-param ctor: (Input, AudioAttributes, QueueMode).
        // Find it by looking for the ctor with AudioAttributes as param 2.
        val requestCtor = requestClass.constructors.firstOrNull { c ->
            c.parameterTypes.any { it.name.contains("AudioAttributes") }
        } ?: requestClass.constructors.first()
        Log.w(TAG, "Using request ctor: ${requestCtor.parameterTypes.joinToString { it.simpleName }}")

        // Build args based on actual ctor signature.
        val args = mutableListOf<Any?>()
        for (paramType in requestCtor.parameterTypes) {
            when {
                paramType.name.contains("Input") -> args.add(inputText)
                paramType.name.contains("AudioAttributes") -> args.add(audioAttributes)
                paramType.isEnum -> args.add(paramType.enumConstants?.first())
                // QueueMode int: pass 0 (default). Auto-play is controlled by AudioAttributes.
                paramType == Int::class.java || paramType == java.lang.Integer.TYPE -> args.add(0)
                paramType == Long::class.java || paramType == java.lang.Long.TYPE -> args.add(0L)
                paramType == Boolean::class.java || paramType == java.lang.Boolean.TYPE -> args.add(false)
                paramType == Float::class.java || paramType == java.lang.Float.TYPE -> args.add(0f)
                else -> args.add(null)
            }
        }
        Log.w(TAG, "Request ctor args: ${args.map { it?.javaClass?.simpleName ?: "null" }}")
        @Suppress("UNCHECKED_CAST")
        val request = requestCtor.newInstance(*args.toTypedArray()) as com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest

        val pcmBytes = ByteArrayOutputStream()
        var chunkCount = 0
        runBlocking {
            client.synthesize(request).collect { response ->
                when (response) {
                    is com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse.AudioAvailable -> {
                        chunkCount++
                        Log.w(TAG, "AudioAvailable chunk $chunkCount: ${response.audio.size} bytes")
                        pcmBytes.write(response.audio)
                    }
                    is com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse.StatusUpdate -> {
                        Log.w(TAG, "StatusUpdate: ${response.status}")
                    }
                    is com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse.Error -> {
                        Log.e(TAG, "ML Kit TTS error: ${response.errorCode}")
                    }
                    else -> {
                        Log.w(TAG, "Response: ${response.javaClass.simpleName}")
                    }
                }
            }
        }
        Log.w(TAG, "Total: $chunkCount chunks, ${pcmBytes.size()} bytes")

        val rawBytes = pcmBytes.toByteArray()
        if (rawBytes.isEmpty()) return FloatArray(0)

        // ML Kit audio format is undocumented. Empirically determine it:
        // - Text length gives rough expected duration (~150ms per character for speech)
        // - Try interpreting as 16-bit PCM at various sample rates
        val textLen = text.length
        val estimatedDurationMs = textLen * 80L // ~80ms/char for natural speech

        // Log diagnostics to help identify the format.
        val bytes16 = rawBytes.size
        val samples16k = bytes16 / 2
        val samples24k = bytes16 / 2
        val samples32float = bytes16 / 4
        Log.w(TAG, "Format analysis: ${rawBytes.size} bytes for '$text' (${textLen} chars, ~${estimatedDurationMs}ms expected)")
        Log.w(TAG, "  If 16-bit@16kHz: ${samples16k * 1000 / 16000}ms")
        Log.w(TAG, "  If 16-bit@24kHz: ${samples16k * 1000 / 24000}ms")
        Log.w(TAG, "  If 32-bit-float@24kHz: ${samples32float * 1000 / 24000}ms")
        Log.w(TAG, "  If 32-bit-float@16kHz: ${samples32float * 1000 / 16000}ms")

        // Default: assume 16-bit PCM at 24kHz (same as Kitten/sherpa-onnx).
        val sampleCount = rawBytes.size / 2
        val samples = FloatArray(sampleCount)
        for (i in 0 until sampleCount) {
            val lo = rawBytes[i * 2].toInt() and 0xFF
            val hi = rawBytes[i * 2 + 1].toInt()
            val short = (hi shl 8) or lo
            samples[i] = short / 32768f
        }
        return samples
    }

    override fun release() {
        runCatching { client.close() }
    }
}