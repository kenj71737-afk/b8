# FIX63 — auto-delay estimator tracks segment lag, not sentence duration (v1.2.43)

Date: 2026-12-09. User decision 06:39: fix the auto media delay
overestimating on the phone. Branch `alda-fix57-perfect`, parent
FIX62 doc commit `c941143f`. Main / old branch / PR #1 untouched.

## Evidence (user's phone, browser mode, 09/12 06:28–06:34)

wholeSentence=true, voice alnilam, CAPTURE_SOURCE WEBAUDIO, 6 min:
onset→voice median 1.139 ms p90 1.946 ms (21 segments),
out→voice median 28 ms, IN→OUT median 184 ms — but
applied_delay median 8.162 ms, p90 9.654 ms, max 10.331 ms.
Auto-delay samples: median 5.722 ms, p90 11.270 ms, max
19.633 ms; 50 DELAY_CHANGEs, every step ≤750 ms (FIX62 cap
working). The picture sat ~8 s behind while the voice arrived
~1.1 s after the last phrase onset: mismatch in the opposite
direction, picture slower than needed. External-app log the
same morning: onset→voice median 3,3 s (no picture delay
possible there; unchanged by FIX63).

## Investigation

- **WebAudio tap point: before the DelayNode.**
  `BrowserActivity` attachAudio: `source.connect(delay);
  delay.connect(gain); gain.connect(destination)` for playback
  and separately `source.connect(tap)` for the PCM tap. Onset
  timestamps are on the original (undelayed) timeline, so
  onset→voice is the true voice lag the picture delay must
  cover.
- **Why samples inflated to 11–19 s:** two samplers fed
  sentence-open time, not voice lag. (1) FIX39 whole-sentence
  sampler: sample = source sentence duration (timed from IN
  transcription) + 1.5 s overhead — a 6 s sentence sampled
  ~7.5 s, an 18 s sentence ~19.5 s. (2) FIX33 burst sampler in
  whole-sentence mode: sample = burst start − sentence start,
  the same duration again. Sentence duration was counted
  twice: once in the sample, and again because the dubbed
  voice itself speaks the whole sentence while the delayed
  picture replays it. EMA 30% + 2 s margin + 3 s floor then
  parked the applied delay around 8 s.

## Fix

- Burst sampler now feeds the measured segment lag
  (`LagTracker.burstOnsetAgeMs`, the bounded phrase-onset →
  voice estimate logged as `onset_to_voice_ms` on VOICE_SEG)
  in both whole-sentence and phrase modes. The FIX39
  sentence-duration sampler is removed.
- `LatencyEma`: margin 2 s → 1 s, floor 3 s → 1,5 s, sample
  capped at 8 s (one slow turn cannot drag the picture far
  behind), seed capped at 3 s (cold-start first latency is
  not steady state; previously the seed alone could park the
  delay at 10–20 s and crawl back 750 ms/sample). FIX62 step
  cap ≤750 ms and 500 ms deadband unchanged.
- Repository delay clamps 3–20 s → 1,5–20 s; session defaults
  5 s → 3 s (repository + BrowserActivity) so the seed step
  is small. Manual slider range unchanged (3–20 s).
- Log: DELAY_CHANGE / AUTO_DELAY gain `src=segment`; seed line
  gains `seed_capped_ms`. VOICE_SEG applied/estimated fields
  unchanged, so the next phone log directly proves applied
  delay vs onset→voice.
- Simulation with phone-like segment lags (median ~1,1 s):
  applied delay converges to ~1,9–2,4 s; slow-model samples
  (median ~1,8 s, long tail) converge ~3,6 s — buffer remains
  when the model is genuinely slow.

No change to translation/voice behaviour (FIX57 line), no
change to external-app mode.

## Version

versionName 1.2.43, versionCode 48, tag `v1.2.43-fix63`.
Same pinned debug keystore; cert SHA-256 must stay
`f09e70e8d35e256c31309b6bc5e2f21ba39df22836838ec147ab30a0afd6a557`.

## User instructions

Install FIX63 over FIX62 (no uninstall, keys/settings kept).
Turn OFF "dịch nguyên câu hoàn chỉnh" (whole-sentence) in
settings, watch one segment (browser and/or external app),
then ALAD → "Gửi log đo trễ" and send the file: one log then
verifies both the estimator fix and the whole-sentence-off
lag change.

## Verification

Emulator MEmu-Android12, 2026-12-09 morning. Install-over
`pm install -r` from FIX62 (1.2.42/47) to FIX63 (1.2.43/48):
Success, same UID 10093, both Gemini keys kept (masked UI,
Key 1 active). Browser session CCTV 20261206, MIC fallback
(system capture unavailable on emulator; PC playback routed
to VB-Cable, volume 8/15), wholeSentence=false, 748 s:
IN 297 / OUT 359 (21–29/min after minute 1), longest IN gap
10.2 s, 0 disconnects, 2 clean key rotations, bubble live.
Onset->voice median 1,570 ms p90 3,023 ms (98 segments);
applied delay median 3,131 ms p90 3,800 ms (range
2,335–4,688 ms; quarter medians 3,274 / 3,188 / 2,910 /
3,050 ms) — no longer ~8 s, tracking segment lag + margin.
DELAY_CHANGE 31, steps ≤750 ms except the seed step
3,000 -> 4,000 ms (1,000 ms), fixed in FIX64 together with
deadband 500 -> 250 ms (applied median sat ~0.5 s above the
segment-lag + 1 s target). Log:
`alad-memu-test/fix63-lag-log-session.txt`, screenshots
578–591. PC audio restored after test; MT5 untouched.
