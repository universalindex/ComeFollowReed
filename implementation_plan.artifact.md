# Implementation Plan: Correctness + Refactor Pass

## Context

Baseline verified: `app:testDebugUnitTest` → **43 passed, 0 failed**. Working tree has one
unrelated uncommitted change (`app/build.gradle.kts`, release signing config) which I will
leave alone and not commit.

Method agreed with user: **one fix per commit**, each preceded by `testDebugUnitTest` +
`assembleDebug`. Any single commit can be reverted with `git revert` without disturbing the rest.

Ordering rationale: pure-logic fixes first (cheapest to verify, no UI risk), then the state
refactor (biggest win, highest risk), then UI, then dead-code removal last so the diff of the
risky work stays small and reviewable.

---

## Phase 1 — Data-corruption and silent-wrong-behavior bugs

### T1. Atomic clip writes + fix gain inconsistency  *(bug #1, #5)*
`core/AudioStore.kt`, `core/PlaybackController.kt`

- Rename `FloatArray24Bit` → `floatToPcm16Bytes` and `Pcm16ToFloat` → `pcm16BytesToFloat`
  (they are 16-bit; the current name is actively wrong).
- **Gain:** apply `gain = 0.7f` exactly once, at write time in `AudioStore`, and delete the
  gain from `PlaybackController.floatToPcm16`. Today a clip played from memory is ducked 3 dB
  but the same clip read back from disk is not, so loudness changes on restart.
- **Atomicity:** `writeClip` writes to `clip_NNNN.pcm.tmp` then `renameTo()` over the final
  path. `PlaybackService`/`PrepareService` can currently write the same path concurrently
  (prepareAll during playback); a torn `.pcm` is read back as a valid clip forever.
- Guard `renameTo` failure (returns false on some filesystems) with a copy fallback.

### T2. Cache-key correctness: engine tag + sample rate  *(bug #4)*
`core/TtsEngine.kt`, `core/AudioStore.kt`, `ui/LessonViewModel.kt`

- Add `val cacheTag: String` to `TtsEngine`; each engine returns its own tag.
- Delete the `when { tts is MlKitTts -> "mlkit" else -> "kitten" }` guess in
  `getOrCreateController()`.
- Include sample rate in the `AudioStore` week-directory key so a rate change invalidates
  stale clips instead of replaying them at the wrong speed.
- Single source of truth for sample rate: read `engine.sampleRate` instead of the hardcoded
  `24000` duplicated in `LessonViewModel` and `PrepareService`.

### T3. Fix clip-cache losing the citation  *(bug #8)*
`ui/LessonViewModel.kt`

`deserializeClips` constructs `Clip(index, text, isScripture, null)` — the citation is dropped,
so on a warm cache the citation banner is blank and scripture clips look like prose. Serialize
and restore the full citation (path/chapter/verses/displayName), not just the display name.
Add a unit test for the serialize/deserialize round trip.

### T4. `PrepareService` notification-ID collision  *(bug #6)*
`service/PrepareService.kt`

`notificationIdFor(weekId) = weekId.hashCode()` collides; one week's progress silently replaces
another's and `handleStop` for one cancels both. Use a stable, collision-free mapping
(incrementing id per weekId held in a map).

### T5. Real JSON in `AudioStore` meta  *(polish #14)*
`core/AudioStore.kt`

Replace hand-built JSON + `Regex("\"clipCount\":(\\d+)")` parsing with `org.json`
(already on the Android classpath). Bump the meta file name so old hand-rolled files are not
mis-parsed.

---

## Phase 2 — TTS engine layer

### T6. `MlKitTts`: hoist voice lookup, gate debug logging  *(bug #3, polish #20)*
`core/MlKitTts.kt`

- `runBlocking { client.getSupportedVoices(Locale.US) }` currently runs on **every**
  `synthesizeWithVoice` call just to resolve one voice name. Resolve once in `create()` and
  cache.
- ~60 lines of `Log.w` dumps of constructor signatures and the **full text being spoken** run
  on every clip. Gate all diagnostic logging behind `BuildConfig.DEBUG`; keep the reflection
  itself (genuinely needed for the alpha SDK's `$default` bridge incompatibility).
- Keep the 16-bit/24 kHz format assumption but document it as an explicit, single
  `KNOWN_FORMAT` constant rather than a comment, and log one warning at init rather than per call.

### T7. Wire up or delete `KokoroTts`  *(polish #15)* — **needs your decision**
`core/KokoroTts.kt`, `ui/LessonViewModel.kt`, `README.md`

`KokoroTts` is 479 lines and **nothing constructs it** — `createTtsEngine()` only tries ML Kit
then Kitten. The README's engine table advertises Kokoro as a selectable option.
Three options; I need you to pick (see open questions):
- (a) Wire it into the engine picker as a third option (matches README).
- (b) Delete the file + README row (smallest APK, least code).
- (c) Leave the code, fix the README to stop advertising it.

Note: `assets/kokoro` does **not** exist on disk (only `assets/kitten`), so (a) would require
downloading ~150 MB of model assets — likely not what you want right now.

### T8. Deduplicate sherpa asset copying  *(polish #16)*
`core/SherpaAssets.kt` (new), `core/KittenTts.kt`, `core/KokoroTts.kt`

`copyAssetsRecursively` + marker-file check + sanity loop are duplicated verbatim between
Kitten and Kokoro, including the same "assetManager.list() returns empty not null" comment.
Extract one helper taking `(context, assetDir, requiredFiles)`.

---

## Phase 3 — Playback and service state

### T9. Remove the 50 ms main-thread sleep in `seekTo`  *(refactor #13)*
`core/PlaybackController.kt`

`seekTo` calls `Thread.sleep(50)` on the caller's thread, which is the **main dispatcher** —
the UI stalls 50 ms on every skip. The sleep was compensating for a stale `audioTrack` race that
the generation counter + explicit null already fix. Delete it. Also remove the dead
`generation++` in `start()` (immediately followed by `val gen = ++generation`).

### T10. Collapse `PlaybackController`'s duplicate stop signals  *(polish)*
`core/PlaybackController.kt`

`stopped` and `generation` overlap; the file's own comment says generation "eliminates the need
for fragile stopped flag timing" but `stopped` is still checked in two places. Finish the job:
generation is the single source of truth.

### T11. Unify notification updates; kill the pause/resume feedback loop  *(bug #9, #10)*
`service/PlaybackService.kt`, `ui/LessonViewModel.kt`

- `PlaybackService.updatePlaybackInfo()` has **zero callers**, and
  `LessonViewModel.updatePlaybackServiceNotification()` also has zero callers. The ViewModel
  works around this by re-sending `ACTION_START` per clip, which re-runs `startForeground()` and
  re-acquires the wake lock every clip — the "notification jitter" in the comments.
- `PlaybackService.listener` is a `companion object var` holding an Activity-scoped ViewModel:
  leaks across config change/restart, and `resetForNewWeek()` has to manually null it.
- Fix: make `MediaSession.Callback` the **only** command channel, forward to a single
  app-scoped player handle, and let the service observe a `StateFlow` for notification content
  instead of receiving intent extras. Delete the static listener, the `ACTION_PAUSE`/`ACTION_RESUME`
  loop, and `updatePlaybackServiceNotification()`.
- This is the highest-risk commit in the plan — it is user-visible (lock screen + notification).
  Doing it as its own commit keeps it isolatable.

---

## Phase 4 — ViewModel / state refactor

### T12. Collapse the mirrored playback state  *(refactor #11)*
`ui/LessonViewModel.kt`, `core/PlaybackController.kt`

13 `MutableStateFlow`s, 8 of which merely mirror `PlaybackController`. Replace with one
`PlaybackUiState` data class exposed via `stateIn(viewModelScope, ...)`. This deletes
`playbackCollectJobs` and its manual cancel logic (~80 lines) and removes the "forgot to cancel a
collector" bug class. The UI reads `playbackState.currentIndex` etc. instead of 8 separate flows.

### T13. Collapse the five near-identical seek methods  *(refactor #12)*
`ui/LessonViewModel.kt`

`skipNext`/`skipPrevious`/`skipToStart`/`skipToEnd`/`seekTo` are five copies of the same six
lines. One private `seekTo(index)` with a real bounds check; the other four become one-liners.
`skipToEnd`'s `coerceAtLeast(0)` fake-bounds-check becomes correct for free.

### T14. Delete unreachable `Phase` values  *(polish #19)*
`ui/LessonViewModel.kt`, `MainActivity.kt`

`Phase.SYNTHESIZING` and `Phase.PLAYING` are never assigned anywhere, yet `MainActivity` has two
branches and two status strings for them. Remove both.

---

## Phase 5 — UI

### T15. `AudioPanel`: stop passing 22 parameters  *(refactor #17)*
`MainActivity.kt`

Pass the view state (post-T12 it is one object) instead of 22 positional args. Also fixes
`engineName = viewModel.engineName.collectAsState().value` at line ~160, which is called inside
an argument list rather than at the top of the composable.

### T16. Replace WebView URL polling with the platform callback  *(polish #18)*
`MainActivity.kt`

`SwipeableWebView.startUrlPolling()` polls `webView.url` every 1 s on an unstructured
`CoroutineScope(Dispatchers.Main)` that only stops via `onRelease` (leaks if the activity is
killed). `WebViewClient.doUpdateVisitedHistory` already delivers URL changes. Replace the poller.

### T17. Defer `POST_NOTIFICATIONS` request  *(polish)*
`MainActivity.kt`

Currently prompts on launch before the user knows why. Request on first Play instead.

---

## Phase 6 — Small cleanups

### T18. `ChapterCache`: drop the vestigial `chapter` parameter  *(polish)*
`core/ChapterCache.kt`, `ui/LessonViewModel.kt`, test

The `chapter: Int` param is **always passed `0`** — the chapter is already baked into the
`path`-derived filename. The class is also used for three unrelated things (lesson HTML, chapter
HTML, serialized clips). Simplify the signature to a single string key.
**Note:** this changes `ChapterCacheTest` (4 tests call `get/put/contains` with `(path, chapter)`);
I will update the tests to match, keeping their intent identical.

### T19. Move resume-prefs constants to where the prefs are used  *(polish)*
`core/PlaybackController.kt`, `ui/LessonViewModel.kt`

`PREF_RESUME_INDEX`/`PREF_RESUME_WEEK` live on `PlaybackController` but all prefs logic is in the
ViewModel. Move them.

### T20. Fix "Clear All Cached Audio" re-fetching everything  *(polish)*
`ui/LessonViewModel.kt`

`clearAllAudio()` wipes audio then immediately calls `prepare()`, which re-fetches lesson HTML
and chapters from the network — probably not what "clear cached audio" means. Clear audio only.

### T21. README accuracy  *(docs)*
`README.md`

Correct the TTS engine table to match reality (after T7's decision), and refresh the file tree /
data-flow diagram for whatever T12 and T18 change.

---

## Verification (after every commit)

1. `gradle_build("app:testDebugUnitTest")` — must stay at ≥43 passing.
2. `gradle_build("app:assembleDebug")` — must compile.
3. `git commit` with a message naming the issue fixed.

I will **not** run the app on a device unless you ask; the UI-risky commits (T11, T12, T15, T16)
are flagged above so you can test those specifically.

---

## Open questions (answer whenever, I'll proceed on the rest)

1. **T7 — Kokoro:** wire it up, delete it, or just fix the README? (Assets aren't on disk, so
   wiring it up needs a ~150 MB download.)
2. **T11 scope:** the notification rewrite is the riskiest change here. Do you want the full
   single-channel design, or the minimal version (just call `updatePlaybackInfo` directly and
   delete the dead method) now, with the full rewrite later?
3. **T6 — ML Kit audio format:** the 16-bit/24 kHz assumption is unverified. I can add a
   duration-sanity check that logs a loud warning, but confirming it for real needs a device run.
   Do you have a device with ML Kit GenAI available (Pixel 8+ / Galaxy S25+) I could test on?

## Notes / things I'd need from you

- **No raw HTML needed for this plan.** It touches no parsing logic — `LessonExtractor`,
  `CitationParser`, and `ScriptureRepository` are untouched. The existing fixtures
  (`ot-2026-week01.html`, `scriptures-ot-isa-7.html`, `ot-2026-week03-intro.html`) cover the
  tests I'm adding.
- If you later want me to touch `LessonExtractor`'s `div.body-block` intro logic or the
  `p.verse[data-eng-ref]` selector, that's when I'd want a fresh page capture.
