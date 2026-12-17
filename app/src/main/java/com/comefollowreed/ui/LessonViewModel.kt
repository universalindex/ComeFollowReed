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

    /**
     * The clip currently shown in the UI, as one immutable value.
     *
     * [citation] is the display name (e.g. "Isaiah 7:11-14") or null for prose.
     * The source-text offsets on [Citation] are not carried here: they index
     * into the lesson source and nothing downstream reads them back.
     */
    data class CurrentClip(
        val index: Int,
        val text: String,
        val citation: String?,
    ) {
        companion object {
            /** Nothing playing yet. */
            val EMPTY = CurrentClip(index = 0, text = "", citation = null)
        }
    }

    private val _phase = MutableStateFlow(Phase.IDLE)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _clips = MutableStateFlow<List<ScriptBuilder.Clip>>(emptyList())
    val clips: StateFlow<List<ScriptBuilder.Clip>> = _clips.asStateFlow()

    // Internal only: nothing observes the current week from the UI, so there is
    // no public StateFlow for it. Every reader is inside this class.
    private val _weekId = MutableStateFlow("")

    private val _lessonTitle = MutableStateFlow("")
    val lessonTitle: StateFlow<String> = _lessonTitle.asStateFlow()

    // Playback state is exposed directly from the ViewModel so the UI never
    // touches the lateinit controller before it exists. These mirror the
    // controller's StateFlows once play() creates it; before that they hold
    // safe defaults (IDLE / 0 / empty).
    private val _playbackState = MutableStateFlow(PlaybackController.State.IDLE)
    val playbackState: StateFlow<PlaybackController.State> = _playbackState.asStateFlow()

    private val _totalClips = MutableStateFlow(0)
    val totalClips: StateFlow<Int> = _totalClips.asStateFlow()

    /**
     * The clip the UI is showing, as one value.
     *
     * This was three separate StateFlows (index, text, citation) updated in
     * three different places, which meant the UI could observe a legal but
     * meaningless combination - a new index with the previous clip's text, or a
     * citation from a clip that is no longer current. One immutable value makes
     * those intermediate states unrepresentable.
     */
    private val _currentClip = MutableStateFlow(CurrentClip.EMPTY)
    val currentClip: StateFlow<CurrentClip> = _currentClip.asStateFlow()

    /**
     * The controller currently driving playback, or null.
     *
     * Set only by play() and seekTo(), which are the two paths that actually
     * start a loop, and cleared by stop(). pause()/resume()/stop() read this, so
     * it must name the controller that is really playing - previously it was
     * written by getOrCreateController() and immediately overwritten by every
     * subsequent seek, leaving these methods pointing at a superseded instance.
     */
    private var activeController: PlaybackController? = null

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

    // The TTS engine is created lazily on the first prepare() or play() call,
    // so there is nothing to initialize here.

    /** Change the synthesis voice. Audio is voice-keyed so no cache clear needed. */
    fun setVoice(sid: Int) {
        if (sid == _voiceSid.value) return
        _voiceSid.value = sid
        prefs.edit().putInt("voice_sid", sid).apply()
        // Stop any current playback and recreate controller with new voice.
        activeController?.stop()
        activeController = null
        // Drop the collectors bound to the controller just stopped, so they cannot
        // keep mirroring a dead controller into _playbackState. Same leak fixed in
        // stop(), resetForNewWeek() and clearAllAudio().
        cancelPlaybackCollectors()
        // Reset playback state.
        _totalClips.value = 0
        _currentClip.value = CurrentClip.EMPTY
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

    /**
     * Clear playback/script state when switching weeks.
     *
     * Deliberately does NOT touch the saved resume positions: those are stored
     * per week, so leaving a lesson mid-way and coming back returns you to the
     * same clip. This used to delete a single shared resume slot, which meant
     * navigating away always lost the position and navigating back restarted at
     * clip 0.
     *
     * Playback state is reset to IDLE rather than left as-is: the previous
     * lesson's controller is gone here, and leaving _playbackState at PLAYING
     * made the UI show a Pause button whose pause() call hit a null controller
     * and did nothing.
     */
    private fun resetForNewWeek() {
        activeController?.stop()
        activeController = null
        cancelPlaybackCollectors()
        // Stop the old playback service to prevent notification jitter.
        stopPlaybackService()
        _clips.value = emptyList()
        _lessonTitle.value = ""
        _totalClips.value = 0
        _currentClip.value = CurrentClip.EMPTY
        _playbackState.value = PlaybackController.State.IDLE
        _error.value = null

        // A prepare may still be running for the week we are leaving. Its progress
        // broadcasts are now filtered out by week id, so nothing would ever clear
        // the flag and the new week would open showing a stale progress bar.
        _isPreparingAll.value = false
        _prepareProgress.value = 0 to 0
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

                // The script cache lives in a directory named for the builder
                // version. A cached script is replayed verbatim, so bumping the
                // version has to invalidate every script written under the old
                // rules - and versioning the DIRECTORY does that wholesale, while
                // still letting weeks accumulate inside it.
                //
                // Versioning the KEY instead would work for lookup but leaves the
                // old entries on disk, and pruning them per-file risks deleting
                // sibling weeks: a sweep scoped to one week's key reduces the whole
                // directory to that week, so navigating prev/next re-fetches every
                // lesson.
                //
                // This is what was missing when a commit changed how whole-chapter
                // citations are announced: the cache stayed keyed on weekId alone,
                // the old script was replayed verbatim, and the duplicate survived a
                // rebuild until the user cleared storage.
                val scriptsRoot = File(context.filesDir, "scripts")
                val scriptCache = ChapterCache(File(scriptsRoot, ScriptBuilder.BUILDER_VERSION))
                pruneOldScriptVersions(scriptsRoot)

                val cacheKey = weekKey.id

                val cachedScript = scriptCache.get(cacheKey, 0)
                if (cachedScript != null) {
                    val cachedClips = ClipSerializer.deserialize(cachedScript)
                    if (cachedClips.isNotEmpty()) {
                        publishClips(cachedClips)
                        return@launch
                    }
                }

                val clips = ScriptBuilder.build(
                    lesson = lesson,
                    fetchVerses = { citation -> fetchVerses(citation, chapterCache) },
                )

                // Cache the script for next time.
                ClipSerializer.serialize(clips)?.let { scriptCache.put(cacheKey, 0, it) }

                publishClips(clips)
            } catch (e: Exception) {
                _error.value = e.message ?: "Unknown error"
                _phase.value = Phase.ERROR
            }
        }
    }

    /**
     * Publish a freshly built or cached clip list as the current lesson.
     *
     * Both prepare() exits go through here so the clip count can never be left
     * stale. It used to be that only _clips was assigned, while _totalClips was
     * repopulated solely by the controller's collector once playback started -
     * so a newly switched-to lesson showed "No clips loaded" until you pressed
     * play, and seekTo() rejected every index because its bounds check read the
     * stale zero.
     *
     * Also resets playback state, since the previous lesson's controller is gone
     * and leaving _playbackState at PLAYING left the UI showing a Pause button
     * that called pause() on a null controller.
     */
    private fun publishClips(clips: List<ScriptBuilder.Clip>) {
        _clips.value = clips
        _totalClips.value = clips.size
        val first = clips.firstOrNull()
        _currentClip.value = if (first != null) {
            CurrentClip(index = first.index, text = first.text, citation = first.citation?.fullReference)
        } else {
            CurrentClip.EMPTY
        }
        _playbackState.value = PlaybackController.State.IDLE
        _phase.value = Phase.READY
        refreshCacheStatus()
    }

    /**
     * The clip this lesson should resume from, or 0.
     *
     * Keyed per week, so switching to another lesson and back returns you to
     * where you left off rather than to clip 0. Falls back to 0 for a lesson
     * that has never been played.
     */
    private fun savedResumeIndex(): Int {
        val key = PlaybackController.resumeKeyFor(_weekId.value)
        return prefs.getInt(key, 0).coerceIn(0, (_totalClips.value - 1).coerceAtLeast(0))
    }

    /** Remember where playback stopped for the current lesson. */
    private fun saveResumeIndex(index: Int) {
        prefs.edit()
            .putInt(PlaybackController.resumeKeyFor(_weekId.value), index)
            .apply()
    }

    /** Start playback from the saved resume position (or beginning). */
    // Track collector jobs so we can cancel duplicates on repeated play() calls.
    private var playbackCollectJobs = mutableListOf<kotlinx.coroutines.Job>()

    /**
     * The in-flight build-and-start, cancelled when a newer one begins.
     *
     * play() and seekTo() both dispatch to IO to keep engine creation off the main
     * thread, which makes them concurrent: two rapid taps would otherwise build two
     * controllers and race to attach one. See play().
     */
    private var startJob: kotlinx.coroutines.Job? = null

    fun play() {
        // createController() always constructs a fresh instance, and each
        // PlaybackController owns its own generation counter, mutex and
        // AudioTrack. The generation check inside playFrom only fences loops of
        // the SAME controller, so a second controller ran its loop in parallel and
        // wrote to a second AudioTrack - the lesson played twice at once. Pause
        // then silenced only one of them, because attachController had repointed
        // activeController at the new one. Stopping the old one before starting the
        // new one is what closes that; do not reintroduce a cached controller.
        //
        // On IO because MlKitTts.create blocks on runBlocking - see
        // createController. On the main thread it raised an ANR that presented as
        // every control being dead at once.
        startJob?.cancel()
        startJob = viewModelScope.launch(Dispatchers.IO) {
            // Refuse to start on a clip list that is not the finished build.
            //
            // prepare() and play() are independent coroutines and nothing made play
            // wait for prepare, so tapping play on a cold start read _clips.value
            // while it was still empty or half-published and started a controller on
            // that. prepare() then finished and published the real script, and the
            // lesson played twice: once on the partial list, then again on the full
            // one. That is the double-read.
            //
            // Checking here rather than disabling the button covers every caller,
            // including seekTo and the notification.
            val clips = _clips.value
            if (clips.isEmpty()) {
                _error.value = "The lesson is still loading. Try play again in a moment."
                return@launch
            }

            val controller = createController() ?: run {
                _error.value = "No text-to-speech engine available on this device."
                return@launch
            }

            // A newer play/seek cancelled this job while createController was
            // running. Cancellation is cooperative and createController is a
            // blocking runBlocking with no suspension points, so it does NOT take
            // effect until a suspension - which would otherwise land after the
            // attach below.
            //
            // This NARROWS the supersession window rather than closing it: IO is
            // multi-threaded, so another coroutine can cancel this one and finish
            // its own attach in the gap between this check and the one below. It
            // covers the realistic case - a seconds-long blocking engine build -
            // which is what the ANR was made of.
            if (coroutineContext[kotlinx.coroutines.Job]?.isCancelled == true) return@launch

            activeController?.stop()
            // Null the field, not just stop the controller. attachController warns
            // when it replaces a controller it did not stop, and that warning is
            // the leak canary - leaving a stopped controller in the field fires it
            // on every ordinary play, which trains you to ignore the one line that
            // would catch a real leak.
            activeController = null
            attachController(controller)
            controller.start(
                // The list captured above, not a fresh _clips.value read. Re-reading
                // here could pick up a script published while createController was
                // blocking, which is the same race the capture was meant to close.
                clips = clips,
                startIndex = savedResumeIndex(),
                synthesize = { text -> synthesizeClip(text) },
                scope = viewModelScope,
            )
            startPlaybackService()
        }
    }

    /**
     * Wire a controller into the ViewModel before starting it.
     *
     * Every path that starts a controller MUST go through here. seekTo used to
     * build a bare controller and start it directly, which left the ViewModel
     * listening to nothing: pause() drove a controller whose state no one
     * observed, and the UI never learned the clip had moved.
     *
     * Mirrors the controller's StateFlows into the exposed flows.
     *
     * Index and text arrive as separate flows from the controller, so they
     * are joined here into one CurrentClip. Resolving the clip from the
     * controller's own list (not _clips.value) keeps index and text from
     * ever disagreeing.
     */
    private fun attachController(controller: PlaybackController) {
        // If an outgoing controller is still alive, its loop is still writing to
        // its own AudioTrack and this method cannot stop it - the callers own
        // that. Log it loudly rather than silently repointing, so a future leak
        // shows up in a bug report instead of as two overlapping audio streams.
        if (activeController != null) {
            Log.w(
                "LessonViewModel",
                "attachController: replacing a live controller; it was not stopped first",
            )
        }

        // Cancel previous collectors to avoid duplicate/nested updates.
        cancelPlaybackCollectors()

        playbackCollectJobs.add(viewModelScope.launch { controller.state.collect { _playbackState.value = it } })
        playbackCollectJobs.add(viewModelScope.launch {
            controller.currentIndex.collect { idx ->
                val clip = controller.clipsAt(idx)
                _currentClip.value = CurrentClip(
                    index = idx,
                    text = clip?.text ?: "",
                    citation = clip?.citation?.fullReference,
                )
            }
        })
        playbackCollectJobs.add(viewModelScope.launch { controller.totalClips.collect { _totalClips.value = it } })

        // Push clip/state changes to the notification. This replaces re-sending
        // ACTION_START per clip, which re-acquired the wake lock on every clip
        // boundary and rebuilt the notification from stale intent extras.
        //
        // A plain combine would fire once per upstream change with the other
        // value stale; snapshotFlow reads both together and conflates, so a
        // clip change that also flips state posts one update.
        playbackCollectJobs.add(viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow {
                _currentClip.value to _playbackState.value
            }
            .collect { syncPlaybackNotification() }
        })

        // Persist resume position whenever a clip finishes. The notification is
        // updated by the collector above, not from here - doing it here re-sent
        // ACTION_START per clip and re-acquired the wake lock every time.
        controller.onClipFinished = { index ->
            saveResumeIndex(index + 1)
        }

        activeController = controller
    }

    /** Skip to the next clip. */
    fun skipNext() = seekTo(_currentClip.value.index + 1)

    /** Skip to the previous clip. */
    fun skipPrevious() = seekTo(_currentClip.value.index - 1)

    /** Jump to the first clip of the current section/lesson. */
    fun skipToStart() = seekTo(0)

    /** Jump to the last clip of the current section/lesson. */
    fun skipToEnd() = seekTo(_totalClips.value - 1)

    /**
     * Optimistically show [index] when seeking, so the UI reflects the new
     * position without waiting for synthesis to complete.
     *
     * The controller's currentIndex collector will overwrite this with the same
     * value once playback actually moves; this just closes the gap.
     */
    private fun updateClipTextFor(index: Int) {
        val clip = _clips.value.getOrNull(index) ?: return
        _currentClip.value = CurrentClip(
            index = index,
            text = clip.text,
            citation = clip.citation?.fullReference,
        )
    }

    fun pause() {
        activeController?.pause()
    }

    fun resume() {
        activeController?.resume(viewModelScope)
    }

    fun stop() {
        // Remember where we stopped, so pressing play again restarts this clip
        // rather than the first one. The old code cleared nothing but also
        // saved nothing, so a stopped lesson always restarted at clip 0.
        saveResumeIndex(_currentClip.value.index)
        // Cancel an in-flight build-and-start. Without this, pressing stop while
        // the engine was still being created attached and started a controller
        // afterwards - the lesson began playing after the user stopped it.
        startJob?.cancel()
        activeController?.stop()
        activeController = null
        // Drop the collectors bound to this controller. They are viewModelScope
        // jobs, so they would otherwise keep mirroring a dead controller's flows
        // into _playbackState and keep re-posting the notification until the
        // ViewModel itself is cleared.
        cancelPlaybackCollectors()
        _playbackState.value = PlaybackController.State.STOPPED
        _phase.value = Phase.READY
        stopPlaybackService()
    }

    /** Cancel the coroutine jobs that mirror a controller's state into the UI. */
    private fun cancelPlaybackCollectors() {
        playbackCollectJobs.forEach { it.cancel() }
        playbackCollectJobs.clear()
    }

    /**
     * Move playback to [index], the single seek path.
     *
     * Out-of-range requests are ignored rather than clamped, so a skip past the
     * end of the lesson is a no-op instead of jumping somewhere unexpected.
     */
    fun seekTo(index: Int) {
        if (index !in 0 until _totalClips.value) return

        // Reuse the live controller when there is one. A seek does not change the
        // week or the voice, so there is nothing a new controller would differ in.
        //
        // Building a fresh one here was the bug behind skip and seek doing nothing.
        // The outgoing controller's coroutine is cancelled, but its finally block
        // still runs - asynchronously, AFTER the replacement has started - and
        // wrote STOPPED over the new loop's RENDERING. Fencing that write on the
        // generation does not help, because the two controllers own SEPARATE
        // machines with independent counters: the old loop's generation is still
        // current as far as its own machine is concerned. Only sharing one
        // controller makes the generation fence mean anything.
        // On IO: when there is no live controller the fresh one needs a TTS engine,
        // and creating that blocks on runBlocking inside MlKitTts.create. See play().
        // Shares startJob with play() so a seek cannot race a play.
        startJob?.cancel()
        startJob = viewModelScope.launch(Dispatchers.IO) {
            // Seed the clip list whichever controller ends up being used. A fresh
            // one owns nothing until start() runs, and a reused one may be holding a
            // script from before a rebuild - seekTo bounds-checks against this list,
            // so a stale copy makes every seek fail or land on the wrong clip.
            val currentClips = _clips.value
            val controller = activeController ?: run {
                val fresh = createController() ?: run {
                    _error.value = "No text-to-speech engine available on this device."
                    return@launch
                }
                // Same supersession check as play(): createController is blocking, so
                // a cancel that arrived during it is only visible here.
                if (coroutineContext[kotlinx.coroutines.Job]?.isCancelled == true) {
                    return@launch
                }
                attachController(fresh)
                fresh
            }
            controller.setClips(currentClips)

            // The controller bounds-checks against ITS OWN clip list, which is not
            // always the same list _totalClips was read from - a controller built
            // for a previous script, or clips republished while the controller
            // survived, both leave them disagreeing. Nothing may be published until
            // the seek is known to have taken, or the UI shows a clip that is not
            // playing and the wrong resume position outlives a restart.
            if (!controller.seekTo(index, { text -> synthesizeClip(text) }, viewModelScope)) {
                return@launch
            }

            updateClipTextFor(index)
            saveResumeIndex(index)
            startPlaybackService()
        }
    }

    // --- Playback Service integration ---

    private fun startPlaybackService() {
        val intent = android.content.Intent(context, com.comefollowreed.service.PlaybackService::class.java).apply {
            action = com.comefollowreed.service.PlaybackService.ACTION_START
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_CLIP_TEXT, _currentClip.value.text)
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_CITATION, _currentClip.value.citation)
            putExtra(com.comefollowreed.service.PlaybackService.EXTRA_IS_PLAYING, true)
        }
        context.startForegroundService(intent)
        // Register the command channel so notification actions call back into
        // this ViewModel. Cleared in onCleared() so the service can never hold a
        // dead ViewModel across activity recreation.
        com.comefollowreed.service.PlaybackService.commands = object : com.comefollowreed.service.PlaybackService.PlaybackCommands {
            override fun onPlayPause() {
                if (_playbackState.value == PlaybackController.State.PAUSED) resume() else pause()
            }
            override fun onStop() { stop() }
            override fun onSkipNext() { skipNext() }
            override fun onSkipPrevious() { skipPrevious() }
        }
    }

    /**
     * Push the current clip/state to the notification.
     *
     * Bound to the ViewModel's state flows rather than re-sent per clip, so the
     * wake lock is acquired once when playback starts instead of on every clip
     * boundary.
     */
    private fun syncPlaybackNotification() {
        // No instance yet: ACTION_START carries the current state when the
        // service is started, so there is nothing to push.
        val clip = _currentClip.value
        com.comefollowreed.service.PlaybackService.instance?.updatePlaybackInfo(
            clipText = clip.text,
            citation = clip.citation,
            playing = _playbackState.value == PlaybackController.State.PLAYING,
        )
    }

    /**
     * Tear down the foreground playback service.
     *
     * Takes no action parameter: both callers stop the service, and the
     * notification no longer has any state-mutating actions to send (those go
     * through PlaybackService.commands now). A parameter that is always the
     * same value just invites a caller to pass something the service ignores.
     */
    private fun stopPlaybackService() {
        val intent = android.content.Intent(context, com.comefollowreed.service.PlaybackService::class.java).apply {
            action = com.comefollowreed.service.PlaybackService.ACTION_STOP
        }
        context.startService(intent)
    }

    // --- Prepare All (pre-synthesize every clip + notification) ---

    private val _isPreparingAll = MutableStateFlow(false)
    val isPreparingAll: StateFlow<Boolean> = _isPreparingAll.asStateFlow()

    private val _prepareProgress = MutableStateFlow(0 to 0)
    val prepareProgress: StateFlow<Pair<Int, Int>> = _prepareProgress.asStateFlow()

    /**
     * Voices that already have this week's audio cached, so the UI can show what
     * is ready to play offline instead of only finding out on playback.
     */
    private val _cachedVoiceSids = MutableStateFlow<List<Int>>(emptyList())
    val cachedVoiceSids: StateFlow<List<Int>> = _cachedVoiceSids.asStateFlow()

    /** Clips of the current script that are already rendered for [sid]. */
    private val _cachedClipCount = MutableStateFlow(0)
    val cachedClipCount: StateFlow<Int> = _cachedClipCount.asStateFlow()

    /**
     * Called from MainActivity when PrepareService reports progress.
     *
     * The service owns the notification, so without this the in-app progress bar
     * had no source of updates and sat at zero for the whole run.
     */
    fun onPrepareProgress(weekId: String, done: Int, total: Int, finished: Boolean) {
        // Ignore progress for a week that is not on screen - otherwise switching
        // weeks lets a background prepare overwrite this week's bar.
        if (weekId != _weekId.value) return

        if (finished) {
            _isPreparingAll.value = false
            // Leave the bar at zero rather than at the last reported fraction. The
            // panel hides it while preparing, but a stale value would reappear the
            // moment isPreparingAll is flipped back on.
            _prepareProgress.value = 0 to 0
            refreshCacheStatus()
            return
        }
        if (total <= 0) return

        _prepareProgress.value = done to total
        _isPreparingAll.value = done < total
    }

    /**
     * Refresh the cache-readiness numbers for the current week and voice.
     * Cheap - it stats files, it does not read audio.
     */
    fun refreshCacheStatus() {
        // The store is created lazily on first play, which meant the panel reported
        // "not cached" on a cold start even when audio was already on disk. Create
        // it as soon as the engine is known so the first render is accurate.
        val store = audioStore ?: tts?.let { getOrCreateAudioStore(it) }
        if (store == null) {
            _cachedVoiceSids.value = emptyList()
            _cachedClipCount.value = 0
            return
        }
        val weekId = _weekId.value
        val texts = _clips.value.map { it.text }
        val sid = _voiceSid.value

        _cachedClipCount.value =
            if (texts.isEmpty()) 0 else store.cachedClipCount(weekId, texts, sid)
        _cachedVoiceSids.value = store.cachedVoiceIds(weekId)
    }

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

        // Start the foreground service with clip texts.
        // The service handles re-starts internally (cancels old job for same week).
        val serviceIntent = android.content.Intent(context, com.comefollowreed.service.PrepareService::class.java).apply {
            action = com.comefollowreed.service.PrepareService.START_ACTION
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_WEEK_ID, prepareWeekId)
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_LESSON_TITLE, title)
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_CLIP_TEXTS, clips.map { it.text }.toTypedArray())
            putExtra(com.comefollowreed.service.PrepareService.EXTRA_VOICE_SID, sid)
        }

        val started = runCatching { context.startForegroundService(serviceIntent) }.isSuccess
        if (!started) {
            // Starting can fail - Android restricts background foreground-service
            // starts. The flag is only cleared by a progress broadcast, so leaving
            // it set here would pin the UI at "preparing" with nothing running.
            _isPreparingAll.value = false
            _error.value = "Could not start audio preparation. Try again with the app open."
            return
        }

        _isPreparingAll.value = true
        _prepareProgress.value = 0 to clips.size
    }

    // Stopping a prepare run is handled entirely by PrepareService's
    // STOP_ACTION, which MainActivity.handleStopPrepareIntent dispatches to
    // directly. It used to be mirrored here by stopPrepare()/stopPrepareService(),
    // but nothing called them - the notification's Stop action never routed
    // through the ViewModel, so both were dead code.

    /** Delete all cached audio for all weeks and all voices. */
    fun clearAllAudio() {
        audioStore?.clearAll()
        activeController?.stop()
        activeController = null
        cancelPlaybackCollectors()
        _totalClips.value = 0
        _currentClip.value = CurrentClip.EMPTY
        _playbackState.value = PlaybackController.State.IDLE
        // The cache is gone, so the panel must stop claiming audio is ready.
        _cachedClipCount.value = 0
        _cachedVoiceSids.value = emptyList()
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
     * Build a controller for the current week and voice.
     *
     * Always constructs a fresh instance. This used to be getOrCreateController()
     * and cached the result in a `playbackController` field, but every caller
     * immediately discarded that cache: the five seek paths built one, threw it
     * away, and left the field pointing at a controller whose playback loop had
     * been superseded. Meanwhile pause()/resume()/stop() read the field, so they
     * could act on a controller that was never the one playing.
     *
     * Null when no TTS engine could be created (neither ML Kit nor Kitten
     * available). Callers must handle that rather than assume playback works.
     *
     * MUST NOT be called on the main thread. The first call creates the TTS engine,
     * and MlKitTts.create blocks on runBlocking for getSupportedVoices,
     * checkStatus and - when the voice is not yet on the device - a full voice
     * download. Called from the main thread that froze the UI long enough for
     * Android to raise an ANR, which presents as every control being dead at once
     * rather than as one broken action.
     *
     * Both callers (play and seekTo) dispatch to Dispatchers.IO. The synthesize
     * lambda handed to PlaybackController reaches createTtsEngine too, and is safe
     * for the same reason: PlaybackController only ever invokes it from its own
     * launch(Dispatchers.IO), and playFrom never hops back to Main.
     */
    private fun createController(): PlaybackController? {
        val engine = tts ?: createTtsEngine() ?: return null
        val store = getOrCreateAudioStore(engine)
        return PlaybackController(store, _weekId.value, _voiceSid.value)
    }

    /**
     * Delete script-cache directories left behind by older builder versions.
     *
     * Only [ScriptBuilder.BUILDER_VERSION] is kept. Runs once per prepare, but is
     * cheap and idempotent: after the first run there is nothing to remove.
     *
     * Best-effort by design - a failure to delete is a disk-space problem, not a
     * correctness one, and must not abort loading the lesson.
     */
    private fun pruneOldScriptVersions(scriptsRoot: File) {
        val keep = ScriptBuilder.BUILDER_VERSION
        runCatching {
            scriptsRoot.listFiles()
                ?.filter { it.isDirectory && it.name != keep }
                ?.forEach { it.deleteRecursively() }
        }
    }

    private fun synthesizeClip(text: String): FloatArray {
        val engine = tts ?: createTtsEngine()
            ?: return FloatArray(0) // Graceful fallback - don't crash playback
        return engine.synthesize(text, sid = _voiceSid.value)
    }

    /**
     * Verse text for the given citation, retrying the network fetch.
     *
     * A transient failure used to return an empty list, which the builder turned
     * into an announced reference with no verses - the lesson appeared to play
     * twice, once with announcements and once with text. Now the fetch is
     * retried and a genuine failure throws, so the build fails loudly instead of
     * publishing a script that reads less than it should.
     *
     * The retry matters because this runs once per citation while building a
     * whole lesson: one dropped request should not cost the user the build.
     */
    private companion object {
        /**
         * How many times to try fetching one chapter page.
         *
         * One retry is enough for the transient case this exists for - a dropped
         * request while building a lesson that fetches several chapters in a row.
         * More attempts turn a dead connection into a long hang during build.
         */
        private const val FETCH_ATTEMPTS = 2

        /** Backoff before the retry, scaled by attempt number. */
        private const val FETCH_RETRY_DELAY_MS = 500L
    }

    private fun fetchVerses(citation: Citation, cache: ChapterCache): List<String> {
        // The version is part of the identity of the text, so it must be part of
        // the cache key: JS-M and the JS Translation share a path and would
        // otherwise serve each other's verses.
        val cacheKey = "${citation.path}-${citation.chapter}${citation.version?.let { "-$it" } ?: ""}"

        var document: org.jsoup.nodes.Document? = cache.get(cacheKey, 0)?.let { Jsoup.parse(it) }
        var lastError: String? = null
        if (document == null) {
            val url = ScriptureRepository.chapterUrl(citation)
            for (attempt in 1..FETCH_ATTEMPTS) {
                val html = fetchUrl(url)
                if (html != null) {
                    cache.put(cacheKey, 0, html)
                    document = Jsoup.parse(html)
                    break
                }
                lastError = "attempt $attempt of $FETCH_ATTEMPTS failed"
                if (attempt < FETCH_ATTEMPTS) Thread.sleep(FETCH_RETRY_DELAY_MS * attempt)
            }
        }

        val doc = document ?: throw ScriptBuilder.ScriptureBuildException(
            "Could not load ${citation.fullReference}: $lastError",
        )

        val verses = ScriptureRepository.expandCitation(citation) { _, _ -> doc }
        if (verses.isEmpty()) {
            // The page loaded but named no matching verses. That is a parse or
            // reference problem, not a network one, and retrying will not fix it.
            throw ScriptBuilder.ScriptureBuildException(
                "${citation.fullReference} loaded but contained no matching verses.",
            )
        }
        return verses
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

    override fun onCleared() {
        // Detach the command channel first: the service must never hold a
        // reference to a cleared ViewModel and invoke playback on it.
        com.comefollowreed.service.PlaybackService.commands = null
        super.onCleared()
        tts?.release()
        tts = null
    }
}