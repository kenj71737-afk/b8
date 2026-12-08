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

Emulator test 08/12/2026 09:39–09:53 (MEmu 9.5.9.0,
MEmu-Android12, VB-Cable loopback, ALAD browser mode, CCTV
《新闻联播》20261206 `v=N9Ifc6OPvTo`, MIC fallback capture).
Session started via `TransparentCaptureActivity` (the same path
the controller pill uses) with the overlay NOT running beforehand
(verified: no ALAD services), so the auto-show check is clean.
MT5 on the PC was not touched.

### Build & install

- Commit `33590c3f74e7e5c1432f1d30e53dc3cc7e0dbbbb`, tag
  `v1.2.34-fix55`, Actions run 47970788132: "Build APK" success,
  "Create GitHub Release" failure (same as previous FIX runs,
  APK unaffected). Artifact `alad-apks` 16128291343.
- APK: `com.alad.app` versionName 1.2.34, versionCode 39,
  minSdk 29, 57,306,249 bytes, MD5
  `274cba615d3ed3a3f12586596f7a875c` (aapt2-verified).
- Root-backup route: fresh backup of `/data/data/com.alad.app/`
  (12,532,176 bytes, 551 files, DataStore file present by name
  only — contents never read), FIX54 uninstalled, FIX55
  installed (new UID 10087), data restored + chown + restorecon,
  RECORD_AUDIO granted, overlay appop allowed. Settings UI
  confirmed both Gemini key fields still filled, "Đang dùng:
  Key 1" (screenshot 230). Keys intact.

### Item 1 — bubble auto-show / auto-hide in browser mode: PASS

- START NOW tapped 09:39:24; log 09:39:25.122
  `FIX55: overlay widget auto-started (browser mode,
  session-owned=true)`. Screenshot 237 (~4 s later) shows the
  controller pill (red ■) and the "ALAD SUBTITLES" bubble over
  the browser with no manual adb start — the FIX54 manual step
  is gone.
- Session stopped with the pill's ■ button at 09:53:09; log
  09:53:09.298 `FIX55: overlay widget stopped with session`.
  Screenshot 247 shows bubble and pill both gone; `dumpsys
  activity services` shows neither service running (only the
  Chromium sandbox process). No adb cleanup needed.

### Item 2 — long-sentence cap: PASS (observed live)

- One very long sentence grew in the bubble from 09:40:03
  (screenshots 238–240: current sentence only, Chinese source +
  Vietnamese translation, no accumulation across sentences).
- Log 09:44:52.378 `FIX55: long sentence trimmed (vi) 190 ->
  151 chars — 'học nghệ thuật xã hội chủ nghĩa phát triển thịnh
  vượng ở nước ta, năm qua, đã thúc đẩy việc kiên trì đường lối
  của Đảng và Nhà nước, chúng ta cũng phải'`. Screenshot 241
  shows the trimmed tail: newest words visible, readable, not
  stuck, bubble not oversized. Note the cut landed on a space
  mid-phrase ("văn | học nghệ thuật") because that space was
  nearest the ideal 150-char tail; preferring comma boundaries
  over spaces is a possible later refinement. The Chinese side
  stayed under the cap in this session, so the `zh` trim was
  not observed live (same code path).

### Regression checks

- First transcription fast: IN 09:40:02.864 (38.5 s after START
  NOW), OUT 09:40:03.111, voice gate CLOSED 09:40:03.647.
  `setupComplete` 1.3 s after start. MIC fallback, STREAM_MUSIC
  restored to 8/15, VAD threshold 600 — FIX53/FIX54 behaviour
  intact.
- No echo: all 12 input transcriptions are Chinese fragments,
  none Vietnamese. No `Closing: 1008`.
- Voice segments: 13 real-voice gate segments >1 s
  (1.01–2.76 s) following output fragments; 39 additional
  ~0.51 s gate cycles, mostly during the stall below.
- Key rotation: 5-minute rotation fired 09:45:25 (Key 1 → 2,
  quiet moment, by design). See stall below.

### Lip-sync measurement (user instruction 09:22 — measure only)

Method: logcat streamed to file for the whole session (tag
filter, no buffer loss); two 90 s recordings of CABLE Output
(the exact audio the MIC fallback hears) transcribed with
Whisper (zh, segment timestamps); bubble screenshots with video
time. Limitation: the dub voice plays on the voice channel and
cannot be heard or recorded on the PC, so sync is measured from
log gate + bubble against video time, not by ear. Final
by-ear verification needs a real phone.

Fragment timeline (one long passage; IN = input transcription,
OUT = Vietnamese subtitle, gate = dub voice start):

| # | Fragment (zh → vi) | IN | OUT | Voice |
|---|---|---|---|---|
| 1 | 長達38年來 → Suốt 38 năm | 09:40:02.9 | 09:40:03.1 | 09:40:03.6 |
| 2 | 我國推動社會 → qua, việc | 09:40:08.1 | 09:40:08.4 | 09:40:08.6 |
| 3 | 主義廣大文藝 → thúc đẩy nền văn | 09:40:32.6 | 09:40:32.9 | 09:40:33.1 |
| 4 | 繁榮發展 → học nghệ thuật xã hội | 09:40:58.5 | 09:40:58.6 | 09:40:58.8 |
| 5 | 長達38年以來 → chủ nghĩa phát triển thịnh | 09:41:00.9 | 09:41:01.1 | 09:41:01.3 |
| 6 | 推動了要 → vượng ở nước ta, | 09:41:14.0 | 09:41:14.1 | 09:41:14.3 |
| 7 | 堅持廣大 → suốt 38 | 09:42:18.5 | 09:42:18.6 | 09:42:18.8 |
| 8 | 長達38 → năm qua, đã | 09:42:41.0 | 09:42:41.1 | 09:42:41.3 |
| 9 | 年以來在黨和 → thúc đẩy việc kiên trì | 09:42:49.1 | 09:42:49.4 | 09:42:49.3 |
| 10 | 國客回答廣 → đường lối của Đảng | 09:43:01.4 | 09:43:01.6 | 09:43:01.8 |
| 11 | 大文藝 → và Nhà nước, | 09:44:48.3 | 09:44:48.4 | 09:44:48.6 |
| 12 | 我們也要 → chúng ta cũng phải | 09:44:52.2 | 09:44:52.4 | 09:44:52.6 |

Findings:

- IN→OUT latency is only 0.11–0.34 s: translation itself is
  fast once speech is transcribed. The delay is speech→IN.
- Recording 1 (09:41:36–09:43:06, Whisper 37 segments,
  continuous anchor speech) does not contain the bubble
  passage at all — the passage was spoken before the recording
  window, yet its fragments were still arriving at 09:44:52.
  Transcription lag therefore grows progressively to minutes
  on this path; it is not a fixed pipeline delay.
- After 09:44:52 no further IN/OUT fragments arrived for the
  remaining ~8 minutes. Recording 2 (09:47:20–09:48:50,
  Whisper 35 segments) is a different news item entirely while
  the bubble still showed the old sentence (screenshots
  242/243/245). The stall watchdog rotated keys at 09:46:25
  (→ Key 1) and 09:47:25 (→ Key 2) with no recovery; both keys
  stall, so it is not a single-key quota issue.
- Auto picture delay ("Đồng bộ: TỰ ĐỘNG"): 5 s at start →
  14.684 s at 09:39:52 (one burst sample) → 11.279 s at
  09:47:57. Only two samples in 13.75 minutes; the level does
  not track the true (minutes-scale, growing) lag.
- Manual delay tried: 20 s preset at 09:50:50 (screenshot
  244, picture briefly black while the frame buffer rebuilt,
  then held picture at 20 s). Bubble remained stalled; no
  manual level can compensate a minutes-scale lag (max setting
  is 20 s). Restored to TỰ ĐỘNG (11.279 s) before stopping;
  delay state is not persistent across app restarts.
- Conclusion: on the emulator MIC-fallback path the Vietnamese
  voice cannot land on the speaker's mouth — lag grows to
  minutes and then translation stalls. This path differs from
  a real phone (system capture + WebAudio tap feeds Gemini
  continuously; here the VAD send-gate plus half-duplex echo
  gate likely starve the input so Gemini consumes audio slower
  than real time). No code was changed for lip-sync in FIX55,
  per instruction. Proposals for a later version: (a)
  investigate/fix input starvation on the MIC-fallback path;
  (b) auto-delay sampling is too sparse to track lag; (c)
  stall recovery beyond key rotation. By-ear lip-sync
  verification still needs a real phone.

### Cleanup

- PC audio restored and verified in the Sound panel
  (screenshots 251/252): playback default back to Headphones
  (Ready), recording default CABLE Output (unchanged). One
  misclick opened Keyboard Properties during restore; it was
  closed without changing anything.
- Scheduled tasks (logcat stream, recorder) deleted; temp
  files removed from PC and emulator. APK and data backup kept
  in PC Downloads; backup also on the Muse machine and emulator
  sdcard. Emulator left with FIX55 installed, keys intact,
  media volume 8/15, session stopped, delay back to TỰ ĐỘNG.
- Evidence in `~/workspace/alad-memu-test/`: screenshots
  228–252, `fix55-log-final.txt` (167-line extract),
  `alad-fix55-90s.wav` + `alad-fix55-90s-2.wav` with Whisper
  JSON, `alad-backup-fix55-20261208.tar.gz`.
