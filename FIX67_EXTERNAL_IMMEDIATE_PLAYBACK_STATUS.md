# FIX67 — external-app immediate playback (v1.2.47)

Date: 2026-12-09. User design decision 18:00: in external-app
mode (watching in another app) drop every picture-delay segment —
as soon as the translation is done, read it immediately, to keep
up with the source. Standing self-perfecting authorisation;
branch `alda-fix57-perfect`, FIX57 base; no gender voices /
Mimvox revival; main, old branch, PR #1 untouched. The user's
wholeSentence toggle is not changed by this build (currently ON
on the phone; whole-sentence browser onset->voice measured
1.15-1.42 s median vs 1.72 s clause mode, applied delay
2.5-2.6 s vs 3.32 s).

## Audit of the external voice path (FIX66)

Already immediate since FIX19: no initial voice hold is armed in
external mode, the auto-delay sampler is skipped, and the
background player delay is only set in browser
delayed-background mode. Remaining holds / fall-behind paths:

1. A browser voice hold already counting down in the playback
   loop (`delay(initialVoiceDelayMs)`) was NOT abandoned when
   the user switched to external mode mid-session — the voice
   sat out the rest of the hold.
2. `setInitialVoiceDelayMs(0)` on the mode switch also reset
   the applied flag, and nothing prevented a hold being re-armed
   while external.
3. Base playback speed under 1.0x applied in external mode too,
   falling steadily behind the undelayed source.
4. Auto catch-up only engaged past 2 s / 4 s of queued voice,
   so a backlog was seconds deep before it started clearing.
5. The lag log printed the stale browser slider value as
   `applied_delay_ms` in external sessions (5000 ms), so the
   log could not prove immediate playback.

## Changes

- `AudioPlayerManager.setImmediatePlayback(Boolean)`: while
  immediate, the initial voice hold can never be armed
  (`setInitialVoiceDelayMs` is a no-op zeroing) and a hold
  already counting down is abandoned (chunked 50 ms wait
  checking the flag; browser total wait unchanged).
- Service arms immediate playback at session start in external
  mode and on every live mode switch; switching back to browser
  does not re-arm a hold (first-audio logic owns it).
- External playback-speed floor 1.0x (browser keeps 0.75x).
- External auto catch-up thresholds lowered: >2.5 s queued ->
  1.35x, >1.2 s -> 1.20x, <0.5 s -> off (was 4 s / 2 s / 0.8 s).
  Cap stays 1.35x.
- External background player delay set to explicit 0.
- Log proof: SESSION_START and CAPTURE_HB carry
  `playback=immediate|delayed`; external VOICE_SEG lines log
  `applied_delay_ms=0 estimated_delay_ms=0` from the first
  segment. Browser logging/estimator unchanged (FIX63/64
  segment-lag EMA, <=750 ms steps, picture delay).
- No sentence-gathering buffer anywhere (FIX65 stays reverted);
  voice chunks write to the track as they arrive in both modes.

## Version

versionName 1.2.47, versionCode 52, tag `v1.2.47-fix67`.
Same pinned debug keystore; cert SHA-256 must stay
`f09e70e8d35e256c31309b6bc5e2f21ba39df22836838ec147ab30a0afd6a557`.

## Verification

CI run 48287152339: Build APK success (Release job failure as
usual), artifact 16274716989. APK 1.2.47/52, minSdk 29,
57,367,347 bytes, MD5 `1007557de0965d1e2795552360f0582f`
(identical in the goal files folder and your_files), cert
SHA-256 `f09e70e8...a557` unchanged (apksigner).

Emulator MEmu-Android12, 2026-12-09: install-over FIX66 ->
FIX67 Success, same UID 10093, keys kept (SETUP_COMPLETE in
both sessions; key values never read). PC audio routed
CABLE Input / CABLE Output for the test and restored to
Headphones / CABLE Output after; MT5 untouched (PID 8576),
Mimvox API off, emulator left on FIX67 with keys, sessions
stopped. Log: `fix67-lag-log-session.txt`; screenshots
653-681 in `~/workspace/alad-memu-test/`.

External session (wholeSentence=true, MIC fallback, CCTV
20261206 in Chrome, 538 s; first ~5 min silent until the
emulator media volume was raised, then flowing):
SESSION_START `mode=external playback=immediate`, every
CAPTURE_HB `playback=immediate`, all 32 VOICE_SEG
`applied_delay_ms=0 estimated_delay_ms=0 pending_ms=0`,
zero DELAY_CHANGE and zero AUTO_DELAY samples. IN 114 /
OUT 145, onset->voice median 1.92 s p90 2.99 s (emulator MIC
path; phone whole-sentence external is the user's next log,
against the 3.57 s clause-mode mark), longest IN gap 7.1 s,
0 disconnects, bubble live.

Browser regression (wholeSentence=true, MIC, same CCTV video,
973 s total, ~11 min flowing): SESSION_START
`mode=browser playback=delayed`, IN 293 / OUT 360,
onset->voice median 1.97 s p90 3.24 s, applied delay median
3.07 s (2.42-4.09 s), 37 DELAY_CHANGEs every step <=750 ms,
pending median 0, longest IN gap 8.0 s, 2 clean 5-minute key
rotations, 0 disconnects. Browser estimator/delay behaviour
unchanged.
