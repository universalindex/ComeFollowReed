package com.comefollowreed.core

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File

/**
 * Wraps the vendored sherpa-onnx OfflineTts with the bundled Kitten Nano model.
 *
 * Kitten TTS is a 15M-parameter StyleTTS 2 model (~24 MB fp16) that runs
 * 2-4x faster than Kokoro on ARM while maintaining good intelligibility.
 * It uses espeak-ng internally for phonemization, so proper nouns and
 * abbreviations are handled natively without a custom phonetic map.
 *
 * All native work happens off the main thread - callers must invoke
 * [synthesize] from a background dispatcher.
 */
class KittenTts private constructor(
    private val tts: OfflineTts,
) : TtsEngine {
    override val sampleRate: Int get() = tts.sampleRate()
    override val cacheTag: String = "kitten"
    override val numSpeakers: Int get() = tts.numSpeakers()

    companion object {
        /** Kitten Nano v0.2 has 8 voices: Bella, Jasper, Luna, Bruno, Rosie, Hugo, Kiki, Leo. */
        val VOICE_NAMES = listOf(
            "Bella", "Jasper", "Luna", "Bruno",
            "Rosie", "Hugo", "Kiki", "Leo",
        )

        private const val TAG = "KittenTts"
        private const val ASSET_DIR = "kitten"
        private const val COPY_MARKER = ".kitten-v02-punct-copied"

        /**
         * Copies assets/kitten -> filesDir/kitten on first run, then constructs
         * the engine. Returns null if the native engine fails to initialize.
         */
        fun create(context: Context, numThreads: Int = 4): KittenTts? = runCatching {
            val dest = File(context.filesDir, ASSET_DIR)
            Log.i(TAG, "create: filesDir=${context.filesDir.absolutePath} dest=${dest.absolutePath}")

            val requiredAssets = listOf("model.fp16.onnx", "voices.bin", "tokens.txt", "lexicon-en-us.txt")

            // The marker records "a complete, verified copy exists" - so it must be
            // written only after the assets are confirmed present. Writing it before
            // the sanity check meant a copy interrupted by low storage left a marker
            // claiming success, and every later launch skipped the copy and failed
            // the check forever, recoverable only by clearing app data.
            if (File(dest, COPY_MARKER).exists() && requiredAssets.all { isPresentAndNonEmpty(File(dest, it)) }) {
                Log.i(TAG, "marker found and assets verified, skipping copy")
            } else {
                dest.deleteRecursively()
                copyAssetsRecursively(context.assets, ASSET_DIR, dest)

                // Verify before claiming success; a failed copy must not be marked.
                for (name in requiredAssets) {
                    val f = File(dest, name)
                    require(isPresentAndNonEmpty(f)) { "missing/empty copied asset: $f" }
                    Log.i(TAG, "asset ok: $name (${f.length()} bytes)")
                }
                File(dest, COPY_MARKER).writeText("ok")
                Log.i(TAG, "copy complete and verified, marker written")
            }

            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    kitten = OfflineTtsKittenModelConfig(
                        model = File(dest, "model.fp16.onnx").absolutePath,
                        voices = File(dest, "voices.bin").absolutePath,
                        tokens = File(dest, "tokens.txt").absolutePath,
                        lexicon = File(dest, "lexicon-en-us.txt").absolutePath,
                    ),
                    numThreads = numThreads,
                    provider = "cpu",
                ),
                maxNumSentences = 8,
            )

            val engine = OfflineTts(config = config)
            Log.i(TAG, "KittenTts initialized: sampleRate=${engine.sampleRate()} speakers=${engine.numSpeakers()}")
            KittenTts(engine)
        }.onFailure { Log.e(TAG, "KittenTts.create failed", it) }.getOrNull()

        private fun isPresentAndNonEmpty(f: File): Boolean = f.isFile && f.length() > 0

        private fun copyAssetsRecursively(assetManager: android.content.res.AssetManager, assetPath: String, destDir: File) {
            destDir.mkdirs()
            val files = assetManager.list(assetPath) ?: return
            for (name in files) {
                val fullPath = if (assetPath == ".") name else "$assetPath/$name"
                val outFile = File(destDir, name)
                val children = assetManager.list(fullPath)
                // assetManager.list() returns empty array [] for files on some
                // Android versions, not null. Check for null OR empty.
                if (children != null && children.isNotEmpty()) {
                    copyAssetsRecursively(assetManager, fullPath, outFile)
                } else {
                    assetManager.open(fullPath).use { input ->
                        outFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
        }
    }

    override val voiceNames: List<String> get() = VOICE_NAMES

    override fun voiceName(sid: Int): String = VOICE_NAMES.getOrNull(sid) ?: "Voice $sid"

    /**
     * Synthesize [text] to mono PCM floats in [-1, 1] at [sampleRate] Hz.
     * Blocking - call from a background thread.
     */
    override fun synthesize(
        text: String,
        sid: Int,
        speed: Float,
    ): FloatArray = synthesizeInternal(text, sid, speed)

    /**
     * Faster synthesis (same as synthesize for Kitten since it's already
     * single-pass non-autoregressive). Kept for API compatibility.
     */
    override fun synthesizeFast(
        text: String,
        sid: Int,
        speed: Float,
    ): FloatArray = synthesizeInternal(text, sid, speed)

    private fun synthesizeInternal(
        text: String,
        sid: Int,
        speed: Float,
    ): FloatArray {
        // Kitten uses espeak-ng internally, so we only need light normalization:
        // spell out verse references and numbers that espeak-ng might mishandle.
        val normalized = normalizeForSpeech(text)
        return runCatching {
            val config = GenerationConfig(
                silenceScale = 0.2f,
                speed = speed,
                sid = sid,
            )
            tts.generateWithConfig(normalized, config).samples
        }.getOrDefault(tts.generate(normalized, sid = sid, speed = speed).samples)
    }

    /**
     * Light text normalization for Kitten TTS.
     *
     * Unlike Kokoro, Kitten uses espeak-ng for phonemization which handles
     * proper nouns and abbreviations natively. We only need to handle:
     *  - Scripture verse references ("7:11-14" → "7, verses 11 through 14")
     *  - Ordinals ("21st" → "twenty-first")
     *  - Bare numbers in prose context
     */
    private fun normalizeForSpeech(text: String): String {
        var result = text

        // Spell out verse ranges: "7:11-14" -> "7, verses 11 through 14"
        result = result.replace(Regex("(\\d+):(\\d+)-(\\d+)")) { m ->
            "${m.groupValues[1]}, verses ${m.groupValues[2]} through ${m.groupValues[3]}"
        }
        // Spell out single verse: "7:11" -> "7, verse 11"
        result = result.replace(Regex("(\\d+):(\\d+)")) { m ->
            "${m.groupValues[1]}, verse ${m.groupValues[2]}"
        }
        // Spell out ordinals: "1st" -> "first", "21st" -> "twenty-first".
        result = result.replace(Regex("\\b(\\d+)(st|nd|rd|th)\\b", RegexOption.IGNORE_CASE)) { m ->
            spellOutOrdinal(m.groupValues[1], m.groupValues[2].lowercase())
        }
        // Spell out ALL standalone numbers as words.
        result = result.replace(Regex("\\b(\\d+)\\b")) { m ->
            spellOutNumber(m.groupValues[1])
        }

        // --- Punctuation cleanup for Kitten's lexicon-based tokenizer ---
        // Kitten's tokenizer splits on whitespace only, so smart quotes,
        // en-dashes, and special characters get glued to words and cause OOV.
        // Replace them with spaces or standard ASCII equivalents.

        // Smart/curly quotes → space (they're never part of a word)
        result = result.replace(Regex("[\u201C\u201D\u2018\u2019\u00AB\u00BB]"), " ")
        // En-dash and em-dash → space (word boundaries)
        result = result.replace(Regex("[\u2013\u2014\u2012]"), " ")
        // Ellipsis → comma (pause marker)
        result = result.replace("\u2026", ",")
        // Pilcrow, section marks, zero-width, BOM → space
        result = result.replace(Regex("[\u00B6\u00A7\u200B\uFEFF]"), " ")
        // Parentheses, brackets, braces → space
        result = result.replace(Regex("[()\\[\\]{}]"), " ")
        // Non-breaking space → regular space
        result = result.replace("\u00A0", " ")
        // Any remaining non-ASCII characters (except basic latin + newline) → space
        result = result.replace(Regex("[^\\x20-\\x7E\\n]"), " ")

        // Collapse multiple spaces.
        result = result.replace(Regex(" +"), " ").trim()
        return result
    }

    private fun spellOutNumber(numStr: String): String {
        val ones = arrayOf("", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
            "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen",
            "eighteen", "nineteen")
        val tens = arrayOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")

        val num = numStr.toLongOrNull() ?: return numStr
        if (num < 0) return "negative " + spellOutNumber((-num).toString())
        if (num < 20) return ones[num.toInt()]
        if (num < 100) {
            val t = tens[(num / 10).toInt()]
            val o = ones[(num % 10).toInt()]
            return if (o.isEmpty()) t else "$t-$o"
        }
        if (num < 1000) {
            val h = ones[(num / 100).toInt()] + " hundred"
            val remainder = (num % 100).toInt()
            return if (remainder == 0) h else "$h " + spellOutNumber(remainder.toString())
        }
        if (num < 10000) {
            val th = ones[(num / 1000).toInt()] + " thousand"
            val remainder = (num % 1000).toInt()
            return if (remainder == 0) th else "$th " + spellOutNumber(remainder.toString())
        }
        return numStr
    }

    private fun spellOutOrdinal(numStr: String, suffix: String): String {
        val base = spellOutNumber(numStr)
        val ending = when (suffix) {
            "st" -> "first"
            "nd" -> "second"
            "rd" -> "third"
            "th" -> "th"
            else -> "th"
        }
        return if (base.contains('-')) {
            val parts = base.split('-')
            parts.joinToString("-") { it }.replace("-${parts.last()}", "-$ending")
        } else {
            "$base$ending"
        }
    }

    override fun release() = tts.release()
}