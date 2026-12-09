# FIX66 — revert FIX65, hunt the real stutter cause (v1.2.46)

Date: 2026-12-09. User order 13:18 after the FIX65 phone test:
still stuttering, "not that fault — take back build 64 and find
another cause". Standing self-perfecting authorisation; branch
`alda-fix57-perfect`, FIX57 base; no gender voices / Mimvox
revival; main, old branch, PR #1 untouched.

## Revert (back to FIX64 playback)

- Jitter prebuffer (650 ms) removed.
- Internal near-silence compression (240 ms cap) removed.
- AudioTrack buffer ~250 ms back to the FIX64 ~42 ms
  (`max(minBuffer, 2048)` bytes, both track builds).
- Kept, diagnostic only (no playback effect): VOICE_GAP events
  and the gaps300/gaps1000 heartbeat counters. The trim_ms /
  prebuf heartbeat fields are gone with the features; replaced
  by chunk_gaps100/chunk_gaps300 — model voice-chunk ARRIVAL
  gaps — so the next phone log separates model-side fragment
  pauses from player-side write gaps.

## Investigation (3 phone logs, browser mode, wholeSentence=false)

FIX64 11:35 (342 s), FIX64 11:48 (144 s), FIX65 13:05 (228 s):

- Player starvation ruled out: pending_ms ~0 in all three
  (FIX64: 32/33 bursts at 0; FIX65: 34/38 at 0) and FIX65's
  prebuffer + bigger track buffer changed nothing the user
  could hear.
- Delay steps ruled out as the voice stutter: only 8 / 5 / 7
  DELAY_CHANGEs per session, every step <=750 ms, applied
  delay stable ~2.35-2.45 s median. (Each change does jump
  the delayed picture/original audio by the step, but at
  ~1-2 changes/minute it cannot be the constant roughness.)
- Key rotation / disconnect ruled out: 0 disconnects, clean
  rotations in all three logs.
- Pending quantisation (250 ms steps) is just the model's
  250 ms voice-chunk size showing through the byte counter;
  with pending ~0 nothing is being held in steps.
- What the logs DO show: output transcription arrives as
  ~1 s fragments — median OUT fragment 14-17 chars, median
  fragment spacing ~1.01 s, only ~16-20% of fragments end in
  sentence punctuation in the dense sessions. Voice segments
  are long and continuous in write terms, so the roughness
  the user hears ("khung, khong suon cau" — stuttering, not
  flowing) is inside the model's own delivery: it speaks
  fragment by fragment with pauses between, exactly what the
  old setup instruction asked for ("Begin output as soon as
  each short meaningful phrase is understood... Keep phrases
  short").
- Second contributor found in code: the delayed-picture JS
  tick ran at animation-frame rate and on EVERY frame called
  DelayNode.setTargetAtTime (restarting the exponential
  approach ~60x/s), allocated a fresh frame canvas per capture
  (~33/s), rewrote canvas styles, and assigned canvas.width
  (full reset + repaint) even when the delayed frame had not
  changed — all on the WebView main thread that also runs the
  ScriptProcessor PCM tap feeding Gemini. That is picture
  judder plus tap jitter, independent of the voice path.

## Changes

1. Revert above (AudioPlayerManager back to FIX64 behaviour).
2. Clause-level continuous delivery prompt (wholeSentence=false
   only): begin at each complete clause, never split a clause
   into fragments, speak each clause in one continuous breath
   and carry into the next without pausing between fragments.
   Whole-sentence mode instruction unchanged. Trade-off: voice
   may start slightly later per clause than per fragment; the
   segment-lag estimator re-measures and the applied delay
   follows.
3. Delayed-picture JS tick de-janked: DelayNode touched only
   when the effective delay changes (>5 ms), frame canvases
   pooled/reused, canvas styles written only on change, delayed
   frame redrawn only when it actually changes.
4. Diagnostic heartbeat: gaps300/gaps1000 kept,
   chunk_gaps100/chunk_gaps300 added.

If the clause prompt still leaves fragment pauses, the
remaining lever is the user's wholeSentence toggle: ON speaks
whole sentences (smoothest, voice later — external-app
onset->voice was ~3.3 s median with it on vs ~1.15 s browser
with it off); that is a user choice, not something the player
can fake.

## Version

versionName 1.2.46, versionCode 51, tag `v1.2.46-fix66`.
Same pinned debug keystore; cert SHA-256 must stay
`f09e70e8d35e256c31309b6bc5e2f21ba39df22836838ec147ab30a0afd6a557`.

## Verification

CI run 48242974958: Build APK success (Release job failure as
usual), artifact 16255206775. APK 1.2.46/51, minSdk 29,
57,366,300 bytes, MD5 `c0911ad48d7441292ae886822fecacaa`
(identical in the goal files folder and your_files), cert
SHA-256 `f09e70e8...a557` unchanged (checked via openssl on
the APK signing certificate; no Java on the VM for apksigner).

Emulator MEmu-Android12, 2026-12-09: install-over FIX65 ->
FIX66 Success, same UID 10093, keys kept (session connected,
SETUP_COMPLETE, translated). Browser session CCTV/YouTube,
wholeSentence=false, MIC -> WEBAUDIO, 809 s total with
~11.5 min flowing (fed 731 s): IN 419 / OUT 426, longest IN
gap 11.9 s, 0 disconnects, 3 key rotations (1 stall at the
MIC->WEBAUDIO switch, then clean 5-minute rotations), bubble
live. Onset->voice median 2.83 s p90 4.53 s (emulator
MIC/WebAudio path; phone FIX64 was 1.15 s); applied delay
median 4.07 s; every delay step <=750 ms; pending_ms 0 at
every burst/segment — playback behaviour is the FIX64 path
again, no prebuffer hold in the numbers. Heartbeat
diagnostics: gaps300=15 gaps1000=13 (all at segment starts /
scene pauses; VOICE_GAP median 2.04 s between segments),
chunk_gaps100=2303 chunk_gaps300=21 — model voice chunks
arrive in 250 ms quanta with only 21 arrival gaps >=300 ms
in ~12 min, so arrival starvation is not the roughness.
OUT transcription fragments stayed ~1 s / median 14 chars on
the emulator too (33% ending in sentence punctuation on this
dialogue content): the clause prompt does not change the
transcription cadence, which is model-side; whether the
spoken delivery flows better is for the user's ear on the
phone, with chunk_gaps/gaps in the next log as the objective
check. PC audio restored and verified (playback Headphones,
recording CABLE Output); MT5 untouched (PID 8576); Mimvox
API left off; emulator left on FIX66 with keys kept, session
stopped.
Log: `alad-memu-test/fix66-lag-log-session.txt`, screenshots
648-652 (MCP frames were stale during the session; the lag
log is the evidence).

## User instructions

Install FIX66 over FIX65 (no uninstall, keys/settings kept).
Watch in-app (browser) mode and judge by ear whether
sentences flow better than FIX64/FIX65, then ALAD ->
"Gui log do tre" and send the log. If it still pauses
between fragments, the remaining choice is the
wholeSentence toggle ON (whole sentences, smoother, voice
later) versus OFF (clause-level, earlier) — a model delivery
trade-off, not a player fault.
