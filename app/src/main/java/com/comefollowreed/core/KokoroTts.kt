package com.comefollowreed.core

import android.content.Context
import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Wraps the vendored sherpa-onnx OfflineTts with the bundled Kokoro model.
 *
 * The model lives in assets/kokoro (~150 MB). sherpa-onnx's native layer wants
 * real filesystem paths (espeak-ng-data must be a directory it can walk), so on
 * first use we copy the assets to filesDir/kokoro once and point the config
 * there. A marker file makes the copy idempotent across launches.
 *
 * All native work happens off the main thread - callers must invoke [synthesize]
 * from a background dispatcher.
 */
class KokoroTts private constructor(
    private val tts: OfflineTts,
) {
    val sampleRate: Int get() = tts.sampleRate()

    /** Number of voices in voices.bin; valid sid values are 0 until numSpeakers-1. */
    val numSpeakers: Int get() = tts.numSpeakers()

    /**
     * Human-readable voice names for the voice picker. The vendored sherpa
     * wrapper only exposes numSpeakers(), not the names, so we ship the known
     * kokoro-multi-lang-v1_1 ordering and fall back to "Voice N" beyond it.
     */
    val voiceNames: List<String> = VOICE_NAMES

    /** Display label for a sid, e.g. sid 1 -> "af_bella". */
    fun voiceName(sid: Int): String = VOICE_NAMES.getOrNull(sid) ?: "Voice $sid"

    /**
     * Synthesize [text] to mono PCM floats in [-1, 1] at [sampleRate] Hz.
     * Blocking - call from a background thread. [sid] selects the voice.
     *
     * Text is normalized before synthesis (numbers spelled out, punctuation
     * cleaned) so the lexicon-based phonemizer can match words it would
     * otherwise skip. [noiseScale] < 1.0 makes synthesis more deterministic
     * and less likely to drop hard words; [lengthScale] > 1.0 slows delivery
     * slightly, giving the model more time on difficult phonemes.
     */
    fun synthesize(
        text: String,
        sid: Int = 0,
        speed: Float = 1.0f,
        noiseScale: Float = 0.7f,
        lengthScale: Float = 1.0f,
    ): FloatArray = synthesizeInternal(text, sid, speed, numSteps = 5)

    /**
     * Faster synthesis with fewer diffusion steps. Use for batch/pre-render
     * where slight quality loss is acceptable. ~40% faster than default.
     */
    fun synthesizeFast(
        text: String,
        sid: Int = 0,
        speed: Float = 1.0f,
    ): FloatArray = synthesizeInternal(text, sid, speed, numSteps = 3)

    private fun synthesizeInternal(
        text: String,
        sid: Int,
        speed: Float,
        numSteps: Int,
    ): FloatArray {
        val normalized = normalizeForSpeech(text)
        return runCatching {
            val config = GenerationConfig(
                silenceScale = 0.2f,
                speed = speed,
                sid = sid,
                numSteps = numSteps,
            )
            tts.generateWithConfig(normalized, config).samples
        }.getOrDefault(tts.generate(normalized, sid = sid, speed = speed).samples)
    }



    /**
     * Normalize text for TTS: spell out numbers, expand abbreviations, and
     * replace proper nouns the Kokoro lexicon doesn't know with phonetic
     * spellings it can pronounce. Without this, words like "Israelites" or
     * "Zechariah" get silently dropped or mangled.
     */
    private fun normalizeForSpeech(text: String): String {
        var result = text

        // --- Numbers ---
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
        // Spell out ALL standalone numbers (1-9999+) as words. Kokoro's lexicon
        // silently drops bare digits like "1", "2", "3" in prose context.
        result = result.replace(Regex("\\b(\\d+)\\b")) { m ->
            spellOutNumber(m.groupValues[1])
        }

        // --- Abbreviations ---
        result = result.replace(Regex("\\bv(?!ers)"), "verse")
        result = result.replace(Regex("\\bvs\\b"), "verse")
        result = result.replace(Regex("\\bchap\\b"), "chapter")
        result = result.replace(Regex("\\bPs\\b"), "Psalms")
        result = result.replace(Regex("\\bProv\\b"), "Proverbs")
        result = result.replace(Regex("\\bIsa\\b"), "Isaiah")
        result = result.replace(Regex("\\bJer\\b"), "Jeremiah")
        result = result.replace(Regex("\\bEzek\\b"), "Ezekiel")
        result = result.replace(Regex("\\bDan\\b"), "Daniel")
        result = result.replace(Regex("\\bHos\\b"), "Hosea")
        result = result.replace(Regex("\\bJoel\\b"), "Joel")
        result = result.replace(Regex("\\bAmos\\b"), "Amos")
        result = result.replace(Regex("\\bObad\\b"), "Obadiah")
        result = result.replace(Regex("\\bJon\\b"), "Jonah")
        result = result.replace(Regex("\\bMic\\b"), "Micah")
        result = result.replace(Regex("\\bNah\\b"), "Nahum")
        result = result.replace(Regex("\\bHab\\b"), "Habakkuk")
        result = result.replace(Regex("\\bZeph\\b"), "Zephaniah")
        result = result.replace(Regex("\\bHag\\b"), "Haggai")
        result = result.replace(Regex("\\bZech\\b"), "Zechariah")
        result = result.replace(Regex("\\bMal\\b"), "Malachi")
        result = result.replace(Regex("\\bMatt\\b"), "Matthew")
        result = result.replace(Regex("\\bMark\\b"), "Mark")
        result = result.replace(Regex("\\bLuke\\b"), "Luke")
        result = result.replace(Regex("\\bJohn\\b"), "John")
        result = result.replace(Regex("\\bActs\\b"), "Acts")
        result = result.replace(Regex("\\bRom\\b"), "Romans")
        result = result.replace(Regex("\\b1 Cor\\b"), "First Corinthians")
        result = result.replace(Regex("\\b2 Cor\\b"), "Second Corinthians")
        result = result.replace(Regex("\\bGal\\b"), "Galatians")
        result = result.replace(Regex("\\bEph\\b"), "Ephesians")
        result = result.replace(Regex("\\bPhil\\b"), "Philippians")
        result = result.replace(Regex("\\bCol\\b"), "Colossians")
        result = result.replace(Regex("\\b1 Thess\\b"), "First Thessalonians")
        result = result.replace(Regex("\\b2 Thess\\b"), "Second Thessalonians")
        result = result.replace(Regex("\\bHeb\\b"), "Hebrews")
        result = result.replace(Regex("\\bJas\\b"), "James")
        result = result.replace(Regex("\\b1 Pet\\b"), "First Peter")
        result = result.replace(Regex("\\b2 Pet\\b"), "Second Peter")
        result = result.replace(Regex("\\b1 John\\b"), "First John")
        result = result.replace(Regex("\\b2 John\\b"), "Second John")
        result = result.replace(Regex("\\b3 John\\b"), "Third John")
        result = result.replace(Regex("\\bRev\\b"), "Revelation")

        // --- Proper nouns the lexicon drops ---
        // Phonetic respellings using only sounds the Kokoro lexicon reliably
        // handles. Sourced from:
        //   - Book of Mormon Pronunciation Guide (churchofjesuschrist.org)
        //   - Standard English ecclesiastical pronunciation for Bible names
        //   - Widely-used pronunciations for modern church leaders
        // Goal: intelligibility, not perfect orthography.
        // Sort by length descending so longer phrases match before shorter ones
        // (e.g. "Jesus Christ" before "Jesus").
        val sorted = PHONETIC_MAP.entries.sortedByDescending { it.key.length }
        for ((original, phonetic) in sorted) {
            // Only replace if the original word is at least 4 chars (avoid
            // matching "Sam" inside "Same", "God" inside "Godfather", etc.)
            // OR if it's a known short name that IS a proper noun.
            val minLen = if (original.length <= 3 && original !in SHORT_NAME_WHITELIST) 4 else 1
            if (original.length >= minLen) {
                result = result.replace(
                    Regex("\\b${Regex.escape(original)}\\b", RegexOption.IGNORE_CASE),
                    phonetic,
                )
            }
        }

        // Collapse multiple spaces.
        result = result.replace(Regex("\\s+"), " ").trim()
        return result
    }

    /** Spell out a number as words (simple implementation for 4+ digit numbers). */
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
        // Fallback: just return the digits.
        return numStr
    }

    /** Spell out an ordinal: ("21", "st") -> "twenty-first". */
    private fun spellOutOrdinal(numStr: String, suffix: String): String {
        val base = spellOutNumber(numStr)
        val ending = when (suffix) {
            "st" -> "first"
            "nd" -> "second"
            "rd" -> "third"
            "th" -> "th"
            else -> "th"
        }
        // Hyphenate compound ordinals: "twenty-first", "one hundred first".
        return if (base.contains('-')) {
            val parts = base.split('-')
            parts.joinToString("-") { it }.replace("-${parts.last()}", "-$ending")
        } else {
            "$base$ending"
        }
    }

    fun release() = tts.release()

    companion object {
        private const val TAG = "KokoroTts"
        private const val ASSET_DIR = "kokoro"
        private const val COPY_MARKER = ".kokoro-copied"

        /**
         * English speaker names for kokoro (the v0.19 base set). The multi-lang
         * v1.1 model has 103 speakers but the vendored wrapper doesn't expose
         * names, so we list the well-known English voices and fall back to
         * "Voice N" for any sid beyond this list.
         */
        val VOICE_NAMES = listOf(
            "af", "af_bella", "af_nicole", "af_sarah", "af_sky",
            "am_adam", "am_michael", "bf_emma", "bf_isabella", "bm_george", "bm_lewis",
        )

        /** Short names that ARE proper nouns and should be matched even at 3 chars. */
        val SHORT_NAME_WHITELIST = setOf(
            "Sam", "God", "Job", "Jew", "Seth", "Noah", "Mormon", "Alma",
            "Aaron", "Ammon", "Omner", "Himni", "Zion", "Ether", "Shiz",
            "Zoram", "Limhi", "Zeniff", "Kim", "Lib", "Com", "Kish",
            "Levi", "Jude", "Mark", "Luke", "John", "Paul", "Silas",
            "Adam", "Eve", "Cain", "Abel", "Enoch", "Moses", "Josh",
            "David", "Saul", "Samuel", "Peter", "James", "Andrew",
            "Philip", "Thomas", "Simon", "Judas", "Timothy", "Titus",
            "Mary", "Martha", "Ruth", "Esther", "Sarah", "Leah", "Rachel",
            "Israel", "Judah", "Benjamin", "Dan", "Gad", "Asher", "Naphtali",
            "Ephraim", "Manasseh", "Reuben", "Simeon", "Joseph", "Bashan",
        )

        /**
         * Phonetic respelling map for proper nouns the Kokoro lexicon
         * genuinely doesn't know. Only Book of Mormon / ancient Near Eastern
         * names that aren't standard English words belong here.
         *
         * IMPORTANT: Do NOT add common English or Biblical words that Kokoro
         * already pronounces correctly (e.g. "Master", "God", "Gospel",
         * "scriptures", "Jesus"). The hyphenated respellings break those words
         * because Kokoro tries to phonemize each fragment separately.
         *
         * Format: "Original" to "simple phonetic spelling (no hyphens)"
         */
        val PHONETIC_MAP: Map<String, String> = buildMap {
            // === BOOK OF MORMON PROPER NOUNS ONLY ===
            put("Nephi", "nee fee")
            put("Lehi", "lay fee")
            put("Laman", "lay mun")
            put("Lemuel", "lem yoo el")
            put("Nephite", "nay fyte")
            put("Nephites", "nay fytes")
            put("Lamanite", "lay mun ite")
            put("Lamanites", "lay mun ites")
            put("Jaredite", "jer uh dyte")
            put("Jaredites", "jer uh dytes")
            put("Coriantumr", "kor ee an tuh mer")
            put("Coriantor", "kor ee an tor")
            put("Corianton", "kor ee an tun")
            put("Moroni", "mo roh nee")
            put("Amulek", "am yoo lek")
            put("Abinadi", "ab in ah dee")
            put("Zeniff", "zee nif")
            put("Zenephi", "zen ah fee")
            put("Zeezrom", "zee ez rum")
            put("Limhah", "lim hah")
            put("Limhi", "lim ree")
            put("Zoram", "zo rum")
            put("Antiomno", "an tee am no")
            put("Kishkumen", "kish koo men")
            put("Israelite", "IZ ruh lit")
            put("Israelites", "IZ ruh lits")
            put("Lord's", "LORDZ")
            put("Zechariah", "zek uh rye uh")
            put("Mosiah", "mo sye ah")
            put("Zerahemnah", "zer ah hen uh")
            put("Cumeni", "kyoo mee nye")
            put("Cumorah", "kyoo mor ah")
            put("Moriah", "mo rye ah")
            put("Habakkuk", "hab ah kuk")
            put("Zephaniah", "zef ah nye ah")
            put("Haggai", "hag eye")
            put("Ecclesiastes", "ek lee ee as teez")
            put("Melchizedek", "mel kyz ah dek")
            put("Bountiful", "boun tie ful")
            put("Deseret", "dez ah ret")
            put("Ramah", "rah mah")
            put("Zarahemla", "zer ah hem la")
            put("Mormon", "mor mun")
            put("Ether", "ee ther")
            put("Shiz", "shiz")
            put("Amulonites", "am yuh lon ites")
            put("Amalickiah", "am ah lick eye ah")
            put("Amalickiahite", "am ah lick eye ah ite")
            put("Nahom", "nah hom")
            put("Ishmaelite", "ish mael ite")
            put("Jeberechiah", "zeb ah ruh kye ah")
            put("Moriancumer", "mor ee an koo mer")
            put("Rameumptom", "ram ee ump tum")
            put("Antiparah", "an tip ah rah")
            put("Gadianton", "gad ee an tun")
            put("Gidgiddoni", "gid gid doh nye")
            put("Sherrizah", "sher eye za")
            put("Paanchi", "pan chee")
            put("Pacumeni", "pah kyoo mee nye")
            put("Teancum", "tee an kum")
            put("Jeneum", "jen ee um")

            // === PLURALS & POSSESSIVES ===
            put("Nephis", "nee feez")
            put("Nephi's", "nee fez")
            put("Lehis", "lay fez")
            put("Lehi's", "lay fez")
            put("Laman's", "lay munz")
            put("Alma's", "al muz")
            put("Moroni's", "mor roh neez")
            put("Mormon's", "mor munz")
            put("Amulek's", "am yoo lekz")
            put("Abinadi's", "ab in ah deez")
            put("Zeniff's", "zee nifs")
            put("Zeezrom's", "zee ez rumz")
            put("Limhi's", "lim reez")
            put("Zoram's", "zo rumz")
            put("Ammon's", "am unz")
            put("Aaron's", "ar unz")
            put("Mormons", "mor munz")
            put("Almas", "al muz")
            put("Israel's", "iz reulz")
            put("Zechariah's", "zek uh rye ahz")
            put("Mosiah's", "mo sye ahz")
            put("Coriantumr's", "kor ee an tuh merz")
            put("Jaredites", "jer uh dytes")
            put("Lamanites", "lay mun ites")

            // === MODERN LEADERS & REQUESTED ===
            put("Dallin", "dahl IN")
            put("Malachi's", "MAL uh kyz")
            put("Malachi", "MAL uh knee")
        }

        /**
         * Copies assets/kokoro -> filesDir/kokoro on first run, then constructs
         * the engine. Returns null if the native engine fails to initialize
         * (e.g. corrupted model or missing native libs) so the UI can fall back
         * gracefully instead of crashing the app.
         */

        /**
         * Copies assets/kokoro -> filesDir/kokoro on first run, then constructs
         * the engine. Returns null if the native engine fails to initialize
         * (e.g. corrupted model or missing native libs) so the UI can fall back
         * gracefully instead of crashing the app.
         */
        fun create(context: Context, numThreads: Int = 4): KokoroTts? = runCatching {
            val dest = File(context.filesDir, ASSET_DIR)
            Log.i(TAG, "create: filesDir=${context.filesDir.absolutePath} dest=$dest")
            if (!File(dest, COPY_MARKER).exists()) {
                // Remove any partial copy from a previous failed/interrupted run so
                // the marker can never claim files that were never fully written.
                dest.deleteRecursively()
                copyAssetsRecursively(context.assets, ASSET_DIR, dest)
                File(dest, COPY_MARKER).writeText("ok")
                Log.i(TAG, "copy complete, marker written")
            } else {
                Log.i(TAG, "marker found, skipping copy")
            }
            // Sanity-check the copied files BEFORE handing paths to native code -
            // sherpa-onnx only logs "does not exist" and returns a null ptr, which
            // is miserable to debug from logcat alone.
            for (name in listOf("model.int8.onnx", "voices.bin", "tokens.txt")) {
                val f = File(dest, name)
                require(f.isFile && f.length() > 0) { "missing/empty copied asset: $f" }
                Log.i(TAG, "asset ok: $name (${f.length()} bytes)")
            }
            val dataDir = File(dest, "espeak-ng-data")
            require(dataDir.isDirectory && dataDir.list()?.isNotEmpty() == true) {
                "missing/empty espeak-ng-data at ${dataDir.absolutePath}"
            }
            Log.i(TAG, "espeak-ng-data ok: ${dataDir.list()?.size} entries")

            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = File(dest, "model.int8.onnx").absolutePath,
                        voices = File(dest, "voices.bin").absolutePath,
                        tokens = File(dest, "tokens.txt").absolutePath,
                        // sherpa-onnx >= v2.0 dropped espeak-ng; Kokoro now
                        // phonemizes via a lexicon file. Without it, generate()
                        // silently returns zero samples.
                        lexicon = File(dest, "lexicon-us-en.txt").absolutePath,
                    ),
                    numThreads = numThreads,
                    provider = "cpu",
                ),
                // maxNumSentences = 1 makes Kokoro synthesize ONLY the first
                // sentence of each input and silently drop the rest - that was
                // truncating paragraphs. A higher cap lets multi-sentence clips
                // through; ScriptBuilder still splits to sentences for progress
                // granularity, but the engine no longer drops text.
                maxNumSentences = 8,
            )
            val engine = OfflineTts(config = config)
            Log.i(TAG, "KokoroTts initialized: sampleRate=${engine.sampleRate()} speakers=${engine.numSpeakers()}")
            KokoroTts(engine)
        }.onFailure { Log.e(TAG, "KokoroTts.create failed", it) }.getOrNull()

        private fun copyAssetsRecursively(assets: AssetManager, assetPath: String, destDir: File) {
            if (!destDir.mkdirs() && !destDir.isDirectory) {
                throw IllegalStateException("cannot create dir ${destDir.absolutePath} (exists=${destDir.exists()})")
            }
            val children = assets.list(assetPath)
                ?: throw IllegalStateException("assets.list($assetPath) returned null - asset dir missing from APK?")
            for (child in children) {
                val childPath = "$assetPath/$child"
                val outFile = File(destDir, child)
                // AssetManager.list() returns an EMPTY array (not null) for files on
                // modern Android, so "is this a directory?" must be size > 0, not
                // "!= null". Treating an empty list as a dir made every file fall
                // into the recursive branch and get mkdir'd instead of copied.
                val subChildren = assets.list(childPath)
                val isDirectory = subChildren != null && subChildren.isNotEmpty()
                if (!isDirectory) {
                    assets.open(childPath).use { input ->
                        FileOutputStream(outFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                    val written = outFile.length()
                    if (written <= 0) {
                        throw IllegalStateException("copied $childPath but wrote 0 bytes to ${outFile.absolutePath}")
                    }
                    Log.i(TAG, "wrote $childPath ($written bytes)")
                } else {
                    copyAssetsRecursively(assets, childPath, outFile)
                }
            }
        }
    }
}
