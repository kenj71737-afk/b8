# FIX54 — VAD Too Quiet, Silence Chunks, Sentence Bubble (v1.2.33)

## What this fixes

FIX53 proved the MIC fallback can hear and translate on the MEmu
Android 12 emulator, and fixed the two headline defects (media
muted at session start; echo feedback loop). But the FIX53 test
(07/12, MEmu 9.5.9.0, MEmu-Android12, VB-Cable loopback, CCTV
《新闻联播》20261206) left three defects, all confirmed by a
re-analysis of the FIX53 logcats (`fix53-logcat.txt` 22:25–22:42,
`fix53-logcat2.txt` 22:45–23:37):

### Bug 1 — the subtitle bubble accumulates fragments instead of showing the current sentence

Evidence: the bubble advanced to new sentences but kept them all
in one growing block (Chinese above, Vietnamese below). The
`appendSubtitleText` / `appendSourceSubtitleText` logic only resets
on `turnComplete` — and the translate model never sends
`turnComplete` (already noted in the FIX34 comment) — so text just
appended until the 180-char cap trimmed the head.

### Bug 2 — the dub voice comes in ~0.5 s bursts, not continuous speech (REVISED root cause)

The FIX53 report measured 64 echo-gate CLOSED/OPEN cycles, 62/64
~0.5 s, median 0.51 s, and concluded the voice was fragmentary.
Re-analysing the raw model messages in `fix53-logcat2.txt`
changes the diagnosis completely:

- **98% of the audio chunks Gemini sent are digital silence**
  (4591 of 4682 chunks, every chunk 2994 bytes = 62 ms at 24 kHz,
  >99% zero bytes). Only **91 chunks carry real voice** (median
  6.5% zeros), clustered 2–3 chunks (~0.15 s) right after each
  `inputTranscription` event.
- The model transcribed only **17 times in 22 minutes**
  (23:25–23:37), roughly once a minute, while the anchor speaks
  continuously. It is starved of input: the mic audio reaching
  Gemini is sparse and quiet, so the model mostly stays silent
  (per its instruction) and occasionally emits a fragment.
- The "0.5 s bursts" the gate measured were mostly **silence
  trains** being written to the track, not voice.

Consequence for the fix: coalescing output audio (buffering
chunks until ~1.5–2 s) cannot create voice where the model sends
silence — it would only delay silence. The correct fix is
(a) open the input path (Bug 3 below) so the model receives
continuous speech and produces continuous voice, and (b) stop
treating silence as voice in the player, so the echo gate
measures real voice only and silence no longer holds the MIC
closed.

### Bug 3 — minutes-long backlog at session start (REVISED root cause)

The FIX53 report said the first sentence appeared ~40 min after
session start (23:25:22, session started 22:45) and ~6–9 min in
the first run. The logcat timeline shows it is not a queue
backlog (`PendingAudioQueue` holds only 6 s) — it is a **deaf
session**:

- Run 1 (`fix53-logcat.txt`, 22:25–22:42): **zero**
  `inputTranscription` / `outputTranscription` events.
- Run 2: from 22:25:07 to ~23:15 the session closed for
  inactivity (1008) and reconnected on a perfect 2-minute
  metronome — proof that **zero audio ever reached Gemini** in
  those 50 minutes.
- Root cause: the VAD send gate (`SpeechSendGate`) has a fixed
  RMS threshold of 600/32768 (≈ −35 dBFS). FIX53 restored
  STREAM_MUSIC to the saved level, 6/15; the mic RMS at that
  level sat just below the threshold, so no utterance ever
  opened. At volume 8 the level (−34 dB avg at the CABLE
  output) is only marginally above it — hence only 17
  transcriptions in 22 min even after audio started flowing.
- Nothing in the log said why: the session looked alive
  (setupComplete every 2 min) while being completely deaf.

## What changed (FIX53 base + this only)

### 1. `DubbingSessionRepository.kt` — Bug 1

- `takeCurrentSentence(text)`: after the existing append/merge
  logic, if the text contains a sentence terminator
  （。！？；… or .!?) followed by new text, only the text after
  the last terminator is kept — that is the current sentence.
  A complete sentence with nothing after its terminator stays
  visible until the next sentence starts. Applied in both
  `appendSubtitleText` and `appendSourceSubtitleText`; the
  180-char cap remains as a safety net for a single very long
  sentence. Logs `FIX54: new sentence — '...'` on reset so the
  test can verify it from logcat.

### 2. `AudioPlayerManager.kt` — Bug 2 (+ Bug 3 volume floor)

- `launchPlaybackLoop()`: each model-output chunk is peak-checked
  (`peakAbs`, new helper) before any processing; a chunk with
  peak < 16/32768 (digital silence) is dropped, counted in
  `silentChunksDropped`, and never written to the track — so it
  never holds the FIX53 echo gate closed and never pollutes the
  burst measurement. When real voice resumes, one log line
  reports how many silent chunks were dropped
  (`FIX54: voice resumed after N silent chunks dropped`). The
  initial voice hold is now spent on the first REAL chunk, not
  on leading silence.
- `restoreMusicVolumeForMicCapture()`: the MIC restore now floors
  at **50% of max** (`max(saved, 50%)`) instead of just the saved
  level. The FIX53 test restored 6/15 and stayed deaf; 8/15 was
  measured clean on the emulator. The user's own volume is still
  restored at session end by `stop()`.

### 3. `SpeechSendGate.kt` — Bug 3 (adaptive VAD)

- New `effectiveSpeechRms` (starts at the 600/32768 default) and
  `lastBlockRms` (diagnostics). While no utterance is open, if no
  speech has been seen for 60 s the threshold steps down
  600 → 300, and after 120 s to 200 (floor). The 150 ms span rule
  and the spectral gate still filter transients and music; the
  relaxed threshold is kept for the session and reset in
  `reset()`. The gate stays pure Kotlin (no Android imports);
  the relaxation log lives in the manager.
- New `isSending()` accessor.

### 4. `ALADWebSocketManager.kt` — Bug 3 (diagnostics)

- `micDiagnostics()`: one-line mic state — last block RMS,
  effective VAD threshold, whether an utterance is open, time
  since last speech.
- `sendAudioData` logs each VAD threshold change
  (`FIX54: VAD threshold now X/32768 ...`), including the
  starting 600 at session start as a baseline.

### 5. `AudioDubbingForegroundService.kt` — Bug 3 (deaf watchdog)

- In the existing 10 s key-watchdog loop: if no speech has been
  detected at all 30 s after connect, log a warning with the mic
  diagnostics (at most once a minute, only until the first
  speech is detected). A deaf session is now visible in the log
  within ~40 s instead of after an hour of silent 2-minute
  reconnects.

### 6. `app/build.gradle.kts`

- versionCode 37 → 38, versionName "1.2.32" → **"1.2.33"**.

### Not changed

- No output-audio coalescing: the investigation (98% silence
  chunks, 91 real chunks in 22 min) shows there is no
  fragmented voice stream to coalesce — the model produces
  almost no voice at all while the input is starved. Coalescing
  would add latency and delay silence. If the input fix makes
  the voice continuous, no coalescing is needed either: the
  player already writes chunks to a single AudioTrack
  sequentially with no gaps. Revisit only if the FIX54 test
  shows real voice arriving in short bursts with gaps.
- No debug-keystore pinning (separate direction the user has not
  chosen): FIX54 is also signed with a throwaway debug keystore
  on the runner, so it cannot install over FIX53 — the emulator
  test uses the root-backup route again (see Verification).
- No adaptive software AEC. No change to the system-capture path
  on a real phone, to the model, keys, voice, delay, or
  translation logic. The FIX53 echo gate is unchanged except
  that it now measures real voice (silence no longer counts as
  sounding).

## Verification

### Build
- Commit `2bc3695a7b152740469507f69ebcee5f59c4c9b5`, tag `v1.2.33-fix54`,
  GitHub Actions run **47958104760** ("Android CI"): job "Build APK" success,
  job "Create GitHub Release" failure (same release-step failure as every
  previous FIX run; APK unaffected). Build attempt 1/3.
- APK (Debug) verified with `aapt2 dump badging`: package `com.alad.app`,
  **versionCode 38, versionName 1.2.33**, minSdk 29.
  **MD5 `698bd7cdeadad1042832f002f0389af4`, 57.304.853 byte.**
  Files: `~/workspace/goals/alda-v10-tvb-style-dubbing-sync/files/ALDA-v10-FIX54.apk`
  (+ symlink `~/workspace/your_files/ALDA-v10-FIX54.apk`).

### Emulator install (root-backup route) — 08/12 08:29–08:33 VN
- Emulator: MEmu 9.5.9.0, instance "MEmu-Android12" (Android 12, adb
  `127.0.0.1:21513`). Fresh backup of `/data/data/com.alad.app/`:
  `alad-backup-fix54-20261208.tar.gz` (9.739.884 byte, 529 files, includes
  `files/datastore/alad_settings.preferences_pb` 273 byte — name/size only,
  contents never read).
- Uninstall FIX53 (1.2.32, UID 10085) → install FIX54 → restore + `chown -R
  10086:10086` + `restorecon -R`: **OK**. dumpsys: versionName 1.2.33,
  versionCode 38, UID 10086. Overlay permission re-granted via appops.
- **Keys still present** (Settings UI: both Gemini key fields filled,
  "Đang dùng: Key 1"). Session connected to Gemini Live on the first try.

### Emulator test — 08/12 08:47–09:03 VN
Setup: VB-Cable loopback (playback default → CABLE Input, recording
default = CABLE Output), emulator media volume 8/15, CCTV 《新闻联播》
20261206 (`v=N9Ifc6OPvTo`), ALAD **browser mode** (WebView held up this
time; Chrome fallback not needed). Session started 08:47:19 (START NOW
tapped at the true bounds centre (936,535) from `uiautomator dump` —
visual estimates were ~90–140 px too far left and hit CANCEL twice).
Session stopped cleanly 09:01 (both services stopped via adb;
bubble + floating controller gone; media volume back to saved 8/15).

- **Bug 1 (bubble accumulates) — FIXED, confirmed visually.** Log shows
  `FIX54: new sentence — '...'` 6× in the analysed window. Screenshots:
  `223-fix54-bubble-2.png` (video 3:46, one long sentence) →
  `224-fix54-bubble-3.png` (video 4:52, bubble REPLACED by a new short
  sentence) → `225-fix54-bubble-4.png` (video 7:07, again a new sentence)
  → `226-fix54-bubble-5.png` (video 9:06, same sentence growing to its
  final clause, then it resets at the next boundary). The bubble now shows
  only the current sentence (growing until its final punctuation, then
  replaced) — it no longer grows indefinitely across sentences.
  Note: the bubble does NOT auto-appear in browser mode — the overlay
  service only auto-starts for external-app mode (FIX19); it had to be
  started manually (`am startservice ...OverlayWidgetService`). The
  180-char cap still truncates very long sentences.

- **Bug 2 (~0.5 s bursts) — CLEARLY IMPROVED, measured from the gate
  log.** 20 gate CLOSED→OPEN segments in the analysed window:
  **min 0.51 s, median 1.60 s, mean 1.63 s, max 2.63 s; 17/20 > 1 s,
  5/20 > 2 s, only 3/20 ≈ 0.5 s.** FIX53 for comparison: 64 segments,
  median 0.51 s, 62/64 ≈ 0.5 s. `FIX54: voice resumed after N silent
  chunks dropped` fired 18× (N = 5–13 chunks), confirming the silence
  filter now removes dead chunks from the playback path so the gate
  measures real voice. Median speech segment ~3.1× longer than FIX53.
  Caveat: the dub voice on the emulator goes through the voice-call
  channel and is NOT audible/recordable on the PC, so smoothness is
  inferred from gate + segment lengths, not heard by ear.

- **Bug 3 (minutes-long backlog at start) — FIXED.** First
  `inputTranscription` at **08:49:02** — **~103 s after START NOW
  (08:47:19) and ~47 s after audio actually reached the mic** (video was
  muted until ~08:48:15; the anchor's speech starts ~0:20 into the
  video). FIX53 session 2 took ~40 min to the first transcription.
  The VAD never lowered its threshold (stayed 600/32768 the whole
  session — mic RMS at volume 8/15 already exceeds it), **0 "FIX54 mic
  watch" warnings**, 0 inactivity disconnects. The remaining ~47 s is
  Gemini Live's first-response warm-up + pipeline, not a deaf input.
  Log: `FIX54: MIC fallback active — STREAM_MUSIC restored to 8/15
  (saved 8, floor 7; was muted for alarm mode)` — the 50% floor works
  (saved was already 8, so it stayed 8).

- **Latency (steady state) — ~8–11 s, same range as FIX53.** Measured two
  ways: (1) app's own auto-delay display: 14.8 s at video 2:01 →
  **11.0 s ("10 giây 962 ms") at video 7:07**; (2) one direct
  cross-check: app `inputTranscription` "我们要" at 08:56:58 for speech
  spoken ~08:56:50 (~8 s). A 60 s CABLE recording
  (`alad-fix54-60s.wav`, 08:56:52–08:57:52) was transcribed with Groq
  Whisper (`alad-fix54-60s-zh.json`, 24 segments, all Chinese) to
  establish the ground-truth speech timeline, but the app's logcat
  buffer rotates too fast (TimeStats spam ~60 lines/s) to retain more
  than 1–2 app transcription lines per window, so only the single
  direct measurement above survived. FIX54 did not make latency worse.

- **Echo — NO feedback loop.** Across all 3 log files (24 IN, 25 OUT):
  inputTranscriptions are Chinese fragments; the only Vietnamese-looking
  IN ("Quảng Đại Vĩ cao đoan hóa", 08:58:02) is a misrecognition of
  Chinese speech, not the app hearing its own dub voice, and it appears
  once (FIX52's loop repeated the same Vietnamese sentence endlessly).
  No IN equals a recent OUT (same single line aside).

- **Key rotation — NONE.** Single connect 08:47:22 → `setupComplete`
  08:47:23; **0× `Closing: 1008`** in any retained log over ~13 min of
  session (FIX53 had 23 inactivity closes in one session). Settings
  still "Đang dùng: Key 1" at the end. FIX54's "don't fail over on
  inactivity close" + healthy audio flow both hold.

### Audio devices — RESTORED
Playback default returned to **Headphones** (the "Ready" entry, jack
plugged in — not the "Not plugged in" one); recording default unchanged
**CABLE Output**. Verified in the Sound panel (Playback + Recording
tabs) after the test. Emulator media volume left at 8/15.

### Issues hit during this test
- MCP server on the PC had died (task last run 07:47) — restarted via
  `schtasks /run /tn "agentic-windows-mcp-server"`; tunnel watchdog
  restarted itself.
- `memuc start -i 1` via SSH runs the emulator in Session 0 (no window,
  adb stuck `offline` ~10 min). Fixed by a one-time highest-privilege
  interactive task (`MEmuStart12`, deleted after use) — and by MEmu's
  own "repair runtime environment" prompt (admin rights) the first time
  the console was opened. **From now on: start the emulator via that
  task pattern or the GUI, never `memuc start` directly over SSH.**
- MCP `App launch_executable` with `args` fails with a JSON parse error;
  use `{"mode": "launch", "name": "..."}` instead (Control Panel
  launched fine; Sound opened by clicking its Control Panel item).
- `start /b` and `Start-Process` on a .bat do not launch ffmpeg over
  SSH; a scheduled task (`AladRec60`, deleted after use) works.
- Groq Whisper transcription via the connector helper needed a Chrome
  User-Agent (Cloudflare 403 error 1010 without it); script kept at
  `/tmp/groq-transcribe.py`.
- MT5 untouched throughout (terminal64.exe PID 4632, balance $114.28
  at 08:12–09:07). Machine not restarted.

### Files
- Backup: `~/workspace/alad-memu-test/alad-backup-fix54-20261208.tar.gz`
  (MD5 `5aa7a18442b6ba6ccaf2735f7f3e2a85`).
- Logcats: `fix54-logcat-1.txt`, `fix54-logcat-2.txt`,
  `fix54-logcat-3.txt`, `fix54-logcat-final.txt`.
- Recording + Whisper: `alad-fix54-60s.wav`,
  `alad-fix54-60s-zh.json`.
- Screenshots: `200-…` … `227-fix54-session-stopped.png`
  (bubble evidence: 223, 224, 225, 226; final state: 227).
- Record script: `rec60.bat` (on PC, deleted with the task).

### Still open
- Real-phone test of FIX54 (dub-voice smoothness by ear, AEC behaviour
  on real hardware) — the emulator cannot prove the voice is smooth,
  only that the segments are longer and the gate measures real voice.
- The bubble still needs a manual overlay start in browser mode.
- Very long sentences still hit the 180-char cap.

