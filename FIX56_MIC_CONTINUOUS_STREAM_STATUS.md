# FIX56 — MIC-Path Input Starvation: Continuous Stream, Denser Auto-Delay Sampling, Transcription-Stall Recovery (v1.2.35)

## What this fixes

The FIX55 emulator test (08/12, MEmu 9.5.9.0, MEmu-Android12,
VB-Cable loopback, CCTV 《新闻联播》20261206, browser mode, MIC
fallback) measured lip-sync and failed it: translation itself is
fast (IN→OUT 0.11–0.34 s) but recognition lag grew progressively
to minutes and then stalled completely for ~8 minutes — the bubble
kept an old sentence while the video had moved to a different news
item. Key rotation (09:45:25) and two stall reconnects (09:46:25,
09:47:25) did not revive it. Auto picture delay took only 2
samples in 13.75 minutes (14.684 s, 11.279 s) and could not track
the lag; manual 20 s could not compensate minutes of lag either.

## Investigation — where the time is lost

Reading the send path (`AudioCaptureManager` → service callbacks →
`ALADWebSocketManager.sendAudioData` → `SpeechSendGate` →
`PendingAudioQueue` → socket) shows audio on the MIC path is
**dropped, not delayed**, at three points:

1. **Echo gate** (`micInputHeld`, FIX53): while the dub voice
   sounds (+250 ms hangover) every mic chunk is dropped before it
   reaches the gate. FIX55 log: 52 gate cycles; the holes land
   mid-word wherever the dub voice happened to sound.
2. **VAD send gate** (`SpeechSendGate`, FIX30/FIX44): pauses
   longer than ~450 ms are cut, non-speech is dropped, loud
   music-like blocks are spectral-rejected and dropped.
3. **Queue/socket**: bounded — `PendingAudioQueue` holds 6 s
   (oldest dropped when full), socket congestion stops the drain
   at 64 KB queued (~1.5 s of base64 audio), drain capacity is
   2 blocks per 10 ms tick (2x real time). App-side backlog
   cannot grow to minutes; this is not the bottleneck.

So Gemini receives a **time-compressed stream with mid-word
holes**: speech segments spliced together, natural pause structure
removed. The model holds transcription waiting for context (IN
fragments trickle: one passage's fragments arrived over
09:40:02→09:44:52 although the passage had finished speaking
before 09:41:36), falls further behind, and eventually wedges —
emitting only silence padding, no transcription. Evidence the
output side tracks consumed input, not wall clock: "voice resumed
after 421 silent chunks dropped" (09:44:48) — 421 chunks x 62 ms
= 26 s of silence padding emitted over 107 s of wall time; FIX53
measured 98% silence chunks, ~0.22x real-time output rate.
Reconnects do not help because every fresh session receives the
same garbled stream shape and wedges again.

Two watchdog blind spots compounded it:

- `lastOutputAtMs` updated on **every** output chunk including
  silence padding, so the 60 s output-stall check and the
  rotation quiet-moment check were blind while the model padded
  silence. (The stall check did fire at 09:46:25/09:47:25 once
  even padding stopped — and reconnecting changed nothing, per
  above.)
- The auto-delay burst detector was fed **every** output chunk;
  silence padding arrives with <500 ms gaps forever, so no burst
  ever started and sampling starved (2 samples / 13.75 min). The
  one late sample (09:47:57, 1334 ms) measured time since the
  *current* utterance started, not the true lag.

The real-phone path (system capture + WebAudio tap) has no echo
gate and therefore no mid-word holes; it is not changed.

## What changed (FIX55 base + this only)

### 1. Continuous real-time stream on the MIC path

- `SpeechSendGate` gains `continuousStream` mode. Every fed block
  yields exactly its own duration of output: spectral-rejected,
  no-utterance and utterance-closing blocks become digital-silence
  blocks of the same size (music still never reaches the model —
  it becomes a pause); the pre-roll hold (≤500 ms) still delays a
  sentence start but its flush makes the byte count whole; a
  dropped/trimmed pre-roll is compensated with silence. Invariant:
  emitted bytes == fed bytes over any window longer than the
  pre-roll hold, so the model's audio clock matches wall clock.
  Verified by simulating the gate logic over speech / pause /
  echo-held / transient / music / quiet patterns (byte-exact in
  all cases). The flag follows the capture source and is
  deliberately not cleared by `reset()` (which runs on every
  reconnect, while the capture source survives reconnects).
- Service echo gate: held mic chunks are replaced with silence of
  the same size (`holdMicChunkAsSilence`, all 4 capture callbacks)
  instead of dropped. Echo protection is unchanged — mic audio
  during the dub voice still never reaches Gemini; the model
  hears a natural pause where the dub sounded instead of spliced
  speech. Speech spoken under the dub voice is still lost (the
  price of half-duplex on this path), it is just no longer
  spliced into the stream.
- `ALADWebSocketManager.setContinuousStream(source.isMic)` is
  driven from the capture-source callback. System capture keeps
  the old drop behaviour exactly.
- Cost: continuous ~43 KB/s base64 uplink while the MIC fallback
  is active, and the session no longer closes for inactivity.
  Accepted on this path (emulator / broken-capture devices);
  noted here so it is a decision, not a surprise.

### 2. Send-path measurement

- `PendingAudioQueue` blocks now carry PCM byte count + silence
  flag (`QueuedAudioBlock`) and count `droppedOldest`.
- The socket manager counts fed bytes, sent real/silence bytes
  (counted when handed to the socket) and congestion events;
  `streamStats()` renders audio-seconds fed vs sent, queue depth,
  drops and socket queue size. The service logs it every watchdog
  tick (10 s): `FIX56 stream: fed=…s sent=…s (real=…s
  silence=…s) queue=…blk droppedOldest=… congested=…
  socketQ=…KB continuous=…`. A test can now prove whether the
  stream keeps real-time pace and where any audio is lost.

### 3. Denser auto-delay sampling

- Only non-silent voice chunks (peak ≥ 16, the player's silence
  threshold; new `AudioUtils.peakAbs`) feed the burst detector,
  seed the first-latency measurement, and count as translated
  output. Voice bursts have real pauses between phrases, so
  samples arrive per phrase instead of starving.
- Every sample is logged with a running count
  (`FIX56: auto-delay sample #N …ms (EMA …ms, delay A -> Bms)`),
  whole-sentence sampler included, so sampling density is
  measurable from the log. EMA (30%/sample), 500 ms deadband,
  3–20 s clamp and the ≤20 s stale-utterance guard are unchanged:
  the auto delay's job is picture matching in the healthy regime;
  a minutes-scale lag is the stall watchdog's job, not the
  delay's.

### 4. Transcription-stall recovery watchdog

- The service tracks `lastInputTranscriptionAtMs` (armed after
  the first transcription of the session). In the 10 s watchdog
  loop: speech detected within the last 15 s **and** no input
  transcription for 40 s **and** session age >45 s **and** 45 s
  since the last stall reconnect → force a fresh session: first
  consecutive stall reconnects on the **same key**, a second
  consecutive stall **rotates the key**. Any transcription resets
  the escalation. A genuinely quiet scene (no recent speech)
  never triggers it; warm-up is protected by the arming rule and
  the session-age guard. Log: `FIX56 stall watchdog: …`.
- `lastOutputAtMs` now updates only on meaningful output
  (translated text, non-silent voice chunk, turn complete), so
  the existing 60 s output-stall check and the rotation
  quiet-moment check see through silence padding again. The
  output-stall check remains as a backstop; the 40 s
  transcription check fires first in the wedge scenario.

### 5. `app/build.gradle.kts`

- versionCode 39 → 40, versionName "1.2.34" → **"1.2.35"**.

### Not changed

- No debug-keystore pinning (separate direction the user has not
  chosen): FIX56 is also signed with a throwaway debug keystore
  on the runner, so it cannot install over FIX55 — the emulator
  test uses the root-backup route again (see Verification).
- No change to the system-capture / WebAudio paths on a real
  phone (continuous stream is MIC-fallback only), to the model,
  keys, voice, delay range, or translation logic. No software
  adaptive AEC. The 5-minute key rotation is unchanged.

## Verification

Build: commit `fa94a2e1f02d5967a52b7cd8f31846935821d410`, tag
`v1.2.35-fix56`, Actions run 47984854824. Attempt 1 failed in
Gradle dependency resolution (Maven Central HTTP 429 to the
runner — infrastructure, not code); re-run (attempt 2/3) "Build
APK" success, "Create GitHub Release" failure as usual. APK
Debug: com.alad.app, versionName 1.2.35, versionCode 40,
minSdk 29, 57,314,405 bytes, MD5
`de07866de09a2dd97736f5ad389719b2`.

Install: root-backup route (fresh tar of `/data/data/com.alad.app/`,
11,080,365 bytes, 548 entries; uninstall FIX55, install FIX56
UID 10088, restore + chown + restorecon, RECORD_AUDIO + overlay
appop re-granted). Keys intact (both fields filled, "Đang dùng:
Key 2"); session connected to Gemini Live first try.

Emulator test 08/12 11:37:12–11:52:30 VN (15m18s session,
browser mode, CCTV 《新闻联播》20261206 from 0:00, MIC fallback,
VB-Cable loopback, media volume 8/15, auto delay). Network:
Mimvox light install was downloading on the same PC during the
first part of the session (83–85% at start, Whisper model;
3.92 MB/s measured 11:30, ~1.25 MB/s at 11:32); install
finished during the session, 0.11 MB/s after. MT5 untouched
(terminal64 PID 4632 throughout). Playback device restored to
Headphones afterwards (Recording stayed CABLE Output, as
baseline); temp tasks/files removed.

What worked:

- **Continuous stream is byte-exact.** 91 stream-stat ticks:
  fed 910.2 s vs sent 909.9 s over the session, max |fed−sent|
  0.6 s, droppedOldest=0, congested=0, socketQ=0 KB throughout.
  Time compression on the MIC path is eliminated. No 1008
  inactivity closes (continuous silence keeps the session up).
- **Auto-delay sampling fixed.** 55 samples in 13.5 min (FIX55:
  2 in 13.75 min); delay converged 14.9 s → 3.2–4.7 s
  (median 3.73 s, last 4.03 s). Caveat: samples measure
  IN→voice pipeline timing, not recognition backlog, so the
  readout cannot show a minutes-scale content lag.
- **Stall watchdog fires and reconnects as designed.** 5
  same-key stall reconnects (11:44:01, 11:45:21, 11:47:31,
  11:49:21, 11:50:31; no-IN 45–51 s with speech flowing), plus
  the 5-minute rotation 11:43:11 (Key 2→1) and one 60 s
  output-stall key switch 11:48:31 (→Key 2). Each reconnect
  produced a few IN fragments within ~15–50 s.
- **First sentence fast.** Unmute 11:38:15 → first IN
  11:38:17.13, first OUT 11:38:17.38, voice 11:38:18.66.
  IN→OUT stayed 0.07–0.34 s all session. Bubble auto-show/hide
  intact (overlay auto-started 11:37:11, stopped with session
  11:52:30). Gate cycles 110, median 0.83 s, 50/110 >1 s.
- **No acoustic echo loop.** 13/144 IN fragments look Vietnamese
  (e.g. 'Khi tôi', ' Trung Quốc chỉ' with IN=OUT) — the setup
  sends `echoTargetLanguage:true`, so the model mirrors target
  text into input transcription; the dub voice cannot reach the
  CABLE loopback (voice-communication channel), and Chinese
  content kept advancing. Not a feedback loop.

What did NOT work — recognition still stalls after ~5 minutes:

- IN density: 20–28 fragments/min 11:38–11:42, then 4, 2, 1,
  5, 0, 2, 2, 2, 5 per minute. Longest IN gap 101 s
  (11:46:40→11:48:21); 8 gaps >20 s. Total 144 IN / 176 OUT.
- 90 s CABLE recording at session end (11:47:58–11:49:28,
  video 10:12–11:42) contains continuous clear Chinese speech
  (Whisper: 31 segments); only 2 IN fragments arrived in that
  window. Bubble content lagged the video by ~3 minutes.
  Lip-sync on the emulator MIC path is still NOT achieved.
- The dense window matches FIX55 by video position, not session
  age: dense IN video ~0:31–5:22 in both tests. Collapse is
  content/level-driven, not a session-age quota.

Root cause found in the log (supersedes the time-compression
theory as the main mechanism): **the FIX54 adaptive VAD
threshold is reset on every reconnect and then can never relax
again while speech is present.**

- Mic level on this path sits near the 600/32768 threshold
  (90 s recording: RMS 0.0104, peak 0.231; only 1.5 s of blocks
  ≥600 vs 23.7 s ≥300). The session only worked because 60 s of
  muted intro relaxed the threshold 600→300 at 11:38:11, just
  before unmute.
- Key rotation 11:43:11 called `reset()`, restoring 600.
  Real-audio sent froze at 92.9 s and grew only +13.1 s over
  the remaining 9 minutes — utterances almost never open at
  600 with this mic level.
- Relaxation requires 60 s with no speech frame, but occasional
  loud peaks keep updating `lastSpeechAtMs`, so the threshold
  never relaxes while quiet speech is present (no "now 300" log
  after 11:43:11). Each watchdog reconnect resets it again —
  the recovery mechanism perpetuates the deafness it detects.
- Spectral music filter was checked and cleared: simulating
  `SpectralGate` over the 90 s narration recording passes 73%
  of loud frames at threshold 300 and would send 73.6 s real
  audio; the app sent ~1–2 s in that window because of the
  600 threshold, not spectral rejects.

FIX57 candidates (not in this fix): keep the relaxed VAD
threshold across `reset()`/reconnects (like `continuousStream`);
base relaxation on time since audio was last actually sent
(`sending`) instead of last speech frame; consider gain
normalization or a lower default threshold on the MIC path.
Until then, the emulator MIC path stalls ~5 minutes into
quiet-level content regardless of stream continuity; the
real-phone system-capture path does not use the echo gate and
its mic level differs, so this verdict is emulator-path only —
phone lip-sync still needs a real-device test (dub voice is on
the voice-communication channel and cannot be heard/recorded on
the PC).
