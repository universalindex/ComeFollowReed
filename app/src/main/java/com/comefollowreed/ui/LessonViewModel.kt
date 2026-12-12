package com.comefollowreed.ui

import android.app.Application
import android.util.Log
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.comefollowreed.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Orchestrates the full pipeline: fetch lesson -> extract -> build script ->
 * synthesize -> play. Owns the [PlaybackController] and [AudioStore].
 *
 * All heavy work (network, TTS, disk) runs on [Dispatchers.IO]; the UI only
 * observes StateFlows.
 */
class LessonViewModel(app: Application) : AndroidViewModel(app) {

    enum class Phase { IDLE, FETCHING, EXTRACTING, BUILDING, SYNTHESIZING, READY, PLAYING, ERROR }

    private val _phase = MutableStateFlow(Phase.IDLE)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _clips = MutableStateFlow<List<ScriptBuilder.Clip>>(emptyList())
    val clips: StateFlow<List<ScriptBuilder.Clip>> = _clips.asStateFlow()

    private val _weekId = MutableStateFlow("")
    val weekId: StateFlow<String> = _weekId.asStateFlow()

    private val _lessonTitle = MutableStateFlow("")
    val lessonTitle: StateFlow<String> = _lessonTitle.asStateFlow()

    // Playback state is exposed directly from the ViewModel so the UI never
    // touches the lateinit controller before it exists. These mirror the
    // controller's StateFlows once play() creates it; before that they hold
    // safe defaults (IDLE / 0 / empty).
    private val _playbackState = MutableStateFlow(PlaybackController.State.IDLE)
    val playbackState: StateFlow<PlaybackController.State> = _playbackState.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _totalClips = MutableStateFlow(0)
    val totalClips: StateFlow<Int> = _totalClips.asStateFlow()

    private val _currentClipText = MutableStateFlow("")
    val currentClipText: StateFlow<String> = _currentClipText.asStateFlow()

    /** Citation display name for the current clip (e.g. "Isaiah 7:11-14"), or null for prose. */
    private val _currentCitation = MutableStateFlow<String?>(null)
    val currentCitation: StateFlow<String?> = _currentCitation.asStateFlow()

    private var playbackController: PlaybackController? = null

    private var tts: TtsEngine? = null
    private var kittenTts: KittenTts? = null  // Keep reference for release()
    private var audioStore: AudioStore? = null

    /** Which TTS engine is currently active (for UI display). */
    private val _engineName = MutableStateFlow("Not initialized")
    val engineName: StateFlow<String> = _engineName.asStateFlow()

    private val context: Context get() = getApplication()

    /** Resume position loaded from prefs on init. */
    private val prefs = context.getSharedPreferences("cfm_prefs", Context.MODE_PRIVATE)

    // Selected voice (sid). Persisted so the user's choice survives restarts.
    private val _voiceSid = MutableStateFlow(prefs.getInt("voice_sid", 0))
    val voiceSid: StateFlow<Int> = _voiceSid.asStateFlow()

    // Available voices, populated once the TTS engine is created.
    private val _voices = MutableStateFlow<List<String>>(emptyList())
    val voices: StateFlow<List<String>> = _voices.asStateFlow()

    init {
        // TTS engine is created lazily on first prepare() call.
    }

    /** Change the synthesis voice. Audio is voice-keyed so no cache clear needed. */
    fun setVoice(sid: Int) {
        if (sid == _voiceSid.value) return
        _voiceSid.value = sid
        prefs.edit().putInt("voice_sid", sid).apply()
        // Stop any current playback and recreate controller with new voice.
        playbackController?.stop()
        playbackController = null
        // Reset playback state.
        _totalClips.value = 0
        _currentIndex.value = 0
        _currentClipText.value = ""
        _currentCitation.value = null
        _playbackState.value = PlaybackController.State.IDLE
        // Re-prepare so clips are available with the new voice.
        prepare(_currentDate.value)
    }

    /** Load the available voice names from the TTS engine (call after prepare). */
    fun loadVoices() {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = tts ?: createTtsEngine() ?: return@launch
            _voices.value = engine.voiceNames
        }
    }

    /**
     * Create the best available TTS engine.
     * Tries ML Kit GenAI first (higher quality, on-device Gemini Nano),
     * falls back to Kitten TTS if unavailable.
     */
    private fun createTtsEngine(): TtsEngine? {
        // Try ML Kit GenAI TTS first.
        try {
            val mlKit = MlKitTts.create(context)
            if (mlKit != null) {
                Log.i("LessonViewModel", "Using ML Kit GenAI TTS")
                _engineName.value = "ML Kit GenAI"
                tts = mlKit
                return mlKit
            }
            Log.w("LessonViewModel", "ML Kit TTS not available on this device")
        } catch (e: Exception) {
            Log.w("LessonViewModel", "ML Kit TTS init failed: ${e.message}")
        }

        // Fall back to Kitten.
        val kitten = KittenTts.create(context)
        if (kitten != null) {
            Log.i("LessonViewModel", "Using Kitten TTS (fallback)")
            _engineName.value = "Kitten TTS"
            tts = kitten
            kittenTts = kitten
            return kitten
        }

        _engineName.value = "No engine"
        Log.e("LessonViewModel", "No TTS engine available")
        return null
    }

    /** Currently displayed week's date (null = today). Used for prev/next navigation. */
    private val _currentDate = MutableStateFlow<java.time.LocalDate?>(null)
    val currentDate: StateFlow<java.time.LocalDate?> = _currentDate.asStateFlow()

    /** Navigate to the previous week's lesson. */
    fun previousWeek() {
        val current = _currentDate.value ?: java.time.LocalDate.now()
        val newDate = current.minusWeeks(1)
        _currentDate.value = newDate
        resetForNewWeek()
        prepare(newDate)
    }

    /** Navigate to the next week's lesson. */
    fun nextWeek() {
        val current = _currentDate.value ?: java.time.LocalDate.now()
        val newDate = current.plusWeeks(1)
        _currentDate.value = newDate
        resetForNewWeek()
        prepare(newDate)
    }

    /**
     * Called when the WebView's URL changes (user navigated via the website's
     * own buttons). If the URL corresponds to a different week, reload the
     * lesson for that week.
     */
    fun onLessonUrlChanged(newDate: java.time.LocalDate) {
        if (newDate == _currentDate.value) return
        _currentDate.value = newDate
        resetForNewWeek()
        prepare(newDate)
    }

    /** Clear all playback/script state when switching weeks. */
    private fun resetForNewWeek() {
        playbackController?.stop()
        playbackController = null
        // Stop the old playback service to prevent notification jitter.
        com.comefollowreed.service.PlaybackService.listener = null
        sendPlaybackServiceAction(com.comefollowreed.service.PlaybackService.ACTION_STOP)
        _clips.value = emptyList()
        _lessonTitle.value = ""
        _totalClips.value = 0
        _currentIndex.value = 0
        _currentClipText.value = ""
        _playbackState.value = PlaybackController.State.IDLE
        _error.value = null
        // Clear the saved resume position so the new week starts at clip 0.
        prefs.edit()
            .remove(PlaybackController.PREF_RESUME_INDEX)
            .remove(PlaybackController.PREF_RESUME_WEEK)
            .apply()
    }

    /**
     * Full pipeline for the current week (or [date] if provided).
     * Fetches the lesson page, extracts sections, expands citations, builds clips.
     * Does NOT synthesize audio yet - that happens on first play.
     */
    fun prepare(date: java.time.LocalDate? = null) {
        _phase.value = Phase.FETCHING
        _error.value = null

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val weekKey = ComeFollowMeSchedule.weekKeyFor(date ?: java.time.LocalDate.now())
                _weekId.value = weekKey.id
                val url = ComeFollowMeSchedule.urlFor(date ?: java.time.LocalDate.now())

                // 1. Fetch lesson HTML (with disk cache).
                val cache = ChapterCache(File(context.filesDir, "lessons"))
                val lessonHtml = cache.get(weekKey.id, 0) ?: run {
                    val html = fetchUrl(url) ?: throw IllegalStateException("Failed to fetch lesson: $url")
                    cache.put(weekKey.id, 0, html)
                    html
                }

                // 2. Extract lesson structure.
                _phase.value = Phase.EXTRACTING
                val document = Jsoup.parse(lessonHtml)
                val lesson = LessonExtractor.extract(document)
                _lessonTitle.value = lesson.title

                // 3. Build script with verse fetching.
                _phase.value = Phase.BUILDING
                val chapterCache = ChapterCache(File(context.filesDir, "chapters"))
                val scriptCache = ChapterCache(File(context.filesDir, "scripts"))

                // Check if we have a cached script for this week.
                val cachedScript = scriptCache.get(weekKey.id, 0)
                if (cachedScript != null) {
                    // Deserialize clips from cache (simple format: one clip per line).
                    val cachedClips = deserializeClips(cachedScript)
                    if (cachedClips.isNotEmpty()) {
                        _clips.value = cachedClips
                        _phase.value = Phase.READY
                        return@launch
                    }
                }

                val clips = ScriptBuilder.build(
                    lesson = lesson,
                    fetchVerses = { citation -> fetchVerses(citation, chapterCache) },
                )
                _clips.value = clips

                // Cache the script for next time.
                scriptCache.put(weekKey.id, 0, serializeClips(clips))

                _phase.value = Phase.READY
            } catch (e: Exception) {
                _error.value = e.message ?: "Unknown error"
                _phase.value = Phase.ERROR
            }
        }
    }

    /** Start playback from the saved resume position (or beginning). */
    // Track collector jobs so we can cancel duplicates on repeated play() calls.
    private var playbackCollectJobs = mutableListOf<kotlinx.coroutines.Job>()

    fun play() {
        val controller = getOrCreateController() ?: return
        val resumeIndex = prefs.getInt(PlaybackController.PREF_RESUME_INDEX, 0)
        val savedWeek = prefs.getString(PlaybackController.PREF_RESUME_WEEK, "")
        val startIndex = if (savedWeek == _weekId.value) resumeIndex else 0

        // Cancel previous collectors to avoid duplicate/nested updates.
        playbackCollectJobs.forEach { it.cancel() }
        playbackCollectJobs.clear()

        // Mirror the controller's StateFlows into the ViewModel's exposed flows.
        playbackCollectJobs.add(viewModelScope.launch { controller.state.collect { _playbackState.value = it } })
        playbackCollectJobs.add(viewModelScope.launch { controller.currentIndex.collect { idx ->
            _currentIndex.value = idx
            val clip = _clips.value.getOrNull(idx)
            _currentCitation.value = clip?.citation?.displayName
        } })
        playbackCollectJobs.add(viewModelScope.launch { controller.totalClips.collect { _totalClips.value = it } })
        playbackCollectJobs.add(viewModelScope.launch { controller.currentClipText.collect { _currentClipText.value = it } })

        controller.start(
            clips = _clips.value,
            startIndex = startIndex,
            synthesize = { text -> synthesizeClip(text) },
            scope = viewModelScope,
        )

        // Save resume position and update notification whenever a clip finishes.
        controller.onClipFinished = { index ->
            prefs.edit()
                .putInt(PlaybackController.PREF_RESUME_INDEX, index + 1)
                .putString(PlaybackController.PREF_RESUME_WEEK, _weekId.value)
                .apply()
            // Update the media notification with the next clip's info.
            val nextClip = _clips.value.getOrNull(index + 1)
            if (nextClip != null) {
                val updateIntent = android.content.Intent(context, com.comefollowreed.service.PlaybackService::class.java).apply {
                    action = com.comefollowreed.service.PlaybackService.ACTION_START
                    putExtra(com.comefollowreed.service.PlaybackService.EXTRA_CLIP_TEXT, nextClip.text)
                    putExtra(com.comefollowreed.service.PlaybackService.EXTRA_CITATION, nextClip.citation?.displayName)
                    putExtra(com.comefollowreed.service.PlaybackService.EXTRA_IS_PLAYING, true)
                }
                context.startService(updateIntent)
            }
        }

        startPlaybackService()
    }

    /** Skip to the next clip. Updates the displayed text and playback position. */
    fun skipNext() {
        val next = _currentIndex.value + 1
        if (next < _totalClips.value) {
            updateClipTextFor(next)
            val controller = getOrCreateController() ?: return
            controller.seekTo(next, { text -> synthesizeClip(text) }, viewModelScope)
            // Persist the new position so resume works correctly.
            prefs.edit()
                .putInt(PlaybackController.PREF_RESUME_INDEX, next)
                .putString(PlaybackController.PREF_RESUME_WEEK, _weekId.value)
                .apply()
        }
    }

    /** Skip to the previous clip. Updates the displayed text and playback position. */
    fun skipPrevious() {
        val prev = _currentIndex.value - 1
        if (prev >= 0) {
            updateClipTextFor(prev)
            val controller = getOrCreateController() ?: return
            controller.seekTo(prev, { text -> synthesizeClip(text) }, viewModelScope)
            prefs.edit()
                .putInt(PlaybackController.PREF_RESUME_INDEX, prev)
                .putString(PlaybackController.PREF_RESUME_WEEK, _weekId.value)
                .apply()
        }
    }

    /** Jump to the first clip of the current section/lesson. */
    fun skipToStart() {
        updateClipTextFor(0)
        val controller = getOrCreateController() ?: return
        controller.seekTo(0, { text -> synthesizeClip(text) }, viewModelScope)
        prefs.edit()
            .putInt(PlaybackController.PREF_RESUME_INDEX, 0)
            .putString(PlaybackController.PREF_RESUME_WEEK, _weekId.value)
            .apply()
    }

    /** Jump to the last clip of the current section/lesson. */
    fun skipToEnd() {
        val last = (_totalClips.value - 1).coerceAtLeast(0)
        updateClipTextFor(last)
        val controller = getOrCreateController() ?: return
        controller.seekTo(last, { text -> synthesizeClip(text) }, viewModelScope)
        prefs.edit()
            .putInt(PlaybackController.PREF_RESUME_INDEX, last)
            .putString(PlaybackController.PREF_RESUME_WEEK, _weekId.value)
            .apply()
    }

    /**
     * Instantly update [currentClipText] when seeking, so the UI reflects the
     * new position without waiting for synthesis to complete.
     */
    private fun updateClipTextFor(index: Int) {
        val clip = _clips.value.getOrNull(index)
        if (clip != null) {
            _currentClipText.value = clip.text
            _currentIndex.value = index
            _currentCitation.value = clip.citation?.displayName
        }
    }

    fun pause() {
        playbackController?.pause()
        // Don't send ACTION_PAUSE to the service — that would trigger the
        // listener callback which calls pause() again, causing a feedback loop.
        // The notification is updated separately via updatePlaybackServiceNotification().
    }

    fun resume() {
        playbackController?.resume(viewModelScope)
        // Don't send ACTION_RESUME to the service — same feedback loop risk.
    }

    fun stop() {
        playbackController?.stop()
        _playbackState.value = PlaybackController.State.STOPPED
        _phase.value = Phase.READY
        sendPlaybackServiceAction(com.comefollowreed.service.PlaybackService.ACTION_STOP)
    }

    fun seekTo(index: Int) {
        updateClipTextFor(index)
        val controller = getOrCreateController() ?: return
        controller.seekTo(index, { text -> synthesizeClip(text) }, viewModelScope)
        prefs.edit()
            .putInt(PlaybackController.PREF_RESUME_INDEX, index)
            .putString(PlaybackController.PREF_RESUME_WEEK, _weekId.value)
            .apply()
    }

    // --- Playback Service integration ---

    private fun startPlaybackService() {
        // Clear old listener first to prevent feedback loops from previous week.
        com.comefollowreed.service.PlaybackService.listener = null

        val intent = android.content.Intent(context, com.comefollowreed.service.PlaybackService::class.java).apply {
            action = com.comefollowreed.service.PlaybackService.ACTION_START
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_CLIP_TEXT, _currentClipText.value)
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_CITATION, _currentCitation.value)
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_IS_PLAYING, true)
        }
        context.startForegroundService(intent)
        // Register as listener so notification actions call back into ViewModel.
        com.comefollowreed.service.PlaybackService.listener = object : com.comefollowreed.service.PlaybackService.PlaybackListener {
            override fun onPlaybackPause() { pause() }
            override fun onPlaybackResume() { resume() }
            override fun onPlaybackStop() { stop() }
            override fun onSkipNext() { skipNext() }
            override fun onSkipPrevious() { skipPrevious() }
        }
    }

    private fun updatePlaybackServiceNotification() {
        // Update notification content without re-triggering startForeground.
        // Send a lightweight update via the service's updatePlaybackInfo method.
        // Since we can't call the service directly, send ACTION_START with current state.
        // The service's ACTION_START handler will update the notification in place.
        val intent = android.content.Intent(context, com.comefollowreed.service.PlaybackService::class.java).apply {
            action = com.comefollowreed.service.PlaybackService.ACTION_START
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_CLIP_TEXT, _currentClipText.value)
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_CITATION, _currentCitation.value)
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_IS_PLAYING, _playbackState.value == PlaybackController.State.PLAYING)
        }
        context.startService(intent)
    }

    private fun sendPlaybackServiceAction(action: String) {
        val intent = android.content.Intent(context, com.comefollowreed.service.PlaybackService::class.java).apply {
            this.action = action
        }
        context.startService(intent)
    }

    // --- Prepare All (pre-synthesize every clip + notification) ---

    private val _isPreparingAll = MutableStateFlow(false)
    val isPreparingAll: StateFlow<Boolean> = _isPreparingAll.asStateFlow()

    private val _prepareProgress = MutableStateFlow(0 to 0)
    val prepareProgress: StateFlow<Pair<Int, Int>> = _prepareProgress.asStateFlow()

    /**
     * Start the foreground service to pre-synthesize all clips for the current
     * week. The service survives screen-off and app backgrounding.
     */
    fun prepareAll() {
        val clips = _clips.value
        if (clips.isEmpty()) return

        val prepareWeekId = _weekId.value
        val title = _lessonTitle.value.ifEmpty { prepareWeekId }
        val sid = _voiceSid.value

        _isPreparingAll.value = true
        _prepareProgress.value = 0 to clips.size

        // Start the foreground service with clip texts.
        // The service handles re-starts internally (cancels old job for same week).
        val serviceIntent = android.content.Intent(context, com.comefollowreed.service.PrepareService::class.java).apply {
            action = com.comefollowreed.service.PrepareService.START_ACTION
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_WEEK_ID, prepareWeekId)
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_LESSON_TITLE, title)
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_CLIP_TEXTS, clips.map { it.text }.toTypedArray())
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_VOICE_SID, sid)
        }
        context.startForegroundService(serviceIntent)
    }

    /** Stop the prepare service for a specific week. */
    fun stopPrepare(weekId: String) {
        stopPrepareService(weekId)
        _isPreparingAll.value = false
    }

    private fun stopPrepareService(weekId: String) {
        val stopIntent = android.content.Intent(context, com.comefollowreed.service.PrepareService::class.java).apply {
            action = com.comefollowreed.service.PrepareService.STOP_ACTION
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_WEEK_ID, weekId)
        }
        context.startService(stopIntent)
    }

    /** Delete all cached audio for all weeks and all voices. */
    fun clearAllAudio() {
        audioStore?.clearAll()
        playbackController?.stop()
        playbackController = null
        _totalClips.value = 0
        _currentIndex.value = 0
        _currentClipText.value = ""
        _currentCitation.value = null
        _playbackState.value = PlaybackController.State.IDLE
        prepare(_currentDate.value)
    }

    /**
     * The audio store, created lazily against whichever engine is active.
     *
     * Engine tag and sample rate both come from the engine itself rather than
     * being guessed here or hardcoded - the cache key has to actually identify
     * the audio that produced these clips.
     */
    private fun getOrCreateAudioStore(engine: TtsEngine): AudioStore {
        return audioStore ?: AudioStore(
            root = File(context.filesDir, "audio"),
            sampleRate = engine.sampleRate,
            engineTag = engine.cacheTag,
        ).also { audioStore = it }
    }

    /**
     * Null when no TTS engine could be created (neither ML Kit nor Kitten
     * available). Callers must handle that rather than assume playback works.
     */
    private fun getOrCreateController(): PlaybackController? {
        val engine = tts ?: createTtsEngine() ?: return null
        val store = getOrCreateAudioStore(engine)
        return PlaybackController(store, _weekId.value, _voiceSid.value).also { playbackController = it }
    }

    private fun synthesizeClip(text: String): FloatArray {
        val engine = tts ?: createTtsEngine()
            ?: return FloatArray(0) // Graceful fallback - don't crash playback
        return engine.synthesize(text, sid = _voiceSid.value)
    }

    private fun fetchVerses(citation: Citation, cache: ChapterCache): List<String> {
        val cacheKey = "${citation.path}-${citation.chapter}"
        val cached = cache.get(cacheKey, 0)
        val document = if (cached != null) {
            Jsoup.parse(cached)
        } else {
            val url = ScriptureRepository.chapterUrl(citation.path, citation.chapter)
            val html = fetchUrl(url) ?: return emptyList()
            cache.put(cacheKey, 0, html)
            Jsoup.parse(html)
        }
        return ScriptureRepository.expandCitation(citation) { _, _ -> document }
    }

    private fun fetchUrl(urlStr: String): String? = runCatching {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", "ComeFollowReed/1.0")
        if (conn.responseCode == 200) {
            conn.inputStream.bufferedReader().readText()
        } else {
            null
        }
    }.getOrNull()

    /** Simple line-based clip serialization for disk cache. */
    private fun serializeClips(clips: List<ScriptBuilder.Clip>): String =
        clips.joinToString("\n") { "${it.index}|${it.isScripture}|${it.citation?.displayName ?: ""}|${it.text}" }

    private fun deserializeClips(text: String): List<ScriptBuilder.Clip> =
        text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val parts = line.split("|", limit = 4)
            if (parts.size < 4) return@mapNotNull null
            val index = parts[0].toIntOrNull() ?: return@mapNotNull null
            val isScripture = parts[1].toBoolean()
            val citationName = parts[2].ifEmpty { null }
            val text = parts[3]
            ScriptBuilder.Clip(index, text, isScripture, null)
        }

    override fun onCleared() {
        super.onCleared()
        tts?.release()
        tts = null
    }
}