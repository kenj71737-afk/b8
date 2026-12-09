# FIX64 — seed step cap + tighter auto-delay deadband (v1.2.44)

Date: 2026-12-09. User authorised self-perfecting without
asking again (08:01) if emulator verification missed the
criteria (applied delay tracks onset->voice + ~1 s margin,
steps ≤750 ms, no translation stall, install-over keeps
keys). Branch `alda-fix57-perfect`, FIX57 base; no gender
voices / Mimvox revival; main, old branch, PR #1 untouched.

## Findings from FIX63 emulator verification

12.5 min browser session, MIC fallback, wholeSentence=false:
onset->voice median 1.57 s p90 3.02 s; applied delay median
3.13 s p90 3.80 s (no longer ~8 s); IN 297 / OUT 359,
longest IN gap 10.2 s, 0 disconnects. Two misses:

1. Seed DELAY_CHANGE jumped 3,000 -> 4,000 ms in one step —
   the seed path bypassed the FIX62 750 ms step cap, a 1 s
   picture jump at session start.
2. Applied median sat ~0.5 s above the segment-lag + 1 s
   margin target; the 500 ms deadband plus EMA lag kept the
   picture further behind than needed.

## Changes

- Seed adaptive delay clamped to current ±750 ms, same cap
  as every later change (`AudioDubbingForegroundService`).
- `LatencyEma` deadband 500 -> 250 ms; step cap 750 ms,
  margin 1 s, floor 1.5 s, sample cap 8 s, seed cap 3 s
  unchanged.

## Version

versionName 1.2.44, versionCode 49, tag `v1.2.44-fix64`.
Same pinned debug keystore; cert SHA-256 must stay
`f09e70e8d35e256c31309b6bc5e2f21ba39df22836838ec147ab30a0afd6a557`.

## Verification

(appended after emulator retest)
