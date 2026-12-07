# FIX52 — MIC Fallback for Emulators (v1.2.31)

## What this fixes

Emulator test of FIX50/FIX51 on MEmu Android 12 (07/12, 18:47–18:52):
both modes ("Xem trên app khác" and "Trình duyệt ALAD") produced
**0 subtitles and 0 dub voice after ~3 minutes of video playing**,
with the bubble stuck on "Waiting for speech input...". Logcat found
the root cause, and it is not the app logic, the key, or YouTube:

```
AudioCaptureManager: Error starting capture — UnsupportedOperationException:
could not register audio policy
  at AudioRecord.Builder.buildAudioPlaybackCaptureRecord
  (AudioCaptureManager.kt:58)
```

`AudioPlaybackCaptureConfiguration` is refused at `build()` time on
the MEmu Android 12 image, so the old code logged the error and left
the session with no audio input at all. The user's Gemini key works
fine (Live connects, `setupComplete`, model
`models/gemini-4-live-translate`, voice Puck) — Gemini simply never
received a single audio sample. The same failure hits any device
where the system refuses the capture config.

User decision (19:01 07/12): add a microphone fallback so the app
can listen on emulators. The fallback only engages when the main
path fails, so behaviour on a real phone (where playback capture
works) is unchanged.

## What changed (FIX51 base + this only)

### 1. MIC fallback in `AudioCaptureManager.kt`

`startCapture` and `startCaptureStereo` now wrap the whole
AudioPlaybackCapture attempt (build + init + `startRecording`) in
try/catch. On any failure — exception at `build()`, or a record
whose state is not `STATE_INITIALIZED` — they fall back to the
microphone instead of leaving the session silent.

Mono path (`startMicCapture`), tried in order, first success wins:

1. `VOICE_COMMUNICATION` @ 16 kHz mono — the platform applies its
   own echo cancellation for this source, so the mic hears less of
   the dub voice playing on the speaker.
2. `MIC` @ 16 kHz mono — plain microphone.
3. `MIC` @ 44.1 kHz mono + linear-interpolation downsample to 16 kHz
   (`Resampler44100To16000`, stateful across chunks so a chunk
   boundary never drops or repeats a sample) — for devices that
   refuse 16 kHz but accept 44.1 kHz.

Output is 16 kHz mono PCM16 in every case — byte-identical in shape
to what `startCapture` delivers — so the Gemini Live pipeline below
needs no changes.

Stereo path (`startMicCaptureStereo`, voice-filter mode) tries 48 kHz
stereo MIC first (keeps the stereo contract for the background
player); if the device refuses stereo MIC it falls back to 16 kHz
mono MIC and upmixes it to 48 kHz stereo (each mono sample repeated
3x on both channels) for the stereo callback, while the mono callback
gets the 16 kHz mono directly.

If every attempt fails, the manager logs an error and reports
`CaptureSource.NONE` instead of crashing or hanging the session.

### 2. Echo cancellation (`tryEnableEchoCanceler`)

When a MIC record starts, the manager tries
`AcousticEchoCanceler.create(record.audioSessionId)` and enables it
when the device has one. Best-effort only: guarded by
`isAvailable()` + try/catch, and a null result is logged and ignored
(`VOICE_COMMUNICATION` already applies platform echo handling on
most devices). The effect is released in `stopCapture()`.
`MODIFY_AUDIO_SETTINGS` was added to the manifest (normal permission,
auto-granted) so the effect can be created.

### 3. Capture-source status (`CaptureSource` + `onSourceChanged`)

The manager now exposes `activeSource: CaptureSource`
(`SYSTEM` / `MIC` / `MIC_44K` / `NONE`, decided synchronously inside
the start methods) and an `onSourceChanged` callback. The service
wires it through a `newCaptureManager()` helper at all three
creation sites, so the status line shows:

- "Đang nghe tiếng hệ thống" — main path running
- "Đang nghe bằng mic (tiếng hệ thống không thu được)" — fallback on
- "Chưa thu được tiếng" — every attempt failed

The delayed-background status message keeps the MIC note as well
(`... (đang nghe bằng mic)`). `stopCapture()` resets the source
silently (no callback) so it cannot overwrite the "Disconnected"
status that `stopDubbing()` sets first.

### 4. Permissions — verified, no new flow needed

`RECORD_AUDIO` was already in the manifest and already requested at
runtime before dubbing starts (`MainActivity.checkPermissionsAndConnect`,
`TransparentCaptureActivity`) — denial shows a Toast and does not
start the service. AudioPlaybackCapture needs the same permission,
so the MIC fallback is covered by the existing grant.

### 5. Version bump

`versionCode` 35 → 36, `versionName` "1.2.30" → **"1.2.31"**.

### Not changed

Model, keys, voice, delay, translation logic, WebAudio tap,
delayed-background behaviour, UI layout. The read loops are shared
between the system and MIC paths (extracted to `startMonoReadLoop` /
`startStereoReadLoop`); the only behavioural difference is the
input source.

## Verification

### Build

- (fill after Actions run)

### Emulator test (MEmu 9.5.9.0, instance MEmu-Android12, Android 12)

- (fill after test)

### Known limit (told to the user at delivery)

The user's PC has **speakers only, no microphone** (confirmed 19:07
07/12). The emulator's mic is the PC's mic, so even with the
fallback active the emulator hears no YouTube audio — the test can
only verify that the fallback *engages* (UI shows mic mode, logcat
shows the MIC path, no crash, no hung session), not that it
translates. To hear real audio on the emulator, the PC needs an
audio loopback (e.g. free VB-Cable: route emulator output back into
a virtual mic) — a system change for the user to decide separately.
On a real phone the fallback is dormant unless playback capture
fails.
