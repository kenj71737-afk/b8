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

(Pending emulator test — filled in by the doc commit.)
