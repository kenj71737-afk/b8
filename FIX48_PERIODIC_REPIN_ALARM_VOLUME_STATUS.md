# FIX48 — Periodic re-pin + louder alarm volume (v1.2.27)

- Base: FIX47 commit 2 (`724d7f70`, branch `alda-fix47-gemini4-only`, v1.2.26).
- Scope: fix the 3 volume symptoms the user reported after testing FIX47
  (23:04 04/12), per the investigation report
  `hidden_files/alda-fix47-alarm-volume-investigation-2026-12-04.md`.
  User answer 23:28 (question 4): lowering the background slider to 0
  silences the speaker — confirmed the sound on the speaker is the BAP
  background track, not the film app's own audio.
- NOT in this build: pinning via a `BluetoothAdapter` device (only if the
  logs prove OriginOS overrides `setPreferredDevice`); makeup gain /
  normalisation for the dub voice (only if a FIX44-vs-FIX47 comparison
  proves Gemini 4 output is really quieter); splitting the alarm
  channel for separate speaker/earphone volumes (breaks FIX29 — the
  original can no longer be muted and the dub could be re-captured
  into an echo loop).

## 1. Periodic re-pin (symptom 2: background still on the speaker)

- Problem (report §3.2.1): each track is pinned once, when created. If
  that one pin misses — Bluetooth still connecting, `getDevices()`
  momentarily empty — the track stays on the speaker for the whole
  session. The dub track (created a few dozen ms earlier) can land
  while the background track misses, so the two split.
- Fix: the service key-watchdog loop (every ~10 s) now calls
  `tryRepinIfNeeded()` on both players. A re-pin is only attempted
  when it could help — last outcome PIN_FAILED /
  NO_BLUETOOTH_PERMISSION, or Bluetooth A2DP currently on (the
  transient "connected but not visible yet" case) — so a phone with
  no earphones at all never spams the "No earphones found" log.
  Plug/unplug is still handled immediately by the device callback.
- Files: `AudioDubbingForegroundService.kt` (watchdog),
  `AudioPlayerManager.kt` / `BackgroundAudioPlayer.kt`
  (`tryRepinIfNeeded()`, `lastRoutingOutcome`).

## 2. Per-player warning slots (symptom 2: the background failure was hidden)

- Problem (report §3.2.3): `routingWarning` was one shared StateFlow
  for both players (last-write-wins), so a later success from the dub
  player erased the background player's failure — the red line could
  say nothing was wrong while the background was still on the speaker.
- Fix: `DubbingSessionRepository` now has `routingWarningDub` and
  `routingWarningBackground` (setters `setRoutingWarningDub` /
  `setRoutingWarningBackground`); the service wires each player's
  callback to its own slot; `MainScreen` shows both lines under the
  status badge. Both are cleared when the session ends.
- Files: `DubbingSessionRepository.kt`, `MainViewModel.kt`,
  `MainScreen.kt`, `AudioDubbingForegroundService.kt` (3 wiring sites).

## 3. Routed-device diagnostics (for the next phone test)

- `HeadphoneRouter.routedDeviceLabel(track)` /
  `isRoutedToEarphones(track)` read `AudioTrack.getRoutedDevice()`
  (API 31+, guarded for minSdk 29) and say in plain words which
  device each track is actually playing through
  ("Tai nghe Bluetooth (…)", "Loa ngoài", "Tai nghe dây", …).
- The service watchdog refreshes `routedDeviceDub` /
  `routedDeviceBackground` in the repository every ~10 s (and on
  `ACTION_REAPPLY_ROUTING`); `MainScreen` shows one diagnostics line
  while connected: "Giọng lồng → … • Tiếng nền → …".
- Files: `HeadphoneRouter.kt`, `DubbingSessionRepository.kt`,
  `MainViewModel.kt`, `MainScreen.kt`,
  `AudioDubbingForegroundService.kt`.

## 4. Louder alarm volume (symptom 1: dub in the earphones but very quiet)

- Problem (report §2.1): the alarm-stream volume is set once at
  session start from the music volume: `alarmTarget =
  (musicRatio × maxAlarm ~7).toInt()`, floor 1. Music 5/15 gave
  alarm 2/7, music 3/15 gave alarm 1/7 — and the truncation lost up
  to a whole step. This is the shared volume for both tracks on the
  earphones.
- Fix: `alarmTargetFor(musicVolume)` in `AudioPlayerManager`
  (used by both `start()` and `switchToAlarmStream()`) rounds
  instead of truncating and floors at 2 steps: music 10/15 → 5/7
  (was 4/7), 7/15 → 3/7, 5/15 → 2/7, 3/15 → 2/7 (was 1/7).
- Files: `AudioPlayerManager.kt`.

## 5. No more triple slider application (symptom 1)

- Problem (report §2.2): the volume slider was applied three times
  for the dub — software gain `vol² × 1.35` in the playback loop
  AND `AudioTrack.setVolume(vol)` in `setDubbingAudio()` — total
  ≈ `vol³ × 1.35` (vol 0.5 → 0.17, vol 0.3 → 0.036). The background
  had the same bug (`feedPcm` gain + `applyTrackVolume`).
- Fix: the slider is now applied once, in the software gain (makeup
  1.35 kept); the track volume stays at full and is only 0 while
  muted (muting also skips the chunks in the loop, so no buffered
  audio leaks through). At the 0.30 background default the total
  goes 0.036 → 0.12.
- Files: `AudioPlayerManager.setDubbingAudio()`,
  `BackgroundAudioPlayer.applyTrackVolume()`.

## 6. ROM-override diagnosis (no BluetoothAdapter pinning in this build)

- If the pin keeps reporting PINNED but `getRoutedDevice()` still
  says the speaker 10 s later — and again 10 s after that — the
  ROM is overriding `setPreferredDevice` for USAGE_ALARM (the risk
  the FIX44/FIX46 docs already flagged). `tryRepinIfNeeded()` logs
  this clearly (`FIX48: track reported PINNED but is actually
  routed to … — ROM may be overriding setPreferredDevice`) and,
  after 2 consecutive observations, shows a distinct red line:
  "Đã ghim nhưng hệ thống vẫn phát giọng lồng/tiếng nền ra loa
  ngoài (ROM ghi đè?)". The check runs in the watchdog (10 s after
  the pin, so a slow routing switch is never mistaken for an
  override); the streak resets on any fresh non-PINNED outcome or
  when the track reaches the earphones. If the logs prove the
  override, the next build pins via a device from `BluetoothAdapter`
  (the step the FIX46 doc named) — not this one.

## 7. Symptom 3 (volume 0 silences the earphones too) — by design, unchanged

- Both tracks share STREAM_ALARM, so one stream volume drives the
  speaker and the earphones alike; Android has no per-device volume
  for one stream. The fix is routing (items 1–3): once both tracks
  are in the earphones, the speaker is quiet without touching the
  volume. Splitting the channel was NOT done (breaks FIX29).

## Unchanged from FIX47

- Model `gemini-4-live-translate`, stall 60 s, fixed 2 s reconnect,
  no delay-sample counters, no "6. Độ trễ tự động" settings card,
  BLUETOOTH_CONNECT permission + HeadphoneRouter (FIX46 port).

## Files changed (8)

- `app/build.gradle.kts` (versionCode 32, versionName 1.2.27)
- `app/src/main/kotlin/com/alad/app/core/audio/HeadphoneRouter.kt`
- `app/src/main/kotlin/com/alad/app/core/audio/AudioPlayerManager.kt`
- `app/src/main/kotlin/com/alad/app/core/audio/BackgroundAudioPlayer.kt`
- `app/src/main/kotlin/com/alad/app/core/service/AudioDubbingForegroundService.kt`
- `app/src/main/kotlin/com/alad/app/data/repository/DubbingSessionRepository.kt`
- `app/src/main/kotlin/com/alad/app/presentation/main/MainViewModel.kt`
- `app/src/main/kotlin/com/alad/app/presentation/main/MainScreen.kt`
- + this doc (new file)

## Phone test (after installing FIX48)

1. Install over FIX47, grant Bluetooth as before, connect wireless
   earphones, start dubbing in alarm mode.
2. Is the dub voice in the earphones clearly louder than on FIX47?
   (Try the phone volume keys too — they drive the alarm stream.)
3. Is the background still coming out of the speaker? If yes, look
   at the red line(s) under the status badge — does it say
   "giọng lồng" or "tiếng nền"? — and at the diagnostics line
   ("Giọng lồng → … • Tiếng nền → …"): which track is on the
   speaker?
4. Exit the app and come back mid-session: does the background move
   into the earphones (the periodic re-pin should catch it within
   ~10 s even without that)?
5. If a red line says "Đã ghim nhưng hệ thống vẫn phát … ra loa
   ngoài (ROM ghi đè?)" — report that exact line: it means the
   next build needs the BluetoothAdapter pin.
