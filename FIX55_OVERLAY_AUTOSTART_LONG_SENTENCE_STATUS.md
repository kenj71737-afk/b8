# FIX55 — Overlay Auto-Start in Browser Mode, Long-Sentence Cap (v1.2.34)

## What this fixes

FIX54 fixed the deaf VAD, the silence-chunk bursts and the
accumulating bubble, and the emulator test (08/12, MEmu 9.5.9.0,
MEmu-Android12, VB-Cable loopback, CCTV 《新闻联播》20261206)
passed. Two items were left open in the FIX54 report:

### Item 1 — the subtitle bubble does not auto-appear in browser mode

Evidence: in the FIX54 test the floating bubble had to be started
manually over adb (`am startservice ...OverlayWidgetService`); it
only auto-started for external-app mode (FIX19). On a real phone
there is no adb, so a browser-mode session shows no floating
subtitles unless the user enabled the widget by hand beforehand.

Investigation: `OverlayWidgetService` is auto-started in exactly
one place — `AudioDubbingForegroundService.startDubbing()`, gated
by `externalAppMode && Settings.canDrawOverlays(...)`. Browser mode
(`externalAppMode=false`) never auto-starts it. `BrowserActivity`
has no subtitle UI of its own, so the floating bubble IS the
subtitle display in browser mode. Manual start/stop lives on the
main screen's "Floating Overlay Widget" card (requests the overlay
permission via system settings when not granted, else toggles
start/stop by `isWidgetActive`). Nothing stopped the overlay when a
session ended: `stopDubbing()` never touched it, so the subtitle
hid (driven by `isDubbingRunning`) but the controller pill
persisted — the FIX54 test had to stop both services over adb to
clean up. Re-starting a running widget is a safe no-op (views
attach once in its `onCreate`; no `onStartCommand` override).

### Item 2 — very long sentences hit the 180-char cap

FIX54 made the bubble show only the current sentence
(`takeCurrentSentence`, reset at sentence terminators), but a
single very long sentence (no terminator for a long stretch) still
hit the 180-char cap in `appendSubtitleText` /
`appendSourceSubtitleText`.

Investigation — what the old cap did: when the sentence exceeded
180 chars it kept the text from the first space at/after
`length-130` (tail ≈125–130 chars). For Chinese (no spaces) that
fell back to `takeLast(130)` — an arbitrary mid-phrase cut. For
Vietnamese it cut at a word boundary but mid-clause. The bubble
also sawtoothed 180 → ~130 chars as the sentence grew. No log line
marked the trim.

## What changed (FIX54 base + this only)

### 1. `AudioDubbingForegroundService.kt` — Item 1

- The auto-start gate drops the `externalAppMode &&` condition:
  the overlay auto-starts at session start in BOTH modes when the
  overlay permission is already granted. When it is not granted
  the session proceeds exactly as before (the user enables the
  widget from the main-screen card, which requests permission);
  a log line records the skip.
- New `@Volatile overlayAutoStartedBySession` flag: set when this
  session starts a widget that was not already running.
  `stopDubbing()` stops the overlay only when the flag is set, so
  stopping the session cleans up the bubble + controller pill,
  while a widget the user started manually from the main screen
  survives the session. This covers ACTION_STOP, the
  MediaProjection `onStop` callback and `onDestroy` (all funnel
  through `stopDubbing()`).
- Guard: the auto-start checks `isDubbingRunning` first, so a
  session stopped before the start coroutine reaches the block
  does not leave an orphan pill.
- Log lines for verification: `FIX55: overlay widget auto-started
  (browser|external mode, session-owned=...)`,
  `FIX55: overlay widget stopped with session`,
  `FIX55: overlay permission not granted — bubble not auto-started`.
- External-app mode auto-show behaviour is unchanged; the only
  change there is that a session-owned pill no longer persists
  after the session ends.

### 2. `DubbingSessionRepository.kt` — Item 2

- New `capLongSentence(sentence, kind)`: when the current
  sentence exceeds the 180-char cap, keep the newest ~150 chars
  cut at the nearest clause boundary (、，,；;：: or space) —
  candidate cut starts keep a tail of 80–180 chars, the one whose
  tail is closest to 150 wins (ties keep the earlier boundary,
  more context). If no clause boundary exists in range, fall back
  to `takeLast(150)`. The visible tail therefore starts at a
  clause and always shows the latest words; the sawtooth shrinks
  from 180→~130 to 180→~150.
- Applied in both `appendSubtitleText` (kind `vi`) and
  `appendSourceSubtitleText` (kind `zh`), replacing the identical
  inline cap blocks. `takeCurrentSentence` (FIX54) is untouched.
- The cap stays 180 chars so the bubble does not grow.
- Log line on trim: `FIX55: long sentence trimmed (vi|zh) OLD ->
  NEW chars — '...'` so the test can verify from logcat.
- No leading "…" truncation marker: `…` is itself a sentence
  terminator in `takeCurrentSentence`, so a stored prefix would
  be stripped (and logged as a new sentence) on the next chunk.
  The clause-boundary tail reads as a natural continuation
  without it.

### 3. `app/build.gradle.kts`

- versionCode 38 → 39, versionName "1.2.33" → **"1.2.34"**.

### Not changed

- No debug-keystore pinning (separate direction the user has not
  chosen): FIX55 is also signed with a throwaway debug keystore
  on the runner, so it cannot install over FIX54 — the emulator
  test uses the root-backup route again (see Verification).
- No change to the system-capture path on a real phone, to the
  model, keys, voice, delay, or translation logic. No code change
  for lip-sync in FIX55 (user instruction 09:22: measure only,
  try existing delay settings, propose code changes for a later
  version if needed).

## Verification

(To be filled after the emulator test: build, install, bubble
auto-show/auto-hide in browser mode, long-sentence trim,
regression checks, and the lip-sync measurement — per-sentence
delay for ≥5 consecutive sentences, the app's auto picture-delay
level vs the measured pipeline delay, and any manual delay level
tried.)
