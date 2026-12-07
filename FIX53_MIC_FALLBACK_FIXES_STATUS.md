# FIX53 — MIC Fallback Fixes: Music Restore + Echo Gate (v1.2.32)

## What this fixes

FIX52 proved the MIC fallback can hear and translate on the MEmu
Android 12 emulator (first Vietnamese subtitle appeared 20:21
07/12, correct translation; the dub voice played), but the session
could not run continuously. Logcat + `dumpsys audio` during the
FIX52 test (MEmu 9.5.9.0, instance MEmu-Android12, CCTV
《新闻联播》20261206) found two separate defects:

### Bug 1 — the app mutes the media stream at session start, so the MIC hears silence

Evidence (`dumpsys audio` history): `com.alad.app` itself called
`setStreamVolume(STREAM_MUSIC, 0)` at 20:06:17–18 — exactly when
Start Dubbing was pressed. Result: `STREAM_MUSIC = 0/muted`, the
MIC heard silence, Gemini closed the session every 2 minutes for
"client inactivity" (5 times: 20:10, 20:12, 20:14, 20:16, 20:18,
each auto-failing over to the other key). Only a manual VOLUME_UP
made the mic hear anything. Measured at the CABLE Output: volume 5
→ −54 dB (still too quiet, session still closed); volume 15 →
−13 dB avg / 0 dB peak (clipping); volume 8 → −34 dB / −20 dB
(clean).

Root cause: in browser mode the WebAudio tap is inactive at session
start, so `browserDelayedBackground = true` → `alarmMode = true` →
`AudioPlayerManager.start(useAlarmStream = true)` mutes
STREAM_MUSIC (line 345) and moves the dub to the notification
stream. The same mute happens mid-session via
`switchToAlarmStream()` (line 574) when the tap dies
(`activateDelayedBackground`). The mute is deliberate for the
system-capture path (the user should not hear the live original
over the delayed background + dub) — but the MIC hears the actual
speaker output, so muting it mutes the input.

Investigation note: the mute does NOT break the AudioPlaybackCapture
path on a real phone — ALAD dubs fine there with the same
alarm-mode mute, because playback capture taps the mix before the
stream volume reaches the speaker. Only the MIC path needs the
restore, so the fix is scoped to MIC fallback only.

### Bug 2 — the app hears its own dub voice and loops one sentence forever (feedback loop)

Evidence: the subtitle bubble stuck repeating one sentence ("làm
việc với cường độ cao… không ngừng nghỉ…") even after the video
moved to a different scene (train, 18:01). Logcat:
`inputTranscription` and `outputTranscription` were the SAME
Vietnamese sentence — Gemini heard the Vietnamese voice the app
itself was playing → "translated" it back into itself → the app
played it again → the MIC heard it again, forever. Logcat:
`AcousticEchoCanceler not available on this device` — hardware AEC
does not exist on the emulator, so FIX52's AEC attempt could not
engage. (After 20:18:33 the session stopped closing for inactivity
precisely because it was receiving the dub voice's audio.)

## What changed (FIX52 base + this only)

### 1. `AudioPlayerManager.kt`

- `restoreMusicVolumeForMicCapture()`: restores STREAM_MUSIC to the
  pre-session level (`initialMusicVolume`, already floored to 70%
  of max in `start()` when the saved level was 0) — or ~50% of max
  when the saved level is somehow still <= 0 (the level measured
  clean on the emulator, ~8/15). No-op outside alarm mode (nothing
  was muted there). `stop()` still restores the same saved level at
  session end, so the user's volume is unchanged overall.
- `isDubSounding()`: is dub audio currently sounding (or about to
  sound) on the speaker? Estimated from the audio still in the
  pipeline — bytes queued in the channel plus frames written to
  the track but not yet rendered (`totalFramesWritten` minus the
  playback-head position), at the current playback speed. Once the
  pipeline drains, the gate stays closed for a 250 ms hangover so
  the room tail dies before the mic re-opens. Muted chunks are
  dropped before writing, so they never hold the gate. The frame
  counter is reset in `start()` / `switchToAlarmStream()` /
  `stop()` — a rebuilt track restarts its head position at 0, and
  a stale count would keep the gate closed for the rest of the
  session.

### 2. `AudioDubbingForegroundService.kt`

- `newCaptureManager()`: the `onSourceChanged` callback now also
  calls `restoreMusicVolumeForMicCapture()` as soon as the capture
  source flips to MIC (Bug 1). The hook fires synchronously inside
  `startCapture`/`startCaptureStereo`, i.e. after the player muted
  — and also after a mid-session `switchToAlarmStream()`, because
  `activateDelayedBackground` creates a fresh capture manager
  afterwards.
- `micInputHeld()` (local helper, next to `rotateKeyAndReconnect`):
  the half-duplex echo gate (Bug 2). Returns true only when the
  active capture source is MIC **and** `isDubSounding()` is true.
  Logs only on transitions ("FIX53 echo gate CLOSED/OPEN") so the
  log stays readable. Applied at all 4 mic-fed capture callbacks
  (mono + stereo, session-start + delayed-background + WebAudio-death
  fallback); the WebAudio `onPcm` path is deliberately NOT gated
  (page audio, not the mic — gating it would drop real input).
  While the gate is closed the chunk is dropped before
  `firstAudioSentAtMs` / `sendAudioData` / amplitude, so a held
  chunk is never counted as sent.
- Stereo callbacks: `backgroundAudioPlayer?.feedPcm()` is skipped
  while the source is MIC. The background player replays the
  original delayed — fed from the mic it would re-capture its own
  output and echo it back into Gemini a delay later. The live
  original is audible directly (Bug 1 restore), so nothing is lost
  by skipping the delayed copy.
- `onDisconnected` now receives `(code, reason)`: a close with
  code 1008 and reason containing "inactivity" (Gemini's idle
  close after ~2 min with no audio in) reconnects on the SAME key
  (`reconnectNow()`) instead of rotating to the other key — the
  idle close is not a key/quota failure, and rotating every 2
  minutes just burns both keys. Other disconnects keep the old
  rotate-then-reconnect behaviour, and the 5-reconnect cap is
  unchanged.

### 3. `ALADWebSocketManager.kt`

- `onDisconnected` changed from `(() -> Unit)?` to
  `((code: Int, reason: String) -> Unit)?`; `onClosing` forwards
  its `(code, reason)`, `onFailure` forwards `(-1, message)`. The
  service is the only subscriber.

### 4. `app/build.gradle.kts`

- versionCode 36 → 37, versionName "1.2.31" → **"1.2.32"**.

### Not changed

- No debug-keystore pinning (separate direction the user has not
  chosen): FIX53 is also signed with a throwaway debug keystore on
  the runner, so it cannot install over FIX52 — the emulator test
  uses the root-backup route again (see Verification).
- No adaptive software AEC — the half-duplex gate is the scoped
  fix. FIX52's `AcousticEchoCanceler` attempt is kept (on a device
  that has AEC it still engages).
- No change to the system-capture path on a real phone (see the
  investigation note above), to the model, keys, voice, delay, or
  translation logic.

## Verification

<!-- Filled in after build + emulator test. -->

- Build: (run id, result — to fill)
- APK: `aapt2 dump badging` — package `com.alad.app`,
  versionCode 37, versionName 1.2.32, minSdk 29; MD5 + size — to fill.
- Emulator test (MEmu 9.5.9.0, MEmu-Android12, VB-Cable loopback):
  - Bug 1: STREAM_MUSIC value during the session (dumpsys audio);
    does the MIC hear audio from the start WITHOUT a manual
    VOLUME_UP? — to fill.
  - Bug 2: does the subtitle bubble advance to new sentences with
    the video? Does logcat show gate CLOSED/OPEN transitions
    aligned with dub playback? Is `inputTranscription` still the
    app's own Vietnamese? — to fill.
  - Delay (the user's main goal — translation matching the original
    audio): per-sentence latency in seconds for 3–5 consecutive
    sentences (video timestamp vs. Vietnamese subtitle/voice) — to
    fill.
