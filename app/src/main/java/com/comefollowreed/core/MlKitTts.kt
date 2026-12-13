package com.comefollowreed.core

import android.media.AudioAttributes
import android.util.Log
import com.comefollowreed.BuildConfig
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
    /**
     * Resolved voice objects, keyed by voice id, captured once at construction.
     *
     * Looking these up per synthesis meant a `getSupportedVoices` round trip on
     * every single clip just to resolve one name. The list does not change while
     * the client is alive.
     */
    private val voicesById: Map<String, com.google.mlkit.genai.texttospeech.VoiceInfo>,
) : TtsEngine {
    companion object {
        private const val TAG = "MlKitTts"

        /** Guards the one-shot output-format diagnostic in [logFormatSanityCheckOnce]. */
        @Volatile
        private var formatChecked = false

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
            // Resolved once here; synthesizeWithVoice must not repeat this per clip.
            val voices = runBlocking { client.getSupportedVoices(Locale.US) }
            val voice = voices.find { it.name == voiceId } ?: voices.firstOrNull() ?: return null
            val voicesById = voices.associateBy { it.name }

            // Check status.
            val status = runBlocking { client.checkStatus(voice) }
            Log.i(TAG, "checkStatus($voiceId): ${status.status} reason=${status.unavailableReason}")

            when (status.status) {
                com.google.mlkit.genai.common.FeatureStatus.AVAILABLE -> {
                    Log.i(TAG, "ML Kit TTS available with voice: ${voice.name}")
                    MlKitTts(client, voicesById)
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
                        MlKitTts(client, voicesById)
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

    /**
     * Supported voice IDs in picker order. Computed once - the map is fixed for
     * the life of the client, so there is no point re-sorting on every access.
     */
    private val availableVoiceIds: List<String> by lazy {
        val known = VOICE_NAMES.filter { voicesById.containsKey(it) }
        val extra = voicesById.keys.filterNot { VOICE_NAMES.contains(it) }.sorted()
        known + extra
    }

    override val numSpeakers: Int get() = availableVoiceIds.size

    /**
     * Display names for the picker, one per [availableVoiceIds] entry.
     *
     * Falls back to the raw ID for a voice the description table does not know,
     * so a device-reported voice still appears rather than being dropped.
     */
    private val voiceDisplayNames: List<String> by lazy {
        availableVoiceIds.map { VOICE_DESCRIPTIONS[it] ?: it }
    }

    override val sampleRate: Int = 24000
    override val cacheTag: String = "mlkit"

    /**
     * The voices this device actually supports, in a stable order.
     *
     * This is derived from what the SDK reported at construction rather than
     * from [VOICE_NAMES]. The picker used to offer a hardcoded list, and any ID
     * in it that the device does not have fell through to
     * `voicesById.values.firstOrNull()` during synthesis - so every missing
     * voice silently played the same first available one, and the selector
     * appeared to do nothing.
     *
     * Known IDs sort first and keep their canonical order; anything the device
     * reports that is not in the table follows, so a newer voice still shows up.
     */
    override val voiceNames: List<String>
        get() = voiceDisplayNames

    override fun voiceName(sid: Int): String {
        val id = availableVoiceIds.getOrNull(sid) ?: return "Voice $sid"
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
        // Index against the voices this device actually has. Falling back to a
        // different voice here is what made the picker look broken: the UI would
        // show "star13" while star13 was unavailable and the first voice played
        // instead, with nothing on screen to explain it.
        val voiceId = availableVoiceIds.getOrNull(sid) ?: return FloatArray(0)
        return synthesizeWithVoice(text, voiceId)
    }

    override fun synthesizeFast(
        text: String,
        sid: Int,
        speed: Float,
    ): FloatArray = synthesize(text, sid, speed)

    private fun synthesizeWithVoice(text: String, voiceId: String): FloatArray {
        // Voices were resolved once in create(); no round trip per clip.
        //
        // No fallback to a different voice: callers resolve voiceId against
        // availableVoiceIds, so a miss here means the list and the map disagree,
        // which is a bug worth seeing rather than papering over by substituting
        // another voice.
        val voice = voicesById[voiceId] ?: run {
            Log.w(TAG, "No voice registered for '$voiceId'; have ${voicesById.keys}")
            return FloatArray(0)
        }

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
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Input.Text constructors:")
            for (c in inputClass.constructors) {
                Log.d(TAG, "  ${c.parameterTypes.joinToString { it.simpleName }}")
            }
        }
        val inputCtor = inputClass.constructors.firstOrNull { c ->
            c.parameterTypes.size == 2 &&
            c.parameterTypes[0] == String::class.java
        } ?: inputClass.constructors.first()
        val inputText = inputCtor.newInstance(text, voice)

        val requestClass = Class.forName("com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest")
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "SpeechSynthesizerRequest constructors:")
            for (c in requestClass.constructors) {
                Log.d(TAG, "  ${c.parameterTypes.joinToString { it.simpleName }}")
            }
        }
        // Runtime DEX has a 3-param ctor: (Input, AudioAttributes, QueueMode).
        // Find it by looking for the ctor with AudioAttributes as param 2.
        val requestCtor = requestClass.constructors.firstOrNull { c ->
            c.parameterTypes.any { it.name.contains("AudioAttributes") }
        } ?: requestClass.constructors.first()
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Using request ctor: ${requestCtor.parameterTypes.joinToString { it.simpleName }}")
        }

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
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Request ctor args: ${args.map { it?.javaClass?.simpleName ?: "null" }}")
        }
        @Suppress("UNCHECKED_CAST")
        val request = requestCtor.newInstance(*args.toTypedArray()) as com.google.mlkit.genai.texttospeech.SpeechSynthesizerRequest

        val pcmBytes = ByteArrayOutputStream()
        var chunkCount = 0
        runBlocking {
            client.synthesize(request).collect { response ->
                when (response) {
                    is com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse.AudioAvailable -> {
                        chunkCount++
                        if (BuildConfig.DEBUG) {
                            Log.d(TAG, "AudioAvailable chunk $chunkCount: ${response.audio.size} bytes")
                        }
                        pcmBytes.write(response.audio)
                    }
                    is com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse.StatusUpdate -> {
                        if (BuildConfig.DEBUG) Log.d(TAG, "StatusUpdate: ${response.status}")
                    }
                    is com.google.mlkit.genai.texttospeech.SpeechSynthesizerResponse.Error -> {
                        Log.e(TAG, "ML Kit TTS error: ${response.errorCode}")
                    }
                    else -> {
                        if (BuildConfig.DEBUG) Log.d(TAG, "Response: ${response.javaClass.simpleName}")
                    }
                }
            }
        }
        if (BuildConfig.DEBUG) Log.d(TAG, "Total: $chunkCount chunks, ${pcmBytes.size()} bytes")

        val rawBytes = pcmBytes.toByteArray()
        if (rawBytes.isEmpty()) return FloatArray(0)

        // 16-bit PCM at sampleRate is an ASSUMPTION, not a documented guarantee -
        // the ML Kit GenAI TTS alpha does not publish its output format. Log a
        // duration sanity check once per process so a wrong assumption is visible
        // in logcat rather than showing up as chipmunked or slow audio.
        logFormatSanityCheckOnce(rawBytes.size, text)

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

    /**
     * One-shot diagnostic for the assumed output format.
     *
     * Natural speech runs roughly 12-18 characters per second, so a clip's byte
     * count implies a plausible duration only within a wide band. If the implied
     * duration at [sampleRate] is wildly outside that band, the 16-bit assumption
     * is wrong (32-bit float would read twice as long, 8-bit four times).
     *
     * Logged once per process: this is a build-time verification aid, not
     * something to spam on every clip.
     */
    private fun logFormatSanityCheckOnce(byteCount: Int, text: String) {
        if (!BuildConfig.DEBUG) return
        if (!formatChecked) {
            formatChecked = true
            val impliedMs = (byteCount / 2) * 1000L / sampleRate
            val chars = text.length
            Log.w(
                TAG,
                "ASSUMING 16-bit PCM @ ${sampleRate}Hz: $byteCount bytes -> ${impliedMs}ms " +
                    "for $chars chars (~${(chars * 1000L) / 15}ms expected at 15 chars/sec). " +
                    "If playback sounds chipmunked or drawn out, this assumption is wrong.",
            )
        }
    }

}