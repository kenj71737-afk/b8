# FIX57 — Keep the Adapted VAD Threshold Across Reconnects (v1.2.36)

## What this fixes

The FIX56 long-session emulator test (08/12, 15m18s, browser mode,
CCTV 《新闻联播》20261206 from 0:00, MIC fallback, VB-Cable,
volume 8/15) proved the continuous stream byte-exact (fed 910.2 s
vs sent 909.9 s), auto-delay sampling dense (55 samples), and the
stall watchdog reconnecting as designed (5 times) — yet recognition
still stalled after ~5 minutes: IN density 20–28 fragments/min
(11:38–11:42) collapsed to 4, 2, 1, 5, 0, 2, 2, 2, 5 per minute,
longest IN gap 101 s, bubble ~3 minutes of content behind the
video at session end. Not network (the Mimvox download on the same
PC finished mid-test; the collapse continued after it).

Root cause, from the FIX56 log: **the FIX54 adaptive VAD threshold
is reset on every reconnect and can then never relax again while
speech is present.**

- Mic level on this path sits near the 600/32768 threshold (90 s
  recording: RMS 0.0104, peak 0.231; only 1.5 s of blocks ≥600 vs
  23.7 s ≥300). The session only worked because 60 s of muted
  intro relaxed the threshold 600→300 at 11:38:11, just before
  unmute.
- Key rotation 11:43:11 called `connect()` → `sendGate.reset()`,
  restoring 600. Real audio sent froze at 92.9 s and grew only
  +13.1 s over the remaining 9 minutes — utterances almost never
  open at 600 with this mic level.
- Relaxation required 60 s with no speech frame, but occasional
  loud peaks kept updating `lastSpeechAtMs`, so the threshold
  never relaxed while quiet speech was present (no "now 300" log
  after 11:43:11). Each watchdog reconnect reset it again — the
  recovery mechanism perpetuated the deafness it detected.
- The spectral music filter was checked and cleared in FIX56
  (simulation passes 73% of loud frames at threshold 300; the app
  sent ~1–2 s in that window because of the 600 threshold).

## What changed (FIX56 base + this only)

### 1. Adapted threshold survives `reset()` (`SpeechSendGate`)

`reset()` runs on every (re)connect — key rotation, stall
watchdog, output-stall switch — while the input level the
threshold adapted to survives reconnects. It now keeps
`effectiveSpeechRms`, `firstBlockAtMs` and
`lastRealAudioSentAtMs`, exactly like `continuousStream` (FIX56).
Utterance/pre-roll/sending state and speech-recency timestamps
still reset, preserving watchdog semantics. Scope is still one
dubbing session: the gate is recreated with the
`ALADWebSocketManager` each session (manager created at session
start, nulled on stop), so a fresh user session starts from the
default threshold again.

### 2. Relaxation clock measures starvation, not silence

Relaxation (600→300 after 60 s, →200 after 120 s, floor 200) is
now based on time since real audio was last sent in a **sustained
episode** (≥1 s of real audio in one sending episode), instead of
time since the last speech frame:

- Quiet speech that cannot pass the gate no longer blocks
  relaxation — stray peaks above the threshold do not reset the
  clock.
- Brief peak-triggered trickle sends (a loud peak opens an
  utterance, ~450 ms tail, closes; episode <1 s) do not reset it
  either, so the FIX56 trickle (+13.1 s in 9 minutes) would have
  relaxed within 60 s.
- Sustained dialogue keeps stamping the clock, so a healthy
  session never relaxes spuriously; a genuinely quiet scene still
  relaxes (same accepted tradeoff as FIX54 — spectral gate +
  150 ms span rule still filter what reaches Gemini).

### 3. MIC path starts at the relaxed-mid threshold (300)

`setContinuousStream(true)` (driven by `source.isMic`) now also
lowers the effective threshold to 300 if it was higher, instead of
earning 300 after 60 s of deafness. Basis: measured mic level on
this path (1.5 s of blocks ≥600 vs 23.7 s ≥300 per 90 s) makes
600 a deaf default here; 300 is inside the range FIX54 sessions
already ran at after relaxing; the spectral gate and span rule
still filter music/transients; echo protection is unaffected
(echo-held chunks become silence before the gate). Only ever
lowers — switching back to system capture does not raise an
adapted threshold. The system-capture path keeps the 600 default
with starvation relaxation as backstop.

Gain normalization was considered and rejected for this fix: it
rewrites the audio sent to Gemini (clipping / noise-floor
amplification risk) and needs its own test, while the threshold
change addresses the measured root cause directly. Known residual
limitation: speech quieter than ~300 RMS still waits for the
120 s starvation step to 200 (simulation scenario 6); if that
shows up in practice, gain normalization is the next candidate.

### 4. Threshold logging (`ALADWebSocketManager`)

Every threshold change logs `FIX57: VAD threshold now X/32768`;
enabling the MIC path logs the resulting threshold; the 10 s
stream-stats line gains `vadThr=X` so a test can prove the
threshold survives reconnects instead of bouncing back to 600.

### 5. `app/build.gradle.kts`

- versionCode 40 → 41, versionName "1.2.35" → **"1.2.36"**.

### Not changed

- No debug-keystore pinning (separate direction the user has not
  chosen): FIX57 is also signed with a throwaway debug keystore
  on the runner, so it cannot install over FIX56 — the emulator
  test uses the root-backup route again (see Verification).
- No change to the system-capture / WebAudio paths beyond the
  shared relaxation-clock basis (item 2; strictly more likely to
  relax under quiet speech, guarded by the same spectral/span
  filters), to the model, keys, voice, delay range, continuous
  stream, stall watchdog, or translation logic. No software
  adaptive AEC. The 5-minute key rotation is unchanged.

## Logic simulation (pre-push)

Gate logic mirrored in Python (100 ms blocks), 6 scenarios:

1. FIX56 replay (MIC, 60 s muted intro, quiet speech rms~350,
   resets at 360 s/480 s): threshold 300 from MIC default, never
   bounces; real audio 51 s/min every minute after intro;
   continuous byte invariant exact.
2. MIC cold-start quiet speech: sending from the first phrase.
3. System-path deaf scenario (600, quiet speech + brief 650 peaks
   every 20 s): trickle episodes do not reset the starvation
   clock; relaxes to 300 at 60 s; speech then flows 51 s/min.
4. System-path loud speech: threshold stays 600, no spurious
   relaxation.
5. MIC music (spectral-rejected): zero real audio sent; relaxes
   300→200 at 120 s starved (accepted tradeoff); silence
   compensation exact.
6. MIC very quiet speech (rms 220): relaxes to 200 at 120 s,
   then flows 51 s/min (first 2 minutes sparse — known
   limitation above).

## Verification

Build: commit `b75b28b7`, tag `v1.2.36-fix57`, Actions run
47993960990 attempt 1 — "Build APK" success, "Create GitHub
Release" failure (usual). APK debug 1.2.36 / versionCode 41 /
minSdk 29, 57,315,029 bytes, MD5
`ebace3528af1b72f4a4ef06c2b0d37e2`.

Install: root-backup route again (force-stop, tar
`/data/data/com.alad.app/` 12,555,420 bytes / 574 entries,
uninstall FIX56, install FIX57 UID 10089, restore + chown +
restorecon, RECORD_AUDIO + overlay appop re-granted). Both
Gemini key fields still filled afterwards, "Đang dùng: Key 2";
key contents never read.

Emulator test 2026-12-08 (MEmu-Android12, VB-Cable loopback,
media volume 8/15, browser mode, CCTV 《新闻联播》20261206
`v=N9Ifc6OPvTo`):

- Path note: with the video already unmuted at session start,
  the WebAudio tap wins and the session runs the system path
  (threshold 600, continuous=false; 114 IN in 2.5 min, gaps
  ≤3 s — healthy, stopped early by the tester). The decisive
  MIC-fallback run replicates the FIX56 conditions: session
  started while the video was still muted, MIC fallback +
  continuous stream engaged, then unmuted.
- MIC session 12:42:39–12:56:05 VN (13m26s), video 1:45→15:10,
  sound from video ~2:05. Capture source MIC, continuous ON,
  `VADthr=300/32768` from the first second — no 60 s deaf
  intro needed: first IN 1 s after unmute.
- **Decisive criterion passed.** IN density per minute from
  first IN: 25 27 25 26 24 21 29 25 28 26 27 28 21
  (333 IN / 402 OUT total). No collapse past the video 5:22
  mark or after either key rotation (12:48:39 and 12:54:40,
  quiet-moment deferred; reconnect + setupComplete <0.5 s
  each). FIX56 same video: 26 24 26 25 24 then 0–5/min.
- Longest IN gap 9 s; zero gaps >20 s (FIX56: 101 s longest,
  8 gaps >20 s).
- Threshold events: exactly one, 300 at session start; all 80
  stream-stats ticks `vadThr=300`, including across both
  rotations — never bounced back to 600. Real audio sent
  climbed steadily 0→263.6 s (~20 s/min), fed=sent exact,
  droppedOldest=0, congested=0 (FIX56 froze at 92.9 s,
  +13.1 s in 9 min).
- IN→OUT latency median <1 s, p90 1 s, max 3 s; last OUT
  12:56:01 "vào năm 2030" matched the bubble at video 15:10 —
  content current at session end, not minutes behind (FIX56
  bubble ~3 min behind). 90 s CABLE recording near the end
  (video ~12:03–13:33, RMS 0.0293, peak 0.237) + Groq
  Whisper zh confirms original speech flowing in that window,
  consistent with the bubble/log content.
- Auto-delay: 110 samples (FIX56: 55), converged 20 s cap →
  3.049 s, EMA ~0.85–1.2 s at the end.
- Regression: bubble auto-showed with the session and updated
  throughout; voice segments flowed the whole session; stall
  watchdog never fired (never needed); zero Closing 1008;
  25/333 IN fragments carried Vietnamese diacritics
  (echoTargetLanguage display), no repeated-sentence echo
  loop (max repeat 2×, ordinary words). Key rotation ran
  twice, ending on Key 1.
- Network: Mimvox installed and Ready on the PC, no model
  download during the test; no network stall observed.
- Cleanup: session stopped cleanly (pill + bubble gone),
  playback default restored to Headphones (Ready), recording
  left as CABLE Output, verified in the Sound panel both
  tabs; temp tasks/files removed; MT5 and Mimvox untouched.
- Known limitation unchanged: speech quieter than ~300 RMS on
  the MIC path still waits for the 120 s starvation mark to
  relax to 200; gain normalization remains the next candidate
  if that is ever hit in practice. Lip-sync by ear still
  needs the real phone (dub voice is on the call channel on
  the emulator and cannot be heard/recorded on the PC).
