# Script build flow: pre-refactor vs current

Traced by comparing `5ec5345` (initial commit, before the AI refactor) against
HEAD, per request. `LessonExtractor` is **byte-identical** between the two, so
section extraction is not where either bug lives. The difference is entirely in
`ScriptBuilder.build`.

## The two flows side by side

### Pre-refactor (`5ec5345`)

```
for each section:
    add heading
    if heading == "Introduction":
        addProse(stripParentheticalCitations(body))   // default onlyAfterQuote = true
        continue

    cursor = 0
    for each citation from CitationParser.findCitations(body):
        addProse(body[cursor .. citation.start])      // prose before it
        cursor = citation.endIndex

        if chapter not already played:
            deferredCitations.add(citation)
            add(announcementFor(citation))            // announced INLINE, mid-prose

    addProse(body[cursor ..])

    flush deferredCitations at END of section:
        add("Reading scripture referenced in this section.")
        for each: add(announcement); add(each verse)
        playedChapters.add(chapterKey)
```

Key properties:

- **Every** citation is deferred, verse-specific or whole-chapter.
- `playedChapters` spans the whole **lesson**.
- The announcement is emitted **inline** (mid-prose) AND again in the flush, so
  each reference is announced twice.

### Current (HEAD)

```
for each section:
    playedChapters = mutableSetOf()                   // per SECTION now
    add heading
    if heading == "Introduction":
        addProse(stripParentheticalCitations(body, onlyAfterQuote = false))
        continue

    body = stripParentheticalCitations(section.bodyText)   // quote-attached only
    keptParentheticals = findParentheticalSpans(body)

    cursor = 0
    for each citation from CitationParser.findCitations(body):
        skip if inside a kept parenthetical

        addProse(body[cursor .. citation.start])
        cursor = citation.endIndex

        if citation.verses == null:                  // WHOLE CHAPTER
            if not played: deferredCitations.add(citation)
            continue                                 // NO inline announcement

        else:                                        // VERSE-SPECIFIC
            add(announcementFor(citation))           // inline
            add(each verse)                          // inline, immediately

    addProse(body[cursor ..])

    flush deferredCitations:
        add("Reading scripture referenced in this section.")
        for each: add(announcement); add(each verse)
```

## Bug 1: "reads the whole chapter then stops until the first whole-chapter reference"

This is the **deferred whole-chapter branch**, and the two versions differ in
exactly one way that matters.

Pre-refactor announced a whole-chapter citation **inline** as well as in the
flush. Current emits **nothing** inline for one:

```kotlin
if (citation.verses == null) {
    if (...) { deferredCitations.add(citation) }
    continue            // <- no add(announcement) here
}
```

The comment justifies it ("announcing here too read every whole-chapter
reference twice"), and that was true of the old code - but the old code's inline
announcement was the *only* mid-prose signal that a reference existed. Removing
it leaves the prose running straight past the reference with no indication, and
the verses arriving later in a block at the end of the section.

That matches the report: the lesson prose plays, then scripture appears as a
block, and the listener gets no inline cue at the point of reference.

**This is a design question, not a defect I can fix by inspection.** Two
readings of "correct":

- (a) announce inline, read verses inline (like verse-specific citations), or
- (b) announce inline as a cue, but read the verses in the end-of-section block.

The current code is neither. It is (b)'s placement with (a)'s announcement
deleted.

## Bug 2: parenthetical references without a leading quote are skipped

Two mechanisms, both load-bearing:

1. `stripParentheticalCitations(body)` is called with the **default**
   `onlyAfterQuote = true`, so a `(Isaiah 7:14)` not preceded by a `"` is left in
   the text.
2. `findParentheticalSpans(body)` then marks those spans, and the citation loop
   **skips** any citation inside one:

```kotlin
if (keptParentheticals.any { it.first <= citation.startIndex && citation.endIndex <= it.last }) {
    continue
}
```

So the citation is never spliced - it stays as literal prose. The listener hears
the reference read as ordinary words ("open parenthesis Isaiah seven colon
fourteen close parenthesis") rather than as an announced scripture with its
verses.

Note the Introduction already passes `onlyAfterQuote = false`, which is the
opposite of what was asked for there - the intro suppresses everything.

**Requested change:** always read parenthetical citations except in the
Introduction. That means the `keptParentheticals` skip should not apply outside
the intro, and the intro keeps its current suppression.

## What is NOT the cause

- `LessonExtractor` - identical to the initial commit.
- `CitationParser` - the user's read is correct; the changes since were to book
  table entries (JS-H added, the JS-M separator fixed), not to how citations are
  located or spanned.
- `ScriptureRepository` - the `data-eng-ref` / `id="pN"` fix addressed D&C
  returning zero verses; unrelated to ordering or parentheticals.
