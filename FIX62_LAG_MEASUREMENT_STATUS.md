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

## 5. Verification

(Pending — filled in after the emulator test.)
