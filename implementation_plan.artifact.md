# Implementation Plan: Bottom Sheet UI + URL Scanning + TTS Fixes

## Tasks

### T1. ScriptBuilder: discard meaningless chunks
- In `ScriptBuilder.add()`, drop clips whose trimmed text contains no letters/digits (fixes lone "?" chunks).

### T2. TTS normalization: numerals, ordinals, plurals/possessives, Dallin
- Spell out ordinals (1st, 2nd, 3rd, Nth) in `KokoroTts.normalizeForSpeech()`.
- Add plural/possessive entries for BoM names + "Dallin" to `PHONETIC_MAP`.

### T3. ViewModel: instant text on skip, week restarts at 0, skip-to-start/end, URL-change hook
- `seekTo`/`skipNext`/`skipPrevious` set `_currentClipText` immediately.
- `resetForNewWeek()` clears the saved resume index so playback starts at clip 0.
- Add `skipToStart()`, `skipToEnd()`.
- Add `onLessonUrlChanged(date)` used by WebView URL polling.

### T4. WebView: swipe gestures + URL polling
- Custom `SwipeableWebView` (onTouchEvent swipe detection) → prev/next week; remove WeekNavBar buttons.
- Poll `webView.url` every ~1s; if it parses to a different date, trigger `onLessonUrlChanged`.

### T5. Bottom sheet UI redesign
- Replace Card overlay with a draggable bottom sheet (collapsed: text, progress, skip-1-clip chevrons, skip-start/end, centered play/pause; expanded via swipe up: voice picker + prepare audio).

### T6. Build + unit tests green.
