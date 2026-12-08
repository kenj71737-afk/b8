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

(Pending — filled after the emulator test.)
