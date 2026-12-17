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

### The decision

- A **verse** citation (`Isaiah 7:6-14`) is announced and read **inline**, then
  the prose continues.
- A **whole-chapter** citation (`Isaiah 7`, no verse spec) is announced inline as
  a **cue**, but its verses are read in the **end-of-section block**.

### Why it was broken, and why it was hard to see

v4 removed the inline announcement for whole-chapter citations. The stated reason
was real: the pre-refactor code announced inline AND in the flush, so every
chapter was read twice.

But v4 removed **two** things at once - the inline announcement *and* the inline
verses - and only the verses were the duplicate. Deleting the announcement too
left the prose running straight past the reference with no indication that one
existed, and the verses turning up later in a block the listener cannot connect
to anything.

That is the whole of bug 1. The fix is to put the announcement back without
putting the verses back, which is why the flush block now emits **verses only**.

The trap is that "announced exactly once" is satisfied by either placement, so a
test asserting only the count passes against both the broken and fixed builds.
The test has to assert *where* the single announcement is: before the flush
marker, not after it.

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

**Resolved:** parenthetical citations are now spliced and read everywhere except
the Introduction. Removing the skip required cleaning the wrapping parens - the
slice trims a trailing `(` before the citation and skips the matching `)` after
it - otherwise the prose is cut at the paren and leaves `"... testified ("` as a
clip. `findParentheticalSpans` is deleted; nothing referenced it.

## What is NOT the cause

- `LessonExtractor` - identical to the initial commit.
- `CitationParser` - the user's read is correct; the changes since were to book
  table entries (JS-H added, the JS-M separator fixed), not to how citations are
  located or spanned.
- `ScriptureRepository` - the `data-eng-ref` / `id="pN"` fix addressed D&C
  returning zero verses; unrelated to ordering or parentheticals.
