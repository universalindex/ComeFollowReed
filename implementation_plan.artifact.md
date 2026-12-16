# Playback correctness: plan

## Status

Committed this session, none verified on a device:

- `c7e316d` audio cache keyed by text (was index); cache-status UI; progress broadcast
- `ec50da2` prepareAll no longer latches if the service fails to start
- `5c26e86` stale prepare state; leaked collectors
- `73a5471` seek re-attaches the controller; whole-chapter no longer announced twice
- `b3e28ad` **script cache format bumped to v4** — the fix for the double read
- *(this commit)* stop the outgoing controller; remove debug logs

109 unit tests pass.

## Confirmed by user: the intended citation split is correct

- Whole **chapter** → plays at the **end of the section**
- Specific **verses** → splice **inline**, mid-prose

That is intended design, not a defect to redesign. The earlier "Task 5 — decide what to
do about the deferral design" is closed.

---

## Task 0 — Double read: the script cache was never invalidated

**Top priority. Supersedes the "stale build" theory below.**

### Root cause

`ClipSerializer.FORMAT` was still `cfmc-clips-v3` after `73a5471` changed the clip list.
That commit removed the inline whole-chapter announcement, which changes both the count
and the order of clips — but the format string was never bumped. The cache is keyed only
on `weekId` and replayed **verbatim**, so the old v3 script — with its duplicate
announcement — was served straight from disk.

The file's own KDoc states the rule that was broken:

> The version must be bumped whenever the clip list's ORDER or CONTENT changes, not only
> when the encoding does.

### Fix applied — `b3e28ad`

`FORMAT` bumped to `cfmc-clips-v4`, committed separately so the change is visible in
history on its own. 109 tests pass.

### What the user's clear-storage test establishes

Clearing cache/storage and reinstalling removed the double read. That **confirms the
cache was the cause** — the v3 blob was being replayed.

It also shows the format check itself works: `deserialize` returns `emptyList()` on a
format mismatch, and the caller guards on `isNotEmpty()`, so a mismatched blob falls
through to a rebuild rather than being mis-parsed. The failure was solely that I never
bumped the version.

### Still unconfirmed

- **Second-read behaviour** — whether the first play through a freshly built script is
  clean end to end. The user cannot confirm this for a while, so it stays open.
- **Verse splicing inline vs whole-chapter deferral** on a real lesson. Unit tests cover
  both rules; a real lesson has not been verified since the fix.

These are the first two items in Task 5 and should be checked before any further work.

### The process failure behind it

I changed clip-list behaviour three times this session and bumped the format once. Two
earlier commits (`bb55bc9`, `6830be7`) changed stripping rules that also reorder clips,
and neither bumped it. The rule is documented and I still missed it, because nothing
enforces it. Task 6 addresses that.

---

## The stale-build theory was wrong — kept for the record

```
APK built:         2026-12-16 00:10:55
73a5471 committed: 2026-12-16 00:13
```

The timestamp gap was real but irrelevant: the app was serving a cached script, not old
code. I stated the double-read fix as done on the strength of unit tests alone and then
inferred the build was stale when the symptom persisted. That inference was wrong, and
the cache was the obvious suspect I had already ruled out in my head.

---

## Task 1 — Two controllers playing at once — FIXED (this commit)

Symptom: pressing play produced **two simultaneous copies** of the audio; pause
silenced only one.

### Root cause (traced, not guessed)

`LessonViewModel.play()` calls `createController()`, which **always constructs a fresh
instance** — and nothing stops the previous one:

```kotlin
fun play() {
    val controller = createController() ?: return   // new instance, old one still running
    attachController(controller)
    controller.start(...)
    startPlaybackService()
}
```

`PlaybackController` owns its own `generation` counter, its own `mutex` and its own
`AudioTrack`. The generation check (`if (gen != generation) return`) only stops a loop
*within the same controller*. A second controller has an independent counter, so its
loop runs in parallel and writes to a second `AudioTrack`.

That also explains the pause observation exactly: `pause()` acts on `activeController`,
which `attachController` has just repointed at the NEW controller. The old one keeps
playing — so pause silences one of the two.

### Why it is reachable

The play button renders in the `else` branch, i.e. whenever state is not
`PLAYING`/`RENDERING`/`PAUSED`. `State.STOPPED` and `State.IDLE` both land there, so
anything that leaves the state at STOPPED — a finished lesson, a stop, an error — leaves
the button live while a controller may still exist. `onPlayPause()` from the
notification/lock screen routes to `pause()`/`resume()`, not `play()`, so the duplicate
comes from the button being pressed while a controller is still alive.

### Fix applied — option 2, not the plan's preferred option 1

The plan preferred reusing the existing controller. That was wrong, and the reason is
in the codebase: `createController()`'s KDoc records that it **used to** cache the
controller and was changed deliberately, because every caller discarded the cache and
left the field pointing at a superseded controller while `pause()`/`resume()`/`stop()`
read that field. Option 1 reintroduces exactly the bug that was already fixed.

So option 2 is implemented instead:

- `play()` and `seekTo()` call `activeController?.stop()` before building a replacement.
- `attachController` logs when it replaces a live controller, so a future leak is
  visible in a bug report rather than as overlapping audio.

`seekTo` had the same flaw and is fixed with it.

### Verification — pending on device

Press play twice (fast double-tap, and play → stop → play). Exactly one stream. Pause
silences all of it. See Task 5.

---

## Task 2 — Give PlaybackController a test seam

The one component with real concurrency and **zero tests**. Task 1 is the proof of why:
a two-instance bug is invisible to the current suite and trivial to miss again.

`start`/`pause`/`resume`/`stop`/`seekTo` depend on `AudioTrack` and `android.util.Log`.
Extract the decision logic — which index is next, what state follows which call, how the
generation counter fences superseded loops — behind an interface drivable without
Android, and cover:

- two `start()` calls on one controller (only the newer loop survives)
- pause during synthesis, then resume
- `seekTo` while playing
- `stop()` mid-clip

## Task 3 — Remove the leftover debug logs — DONE (this commit)

There were three, not two as the plan said: `start()`, `playFrom()` and `playSamples()`.
All three removed. `playSamples` fired once per clip and logged the clip duration, so it
was the noisiest of the three.

## Task 4 — Audit the remaining state transitions

The recurring shape this session is *state set on one path, never cleared or
re-established on another*. Four instances found; three were mine.

- `PlaybackController`: `RENDERING`/`PLAYING`/`PAUSED`/`STOPPED` plus `generation`;
  check every early-return leaves state consistent.
- `PrepareService`: `activeJobs` — a job removed in `finally` while
  `activeJobs.none { it.value.isActive }` still reports busy.
- `LessonViewModel`: `_currentClip` vs `_totalClips` after a week switch mid-playback.
- `LessonViewModel`: every path that sets `activeController` — Task 1 is one of these.

## Task 5 — Device verification (user is the only oracle)

Requires a build carrying the v4 format bump. The user has already confirmed, after
clearing storage, that the double read is gone — that is the one item closed.

**Blocked on the user, in priority order:**

1. **Second read through a freshly built script** — the user cannot check this for a
   while. Until it is confirmed, Task 0 is not fully verified and nothing downstream of
   it should be treated as settled.
2. **Verse splicing inline vs whole-chapter deferral** on a real lesson. Both rules are
   covered by unit tests; neither has been confirmed on a real lesson since the fix.
3. Press play twice → one stream, not two *(validates Task 1)*
4. Pause silences everything *(validates Task 1)*
5. Skip advances the audio, not just the number
6. Progress bar moves; cache status accurate after a fresh install

Items 1 and 2 gate the rest: if either is wrong, the plan needs revisiting before
Tasks 2-6 are worth doing.

---

## Task 6 — Make the script cache version structural, not remembered

The format check works — it failed only because I did not bump it. So this is not a
correctness gap in the mechanism, it is a gap in enforcement: the rule lives in a KDoc
and I broke it twice in one session.

Two options:

1. **Derive the key from the clip list** — hash the serialized clip texts into the cache
   key, mirroring the audio-cache fix in `c7e316d`. A changed script misses the cache
   automatically. Makes the class of bug impossible, and uses a pattern already reviewed
   and working in this codebase.
2. **Add a test** asserting a script whose clip count changed is not served from a cache
   written for the old shape, so a missed bump fails CI rather than a device.

Option 1 is preferred and is a small change, but it is worth stating the tradeoff
plainly: it costs a hash per prepare and makes the cache slightly less inspectable on
disk. If you would rather keep the explicit version string, option 2 is the honest
minimum — it does not prevent the mistake, it just makes it loud.

**This is the lowest-priority task in the plan.** Tasks 0, 1 and 5 are the ones that
affect what you actually hear.

---

## Out of scope

WebView lesson rendering, TTS engine selection / voice loading, `ComeFollowMeSchedule`.