# Come Follow Reed

An Android app that reads [Come, Follow Me](https://www.churchofjesuschrist.org/study/general-conference/2026/04/come-follow-me) lessons aloud using on-device text-to-speech, with scripture references automatically expanded and read inline.

As a disclaimer this entire project was coded almost exclusively by Qwen4-35b-a3b-Q6
It was done as an experiment to see how effective the model is, and also to build the app for me to use with minimal effort.
The software is provided as is with absolutely no warranty, if you use it and it breaks something it's on you. 

## Features

- **Weekly lesson playback**: Fetches the current week's Come, Follow Me lesson and converts it to an audio script
- **Scripture expansion**: Detects scripture citations in lesson text, fetches the actual verses, and reads them aloud
- **Deferred scripture reading**: Citations are announced inline ("Read Genesis chapter 1, verses 1 through 25.") but the verse text plays at the end of each section for a natural listening flow
- **Multiple TTS engines**: Supports ML Kit GenAI TTS (on-device Gemini Nano) with Kitten TTS (on-device ONNX) as fallback
- **Background playback**: Foreground service with media notification controls (play/pause/skip)
- **Resume support**: Remembers your position across app restarts
- **Offline scripture cache**: Fetched verses are cached locally for offline use
- **Side panel browser**: Built-in WebView for reading linked articles within the lesson

## First run: expect a long silence

On a cold start the app builds the whole audio script before it can play a single
clip: it fetches the lesson, parses it, then fetches **every scripture chapter the
lesson cites** from churchofjesuschrist.org and reads the verses out of them. On a
first run that is a dozen or more network round trips, and the player sits quiet
and empty for the whole of it.

The spinner and the "Building script..." status line are live during this, so the
app is not hung - it is fetching. It only happens once per week per builder
version; after that the script is cached and playback starts immediately.

**Recommended: press "Prepare All Audio" before you want to listen.** It
pre-synthesizes every clip for the selected voice into a foreground service, so
the first play starts at once and the whole lesson then works offline. Prepare
All is the slow part; doing it deliberately beats discovering it on play.

Two things that also matter on a first run:

- The TTS engine has to be created before anything can be spoken, and on some
  devices that downloads a voice. That is part of the same silent gap.
- A scripture fetch that fails **fails the build** rather than silently skipping
  the verse, so a bad connection produces an error instead of a lesson that reads
  less than it should. Retry once the connection is back.

## Architecture

```
app/src/main/java/com/comefollowreed/
├── MainActivity.kt              # Compose UI, player controls, settings
├── ComeFollowReedApp.kt         # Application class
├── core/
│   ├── LessonExtractor.kt       # Parses CFM HTML into structured sections
│   ├── ScriptBuilder.kt         # Builds ordered clip list from lesson + citations
│   ├── CitationParser.kt        # Finds scripture references in prose text
│   ├── ScriptureRepository.kt   # Fetches verse text from churchofjesuschrist.org
│   ├── ChapterCache.kt          # Caches fetched chapters to disk
│   ├── PlaybackController.kt    # Drives clip-by-clause AudioTrack playback
│   ├── AudioStore.kt            # Persists rendered PCM clips to disk
│   ├── ComeFollowMeSchedule.kt  # Maps dates to CFM week URLs
│   ├── KittenTts.kt             # Kitten TTS engine (sherpa-onnx)
│   ├── MlKitTts.kt              # Google ML Kit TTS fallback
│   └── TtsEngine.kt             # TTS engine interface
├── service/
│   ├── PlaybackService.kt       # Foreground service for audio playback
│   └── PrepareService.kt        # Foreground service for batch audio preparation
└── ui/
    └── LessonViewModel.kt       # ViewModel: state management, orchestration
```

## Key Design Decisions

### Scripture Deferral
When a citation is found in lesson prose:
1. The **announcement** plays inline ("Read Genesis chapter 1, verses 1 through 25.")
2. The **verse text** is deferred to the end of the current `<h3>` section
3. At section end, a notice plays ("Reading scripture referenced in this section.") followed by all deferred verses
4. Each chapter is only read once per lesson (deduped globally)

### Introduction Sections
The introductory paragraph(s) before the first `<h3>` are extracted from `<div class="body-block">` elements and read as prose only — all parenthetical citations are stripped.

### Playback Generation Counter
`PlaybackController` uses a monotonically increasing `generation` counter to prevent race conditions during seek/skip operations. Each `playFrom()` loop captures its generation at entry and bails if a newer seek has occurred, eliminating the need for fragile `stopped` flag timing.

## Setup

After cloning, download the excluded binary dependencies:

```bash
./setup-binaries.sh
```

This fetches:
- **sherpa-onnx** native libraries (~68MB) from the [GitHub release](https://github.com/k2-fsa/sherpa-onnx/releases)
- **Kitten TTS nano 0.8 FP32** model (~29MB) from [Hugging Face](https://huggingface.co/KittenML/kitten-tts-nano-0.8-fp32)

## Building

```bash
./gradlew assembleDebug
```

Requires:
- Android SDK 37 (compileSdk)
- Min SDK 26 (Android 8.0)
- NDK for sherpa-onnx native libraries (arm64-v8a, x86_64)

## Testing

```bash
./gradlew testDebugUnitTest
```

Unit tests run against captured HTML fixtures with no network required.

Test coverage includes:
- `CitationParserTest` — scripture reference detection across all 84 books
- `ScriptBuilderTest` — clip ordering, deferral, deduplication
- `LessonExtractorTest` — HTML parsing, intro extraction, section grouping
- `ChapterCacheTest` — disk cache read/write/eviction
- `ScriptureRepositoryTest` — URL construction and response parsing
- `ComeFollowMeScheduleTest` — date-to-week mapping

## TTS Engines

| Engine | Backend | Pros | Cons |
|--------|---------|------|------|
| ML Kit GenAI TTS | Google Play Services / AICore | Natural quality, ~50x faster than realtime | Requires a supported device (Pixel 8+, Galaxy S25+) |
| Kitten TTS | sherpa-onnx (ONNX) | Fast, offline, small model | Robotic quality |

Engines are selected at runtime: ML Kit is tried first, and Kitten is the
fallback when it is unavailable. Voice preferences are persisted in
SharedPreferences.

## Data Flow

```
CFM Website HTML
    │
    ▼
LessonExtractor ──► Lesson(title, dateRange, sections[])
    │
    ▼
ScriptBuilder ──► List<Clip>(text, isScripture, citation)
    │                    │
    │    CitationParser  │  finds references in prose
    │    ScriptureRepo   │  fetches verse text
    │    ChapterCache    │  caches chapters to disk
    │                    │
    ▼
PlaybackController ──► AudioTrack (clip-by-clip)
    │
    ▼
AudioStore ──► PCM files on disk (cached per voice)
```

## Dependencies

- Jetpack Compose (Material 3)
- Jsoup (HTML parsing)
- Sherpa-Onnx v1.12.1 (Kitten TTS via JNI)
- ONNX Runtime (bundled with sherpa-onnx)
- Google ML Kit TTS (fallback)
- Kotlin Coroutines + StateFlow

## License

Private project. Not affiliated with The Church of Jesus Christ of Latter-day Saints.

The Kitten TTS model is licensed under its own terms — see `app/src/main/assets/kitten/LICENSE`.
The sherpa-onnx libraries are licensed under the ISC License (see upstream repo).
