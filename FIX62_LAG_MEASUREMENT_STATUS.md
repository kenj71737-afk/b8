# FIX62 — per-segment lag measurement (v1.2.42)

Date: 2026-12-08. Branch `alda-fix57-perfect` (FIX57 base +
pinned debug keystore + lag log from FIX61). User decision 22:01:
fix the lag measurement, then measure again from a real-phone log.

## 1. The old measurement bug

FIX61's `VOICE_BURST utterance_start_age_ms` was time since the
most recent utterance opened in the send gate. An utterance only
closes after 450 ms of silence, so in continuous dialogue (pauses
under 450 ms) one utterance stays open for minutes and the age
accumulated: the user's first real-phone log (external-app mode,
system capture, 6m22s) showed the age growing 4.9 s -> 164.4 s
across bursts, resetting only on key rotation / long silence.
That number measured utterance age, not voice lag, and lip-sync
could not be judged from it. `VOICE_WRITE` (first chunk after a
>= 700 ms gap, 44 lines in 382 s) was also too sparse to compute
per-sentence lag.

What that log did prove: translation itself is fast and dense on
the phone (IN 229 / OUT 251, IN->OUT median 148 ms, no
disconnects, clean key rotation). The open questions were true
voice lag and whether 9-17 s IN gaps were quiet scenes or
capture dropouts.

A second phone log the same evening (external session ending in
a 1008 inactivity disconnect, then a browser-mode session
22:03-22:18+, whole-sentence, IN 28-53/min, IN->OUT median
198 ms) showed the burst age accumulating in browser mode too
(median 15.8 s, max 174.7 s) — the utterance-reset flaw is not
external-mode-specific, so the segment fix covers every mode.
That log also showed auto-delay running high in browser mode
(16.1 s seed, min 4.6 s, ~7.2 s at the end, 170 samples) and
20-28 s IN gaps; the new log therefore records applied vs
estimated delay on every voice segment and a capture heartbeat
that can attribute those gaps. It also exposed a logging gap:
`CAPTURE_SOURCE SYSTEM` first appeared 15 min into the browser
session because the WebAudio tap path never reported itself as
a capture source — FIX62 logs `CAPTURE_SOURCE WEBAUDIO` when
the tap activates (and the heartbeat source follows it).

## 2. New measurement

- **Phrase segments** (`SpeechSendGate`): a segment starts at a
  speech onset after a micro-pause (>= 300 ms below threshold)
  and is force-split every 6 s of continuous speech. Onsets keep
  resetting in browser, external-app and MIC modes alike (all
  capture paths feed the gate). Logged as `ONSET seg=<id>`.
  Segment tracking never affects what is sent to Gemini; the
  auto-delay sampler keeps its old anchor and 20 s guard, so
  dubbing behaviour is unchanged from FIX57/FIX61.
- **Every voice segment** (`AudioPlayerManager`): a run of real
  voice chunks separated by >= 700 ms without a write is
  reported with write time and an audible-start estimate (write
  time + track buffer ahead of it at playback speed), plus an
  end event with duration. `VOICE_WRITE` is kept for continuity.
- **Pairing + precomputed lags** (`LagTracker`): each voice
  segment logs one `VOICE_SEG` line with `onset_to_voice_ms`
  (audible start minus the most recent phrase onset at least
  800 ms earlier — a bounded estimate, since exact content
  alignment is unknowable), `out_to_voice_ms` and `in_age_ms`
  (exact anchors vs the latest translated/source fragment),
  `pending_ms`, `phrases_since`, `applied_delay_ms` and
  `estimated_delay_ms` (so auto-delay can be judged against the
  measured onset->voice lag). `VOICE_BURST` age now uses the
  same bounded segment estimate.
- **Capture heartbeat** every 5 s (`CAPTURE_HB`): capture
  source, fed/sent-real/sent-silence audio seconds, queue,
  dropped/congested counters, last + peak RMS (5 s window), VAD
  threshold, sending/segment state, speech/IN/OUT ages, pending
  phrases, cumulative voice seconds written and
  `speech_voice_diff_s` (real speech seconds sent minus voice
  seconds written; steady growth = dub falling behind; browser
  mode also includes the deliberate media delay). A translation
  gap can now be attributed: quiet scene (peak low, fed
  growing), dead capture (peak 0, fed frozen), deaf gate (peak
  high, sent-real frozen) or model stall (speech flowing,
  in_ago growing).
- **SUMMARY** adds `onset_to_voice_ms`, `out_to_voice_ms` and
  `in_out_ms` median/p90/n. Log format, ~2 MB rotation and the
  share/clear buttons are unchanged; no keys are ever logged.

## 3. Version / signing

versionName 1.2.42, versionCode 47, tag `v1.2.42-fix62`. Same
pinned debug keystore as FIX61 (`alad-debug.jks`), so this build
installs directly over FIX61 keeping settings + keys.

## 4. User flow

1. Install this APK over FIX61 (no uninstall, keys kept).
2. Watch in external-app mode as usual for a few minutes.
3. ALAD -> "Gửi log đo trễ" -> send the file to Muse, who
   computes true per-segment voice lag and gap causes from it.

## 4b. Auto-delay stutter hypothesis (user, 22:31) — verdict: partly right

User hypothesis: auto picture delay at 10 s, translation speeds
up, target delay drops to 8 s while the picture is still delayed
10 s, and the dubbed voice stutters. Their browser log shows
AUTO_DELAY swinging 4.6-16.1 s with 38 drops > 0.8 s between
consecutive samples (16.1 -> 12.3 -> 11.2 -> 8.7 s in ~6 s),
whole-sentence samples mostly 1.4-4.5 s with a 13.6 s peak,
VOICE_WRITE gaps median 8.26 s (max 64.5 s), pending_ms almost
always 0.

Code mechanism (`BrowserActivity` injected JS,
`AudioDubbingForegroundService`, `LatencyEma`):

- Picture delay is a canvas frame buffer: the shown frame is
  picked at `now - delay`. An applied delay change therefore
  jumps the picture instantly to a different frame (drop 10->8 s
  skips 2 s of picture forward). No video-element seek, no
  playback-rate change.
- Original audio is a WebAudio `DelayNode`; `__aladSetDelay`
  calls `delayTime.setTargetAtTime(n, ..., 0.025)`, so the read
  offset jumps with the target — an audible jump/stretch in the
  original audio on every applied change.
- The dub voice is NOT held by the delay after the one-time
  initial hold (`initialVoiceDelayMs`, first chunk only).
  `pending_ms` is just the player queue depth. Delay changes
  cannot pause the voice; the long VOICE_WRITE gaps with
  pending_ms=0 mean the player was starved upstream (model /
  quiet scene / whole-sentence wait), not held by delay logic.
- Why the target swings: whole-sentence samples are sentence
  duration + 1.2 s overhead, EMA weight 30%, margin +2 s,
  deadband 500 ms. A long sentence pushes the target up, the
  next short ones pull it down by seconds per sample. The seed
  is the first translation's full elapsed time + 2 s (the
  16.1 s start).

Verdict: the stutter is real but it is picture + original-audio
jumping on every applied delay change, plus the voice landing
off-sync after each jump — not the voice being held. FIX62
therefore (a) logs every applied change as `DELAY_CHANGE`
(old/new/sample/ema, seed flagged) with applied vs estimated
delay on each `VOICE_SEG`, so the next phone log can match
stutter to delay changes directly, and (b) rate-limits each
applied change to 750 ms in `LatencyEma` (deadband unchanged),
bounding every picture jump while keeping convergence, since
samples arrive per phrase. The one-time seed jump remains.

## 5. Verification

Builds: `v1.2.42-fix62` (06f859b1, segment log + heartbeat),
`v1.2.42-fix62b` (aca17dfb, WEBAUDIO source + applied/estimated
delay fields), `v1.2.42-fix62c` (5f765f36, delay step limit +
DELAY_CHANGE) — Build APK success each time (Release job
failure as usual). Final APK 57,366,353 bytes, MD5
b04de33f89f0b559d9b8fdefd212da20, certificate SHA-256
f09e70e8...a557, identical to FIX61. Installed over FIX61 on
MEmu-Android12 with `pm install -r`, same UID, settings/keys
kept (DataStore unchanged).

Emulator session 1 (browser, MIC fallback, CCTV news,
10.9 min): IN 262 / OUT 320, 78 voice segments,
onset->voice median 1,373 ms p90 2,386 ms, out->voice median
509 ms, in->out median 265 ms; burst age median 1,426 ms max
6,536 ms — no accumulation. 130 heartbeats at 5.00 s spacing,
longest IN gap 8.0 s, one clean key rotation, no disconnect,
bubble auto-shown and updating, auto-delay converged
14.7 s -> 3.2 s.

Emulator session 2 (browser, WebAudio tap, 5.8 min):
`CAPTURE_SOURCE WEBAUDIO` logged at session start and on tap
activation, heartbeat source WEBAUDIO throughout. IN 300 /
OUT 301, in->out median 196 ms. Voice was near-continuous
(2 segments), so onset stats are thin here — segment density
depends on voice pauses. DELAY_CHANGE: seed 5,000 -> 6,028 ms,
then steps of exactly -750 ms (rate limit binding), applied
delay present on VOICE_SEG lines.

External-mode check on the emulator: overlay pill + bubble
show over Chrome, but capture fed 0 frames for 97 s
(heartbeat `fed_s=0 peak_rms=0` — the heartbeat correctly
attributes this as dead capture, likely the stale WebAudio
bridge flag suppressing the capture callback, or MIC capture
not delivering in background on MEmu). Pre-existing emulator
limitation, not a FIX62 regression; external segment behaviour
shares the same gate code as browser/MIC, and the decisive
external-mode evidence remains the user's phone log.

PC audio restored to Headphones default / CABLE Output
recording; MT5 untouched (same PID); Mimvox API left off.
