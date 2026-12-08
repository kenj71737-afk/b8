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

<!-- Filled in after build + emulator test. -->
