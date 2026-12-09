# FIX65 — voice smoothness: jitter prebuffer + silence compression (v1.2.45)

Date: 2026-12-09. User report 11:43: in-app (browser) dub voice
still stutters, sentences do not flow ("khung, khong suon cau"),
although FIX64 lag numbers are good. Standing self-perfecting
authorisation; branch `alda-fix57-perfect`, FIX57 base; no gender
voices / Mimvox revival; main, old branch, PR #1 untouched.

## Evidence (user's phone, browser mode, 09/12 11:35–11:41)

FIX64, wholeSentence=false, WEBAUDIO, 5m41s: onset->voice median
1.15 s, applied delay median 2.36 s, IN->OUT median 206 ms.
VOICE_BURST 33, burst spacing median 7.2 s, 19/32 spacings >5 s;
VOICE_SEG only 10 long segments; voice_written tracked elapsed
time almost exactly (279.5 s written at ~276 s fed) with
pending ~0 — the model streams voice at roughly real-time pace
with no headroom, into an AudioTrack buffer of ~42 ms
(max(minBuffer, 2048) bytes, LOW_LATENCY). Any arrival pause
(fragment wait with wholeSentence=false, network jitter) drained
the track and became an audible mid-sentence gap. Digital-silence
chunks were already dropped (FIX54), but low-level PCM pauses
inside mixed chunks were played as-is.

## Changes (AudioPlayerManager + heartbeat)

- Jitter prebuffer at segment starts (first chunk or >=700 ms
  write gap): collect ~650 ms of real voice (max wait 850 ms)
  before writing. The cushion absorbs fragment waits; the
  applied picture delay (~2.4 s vs voice lag ~1.15 s) has the
  headroom, and the FIX63/64 segment-lag estimator re-measures
  the hold, so applied delay may rise ~0.5 s and stay matched.
  The initial alignment hold is reduced by the prebuffer wait.
  A seek (clearPendingAudio) aborts an in-flight prebuffer.
- Internal near-silence compression: consecutive samples below
  128 (~-48 dBFS) are kept for at most 240 ms across chunk
  boundaries; excess dead air is dropped. Natural phrase pauses
  survive; long model pauses do not.
- AudioTrack buffer ~42 ms -> ~250 ms.
- Smoothness logging: VOICE_GAP (write gap >=300 ms),
  VOICE_PREBUFFER (buffered/waited/chunks), heartbeat fields
  voice_gaps300, voice_gaps1000, silence_trimmed_ms, prebuffers,
  last_prebuffer_ms. The next phone log measures flow directly.
- No stretch, estimator/step cap unchanged, external-app mode
  shares the player path (prebuffer also smooths it; cost is
  <=~0.65 s extra voice lag at segment starts there).

## Version

versionName 1.2.45, versionCode 50, tag `v1.2.45-fix65`.
Same pinned debug keystore; cert SHA-256 must stay
`f09e70e8d35e256c31309b6bc5e2f21ba39df22836838ec147ab30a0afd6a557`.

## Verification

Baseline (user phone, browser, FIX64): 11:35 session VOICE_BURST
spacing median 7.2 s, 19/32 >5 s; 11:48 session (144 s)
onset->voice median 1.127 s, applied 2.353 s, burst spacing
median 8.102 s, 10/16 >5 s, VOICE_WRITE gap median 8.158 s
max 24.447 s.

Emulator MEmu-Android12, 2026-12-09: install-over FIX64 ->
FIX65 (1.2.45/50) Success, same UID 10093, keys kept (session
connected and translated). Browser session CCTV, MIC fallback,
wholeSentence=false, ~10.3 min flowing (video 0:11 -> 10:31):
IN 276 / OUT 333, longest IN gap 11.0 s, 0 disconnects, 2 clean
key rotations, bubble live. Onset->voice median 1.647 s p90
2.976 s (MIC path, includes prebuffer hold); applied delay
median 2.964 s p90 3.440 s; delay steps <=750 ms. Prebuffer:
74 segment starts, buffered median 750 ms, waited median
711 ms. VOICE_GAP >=300 ms: 82 total, of which only 9 were
mid-segment (313-607 ms, none >=1 s); the rest were phrase
pauses at segment starts. Segment duration median 4.4 s,
total voice 320.7 s. Heartbeat smoothness fields were cut by
the 300-char LagLog detail cap; FIX65c shortens the field names
and raises the cap to 420, then re-verifies.

FIX65c re-verification (install-over, same UID, keys kept):
browser session, MIC -> WEBAUDIO, 334 s flowing, IN 322 /
OUT 325, 0 disconnects, 1 clean key rotation. Heartbeat
smoothness fields now survive: gaps300=12 gaps1000=8
trim_ms=8886 (8.9 s internal silence compressed) prebuf=9
last_prebuf_ms=750. Mid-segment gaps: 4 (408-500 ms, none
>=1 s). Onset->voice median 1.806 s, applied delay 4.134 s
(high seed, only 9 segments). PC audio restored (playback
Headphones, recording CABLE Output, verified); MT5 untouched;
Mimvox API left off; emulator left on FIX65c with keys kept.

Log: `alad-memu-test/fix65-lag-log-session.txt` +
`fix65c-lag-log-session.txt`, screenshots 626-647. Voice on the
emulator rides the voice channel, so smoothness is judged from
these log metrics; the user's ear on the phone is the final
check.

## User instructions

Install FIX65 over FIX64 (no uninstall, keys/settings kept).
Watch in-app (browser) mode, then ALAD -> "Gui log do tre" and
send the log; judge by ear whether sentences flow smoothly.
