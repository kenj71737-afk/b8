# FIX50 — Dub-voice normalization (v1.2.29)

- Base: FIX49 (`40ebdd8c`, branch `alda-fix47-gemini4-only`, v1.2.28).
- Scope: fix the quiet dub voice in the earphones the user reported
  after testing FIX49 (05/12 07:48: "Giọng lồng tiếng dịch qua tai
  phone nhỏ"). The user did NOT repeat the speaker-leak complaint —
  only the dub voice is quiet. The background is NOT complained
  about, so the cause is in the dub-voice path / the model output,
  not the channel volume.
- NOT in this build: raising the notification channel floor further
  (the background would get louder too; if the HUD shows the channel
  is low the user just presses the phone volume key), touching the
  background gain, splitting the channel, SCO, FIX45 features
  (stall 60 s, fixed 2 s reconnect, no delay counters, no Settings
  "6. Độ trễ tự động" card — the user chose the FIX44 line).

## 1. Root cause (code-verified, FIX47 report §2 + item 4)

The old chain in `AudioPlayerManager.kt` (`launchPlaybackLoop`)
never normalized the model PCM at all: the Gemini output went
through the persona filter (Puck, the voice in use: `sample * 0.85
+ diff * 0.28`, slightly quieter) and then the slider gain
`vol² × 1.35`, hard-clamped at ±32767. At slider 1.0 the maximum
gain is 1.35 — if the Gemini 4 output peaks at ~0.3 FS, the voice
comes out at ~0.4 FS: audible, but clearly quiet next to the
background, whatever the channel volume is. FIX48 only fixed the
channel formula and removed the triple slider application; it never
touched the PCM level. This is exactly the item 4 the FIX47 report
deferred ("Makeup gain / normalize the dub voice — only if the
FIX44 vs FIX47 comparison shows model 4's output really is
quieter") — the user's 05/12 report is that comparison: the voice
is quiet on FIX49, the channel fix is already in.

## 2. Fix — per-chunk peak AGC + soft limiter

`AudioPlayerManager.kt`, playback loop restructured into three
passes over each chunk (no lookahead, no extra buffering, no added
delay — the delay measurement path is untouched):

1. **Persona filter into a scratch buffer.** The filter changes the
   peak, so the chunk peak is measured AFTER the filter, before any
   gain. The scratch buffer is a reusable member array (grown once
   to the largest chunk seen).
2. **Level normalization (AGC).** Smoothed per-chunk gain:
   - Target peak 0.70 FS pre-slider (22937). At slider 1.0 (gain
     1.35) the output peak is ~0.945 FS — just under the soft-limiter
     knee (0.95 FS), so the limiter only catches transients.
   - Peak-based, NOT RMS: peak normalization preserves the speech
     dynamics; RMS normalization would compress quiet and loud
     syllables toward the same level.
   - Gain capped at 4.0× (+12 dB): model peaks down to ~0.175 FS
     are lifted to target; anything quieter stays quiet (no hiss
     boost). Never attenuates below unity.
   - Attack 0.7 (raises the gain in ~3 chunks when a quiet sentence
     starts), release 0.05 (lowers it slowly — no pumping on loud
     passages). Silence (peak ≤ 32, ~0.001 FS) holds the gain instead
     of chasing noise.
   - Anti-clip: if the smoothed gain would push this chunk's peak
     past the limiter knee, the gain is pulled down AT ONCE to just
     fit under the knee — the soft limiter stays a safety net instead
     of doing the work (and distorting) all the time.
   - Slider gain `vol² × 1.35`, track volume 1.0 and makeup 1.35 are
     unchanged; the AGC does NOT compensate for the slider (the
     slider must keep meaning something).
   - AGC state resets in `stop()` (unity gain, empty meter) so a new
     session never inherits the old loudness.
3. **Slider gain + soft limiter.** The old hard clamp
   `.coerceIn(-32767f, 32767f)` is replaced by a tanh soft limiter:
   below the knee (0.95 FS = 31129) samples pass through untouched;
   above it the curve bends asymptotically toward full scale.
   C1-continuous at the knee (tanh'(0) = 1), so there is no kink in
   the waveform.

Worked example (the reported case): model peak 0.3 FS → AGC gain
2.33× → output peak 0.3 × 2.33 × 1.35 ≈ 0.945 FS at slider 1.0,
vs ~0.4 FS before — about 2.3× louder, with the limiter idle.

## 3. HUD — dub level + channel volume

New diagnostics line under "Giọng lồng → … • Tiếng nền → …"
(only while connected):

    Mức giọng lồng: 87% • Kênh thông báo: 5/7

- **Mức giọng lồng** = peak-hold meter (decay 0.9/chunk) of the
  audio actually written to the track — after normalization and
  the limiter. ~90%+ means the voice is at full level; if the
  voice still sounds quiet while the meter reads high, the problem
  is the earphones / the phone volume, not the app.
- **Kênh thông báo** = live `STREAM_NOTIFICATION` volume (X/7) in
  alarm mode, "—" in non-alarm mode (assistant usage). If the
  channel reads low (2/7), the user presses the phone's volume key
  while dubbing — that is the channel the dub plays on.

Plumbing (same pattern as the FIX48 routed-device line):
`AudioPlayerManager.dubLevelPercent()` /
`notificationVolumeText()` → `DubbingSessionRepository.dubLevelText`
(StateFlow, reset on session end) → `MainViewModel.dubLevelText` →
`MainScreen`. The service runs a separate 1 s `levelWatchdogJob`
(next to the 10 s key watchdog; a level meter that only moves
every 10 s would be useless) and cancels it in `stopDubbing()`.

## 4. Kept from FIX49

USAGE_NOTIFICATION + STREAM_NOTIFICATION, periodic re-pin ~10 s,
separate warning slots, "ROM ghi đè?" diagnosis, model
`gemini-4-live-translate`, stall 60 s, fixed 2 s reconnect, no delay
counters, no Settings "6. Độ trễ tự động" card, BLUETOOTH_CONNECT.
Background player untouched (its gain is not complained about).

## 5. Verification

- Bracket balance OK in all 6 edited files; every new symbol has a
  definition and matching call sites (checked by grep).
- AGC math checked by hand: target 0.70 FS × slider 1.35 = 0.945
  FS < knee 0.95 FS; max gain 4× lifts peaks ≥ 0.175 FS to target.
- APK verified with aapt2 (`com.alad.app`, versionCode 34,
  versionName 1.2.29) + dex markers (see the build report).

## 6. Phone test

Install FIX50 over FIX49. Connect the wireless earphones, dub in
alarm mode: the dub voice must be clearly louder, about as loud as
the background, speaker silent. Watch the new HUD line — "Mức
giọng lồng" should read ~85–95% while someone is speaking. If the
voice is still quiet, report the % on the HUD + the dub slider
value + the channel volume (X/7) — those three numbers say exactly
where the loudness is lost.
