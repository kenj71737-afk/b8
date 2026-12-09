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

(Pending — filled in after the emulator test.)
