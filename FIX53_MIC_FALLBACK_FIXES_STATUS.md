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

- Build: run 47848291631 ("Android CI") — job "Build APK" **success**;
  job "Create GitHub Release" failure (same release-step failure as
  the DubLive v1.0.51–v1.0.53 and FIX52 runs; the APK is unaffected).
  Commit `825da618d012a9670ef260552440605ceb4001e0`, tag `v1.2.32-fix53`.
  Build attempt 1/3 — no rebuild needed.
- APK: `aapt2 dump badging` — package `com.alad.app`,
  versionCode 37, versionName 1.2.32, minSdk 29; MD5
  `17afc0a28a5c717558cc6720dd0637b5`, 57.300.237 byte (Debug).
  Saved to `~/workspace/goals/alda-v10-tvb-style-dubbing-sync/files/ALDA-v10-FIX53.apk`
  (+ symlink in `~/workspace/your_files/`).
- Emulator test (MEmu 9.5.9.0, MEmu-Android12, VB-Cable loopback,
  CCTV 《新闻联播》20261206, video delay setting 5 s, "Đồng bộ: TỰ ĐỘNG"):
  two runs, 07/12 22:25–22:42 and 22:45–23:37 VN. Install via the
  root-backup route (fresh backup
  `alad-backup-fix53-20261207.tar.gz`, 7.338.833 byte; uninstall
  FIX52, install FIX53, restore + chown + restorecon). Key
  survived restore: Settings showed Key 1 + Key 2 filled, "Đang
  dùng: Key 1" — verified by UI only, key file never read.
  - Bug 1 — FIXED. Logcat 22:25:06: `Alarm mode: STREAM_MUSIC
    muted, STREAM_NOTIFICATION set to 3/7` → `Capture source: MIC`
    → `FIX53: MIC fallback active — STREAM_MUSIC restored to 6/15
    (was muted for alarm mode)`; STREAM_MUSIC stayed 6/15 for the
    whole session, no manual VOLUME_UP needed for the mic to hear.
    (Level 6 is usable but quiet — measured clean level is 8/15;
    raised 6→8 by hand via the emulator Settings → Sound → Media,
    because adb VOLUME_UP does not move STREAM_MUSIC, stuck at 6.
    Note: opening emulator Settings killed the ALAD WebView
    pipeline — video froze at 6:34 — so the run continued in
    Chrome inside the emulator, overlay + session still alive.)
  - Bug 2 — FIXED at the input. `inputTranscription` is Chinese
    (2–6 character fragments), never Vietnamese — no echo loop as
    in FIX52. `outputTranscription` is Vietnamese, ~0.1–0.3 s after
    the input (translation is fast; the bottleneck is input
    recognition). Echo gate logged 64 CLOSED/OPEN cycles, e.g.
    first 23:15:42.218→46.698 (4.48 s); 62/64 cycles only ~0.5 s,
    1 × 0.8 s, median 0.51 s. Bubble ADVANCES to new sentences but
    ACCUMULATES fragments into one long block (Chinese above,
    Vietnamese below) instead of replacing with the current
    sentence. Recognition still has errors ("贝利花会展重" for
    "美丽花卉…", "引漢既位" meaningless, one fragment heard as
    English "our customers" 23:34:26).
  - Delay (user's main goal), measured from 2 × 60 s PC recordings
    of CABLE Output + Groq Whisper (Chinese) + app transcription
    log: "为纳西族…" video ~17:40.7 → input 8.4 s, translation
    8.7 s; "美丽花卉产业…" video ~17:47.5 → input 12.8 s,
    translation 13.1 s; two earlier sentences ~4 s each
    (estimates). So steady-state latency ≈ 5 s set delay + ~3–8 s
    Gemini pipeline lag; first sentence of the session only
    appeared 23:25:22, ~6–9 min backlog at session start. Dub
    voice is NOT smooth: bursts of ~0.5 s only (62/64 gate cycles),
    1–7/min, one 4.48 s burst — not continuous real-time dubbing.
  - No key rotation: 23 inactivity closes (1008) + 31
    setupComplete in this run, never switched key; Settings still
    "Đang dùng: Key 1" at the end (photo 197).
  - Session stopped cleanly 23:37:11 (red ■; `MediaProjection
    stopped by system` 23:37:11.563, no websocket activity after).
    PC audio restored: playback default = Headphones (High
    Definition Audio Device), recording default = CABLE Output
    (unchanged). System sound test played without error.
  - Caveats: the dub voice could NOT be heard/recorded on the PC
    (Whisper on both 60 s recordings hallucinated Vietnamese;
    voice likely goes out the voice-call channel the emulator does
    not route to the PC speaker/CABLE) — so voice latency/smoothness
    is inferred from gate + bubble, not heard directly. MCP
    Screenshot/Snapshot froze ~30 min mid-run (stale frame
    23:19–23:20, taskbar clock stuck 11:20 PM) then recovered;
    always check the clock in MCP shots. Setting the default audio
    device via PowerShell does NOT work on this PC (IPolicyConfig
    class not registered, 80040154) — restored via the Sound GUI
    through MCP App instead.
  - Still open (candidates for FIX54 if the user wants): (i)
    bubble accumulates fragments instead of showing the current
    sentence; (ii) dub voice in ~0.5 s bursts, not continuous;
    (iii) minutes-long backlog at session start; (iv) dub voice
    not audible on the PC speaker via the emulator (voice channel).
- Evidence: log `~/workspace/alad-memu-test/fix53-logcat.txt`
  (~73.000 lines, 22:25–22:42) and `fix53-logcat2.txt` (110.956
  lines, 26.5 MB, 22:45–23:37); photos 140–199 in
  `~/workspace/alad-memu-test/` (key: 197, stop: 198, mixer: 199);
  recordings `alad-dub-60s*.wav` + `alad-dub-60s-2*.wav` and
  Whisper JSON `alad-dub-60s-zh.json`, `alad-dub-60s-2-zh.json`.
