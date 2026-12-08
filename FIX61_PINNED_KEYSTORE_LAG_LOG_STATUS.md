# FIX61 — FIX57 base + pinned debug keystore + lag-measurement log (v1.2.41)

Date: 2026-12-08. User decision 19:57: **FIX57 is the base; keep pinned
signing + lag log; drop FIX58 gender voices and FIX59–60 Mimvox from
the product line.** Their code stays untouched on branch
`alda-fix47-gemini4-only` (not deleted). This line lives on branch
`alda-fix57-perfect`, branched from FIX57 doc commit `03097f3a`.
User confirmed 20:09: "Cho phép tiếp tục build source ALAD".

## 1. Pinned debug keystore

Every CI build used to generate a fresh debug keystore, so each APK
had a different signature: no install-over, settings/keys lost on
every upgrade. FIX61 pins one debug keystore (`alad-debug.jks` at
repo root, standard debug credentials, created in the cancelled
first FIX61 attempt commit `df476321` on the old branch and reused
byte-identical here). `app/build.gradle.kts` points the debug
signing config at it when present.

**Security note:** repo `kenj71737-afk/b8` is public, so anyone who
can read the repo can extract this debug key. User was informed
08/12 and chose to continue. This is a debug key for a personally
sideloaded app only — never use it as a release signing key.

First install of this build over any older build still needs one
uninstall (signature changes once); every later build installs over
the previous one keeping settings + keys.

## 2. Lag-measurement log

The user cannot screen-record to check lip-sync (recording stops
the dub — it fights the capture for MediaProjection), so the app
now records timing events itself and the user shares the file.

- `core/util/LagLog.kt`: append-only event log in app-private
  `files/laglog/alad-lag-log.txt`, rotated at ~2 MB (one `.1`
  backup). Line format:
  `<elapsedRealtimeMs> <HH:mm:ss.SSS> <EVENT> <details>`.
- Events: `SESSION_START` (mode/voice/persona/wholeSentence/target),
  `CAPTURE_SOURCE`, `SETUP_COMPLETE` (voice), `IN` (source
  transcription fragment), `OUT` (translated fragment),
  `VOICE_BURST` (first voice chunk of a burst, utterance-start age,
  pending ms), `VOICE_WRITE` (first real chunk written to the
  AudioTrack after a ≥700 ms gap), `AUTO_DELAY` (latency sample,
  EMA, applied delay), `KEY_ROTATE`, `DISCONNECT` (code incl. 1008
  + reason), `SUMMARY` + `SESSION_END` (duration, IN/OUT/burst
  counts, median/p90 burst latency and auto-delay samples).
- Subtitle fragments are included (already visible to the user);
  API keys/credentials are never logged.
- Main screen card "Log đo trễ lồng tiếng": **Gửi log đo trễ**
  (share sheet via FileProvider) and **Xóa log**.
- No change to translation/dubbing behavior; event rate is tens
  per minute.

From the log: IN→OUT fragment lag, OUT→VOICE_WRITE, burst latency
(source utterance start → translated voice arrival), auto-delay
convergence, voice segment gaps, disconnects/rotations.

## 3. Version

versionName 1.2.41, versionCode 46 (1.2.40/versionCode 45 was used
by the cancelled attempt's tag `v1.2.40-fix61` on the old branch),
tag `v1.2.41-fix61`.

## 4. Phone upgrade + sending the log

1. Uninstall the old ALAD once, install this APK, re-enter the
   Gemini key(s) once. Later builds install over it directly.
2. Watch with dubbing as usual.
3. Open ALAD → "Gửi log đo trễ" → send the file to Muse for
   lip-sync analysis. "Xóa log" starts a fresh log.

## 5. Verification



### Verification results (2026-12-08 evening)

- Branch `alda-fix57-perfect` from FIX57 `03097f3a`; commit
  `9ab695ac`, tag `v1.2.41-fix61`. Build run 48067922862:
  Build APK success attempt 1 and attempt 2 (rerun); Release job
  failure as usual. Cert SHA-256 both builds:
  `f09e70e8d35e256c31309b6bc5e2f21ba39df22836838ec147ab30a0afd6a557`,
  matching the pinned keystore. Build 1 APK 57,347,357 bytes,
  MD5 `e950c63008e637eab452a5ffef94edd4`.
- Emulator (MEmu Android 12): root backup, uninstall, install
  build 1, restore (keys kept), then `pm install -r` build 2
  WITHOUT uninstall: Success, same UID, keys/settings kept —
  pinned signing proven. No Mimvox/gender-voice UI.
- 10.6-minute CCTV session, MIC fallback: IN 284 / OUT 354
  (26.8/33.4 per min), longest IN gap 12.3 s, 0 disconnects,
  key rotation normal. Lag log: IN→first OUT median 278 ms
  p90 352 ms; VOICE_BURST utterance age median 1,599 ms
  p90 3,407 ms; auto-delay converged ~14,970 → ~4,200 ms.
  Share sheet opens with `alad-lag-log.txt`. PC audio restored
  (Headphones Ready / CABLE Output), MT5 untouched.
- Small fix after test (this commit, tag `v1.2.41-fix61b`):
  SUMMARY/SESSION_END no longer written twice when stopDubbing
  runs twice; SUMMARY field renamed `auto_delay_sample_ms`.
