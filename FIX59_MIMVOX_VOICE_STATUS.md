# FIX59 — Mimvox voice mode in ALAD live (part B: app side)

Version 1.2.38 (versionCode 43), tag `v1.2.38-fix59`, on top of
FIX58 (branch head `84adf78c`, doc commit; code commit
`0cf08a3f`, tag `v1.2.37-fix58`). Branch
`alda-fix47-gemini4-only`; main (FIX46) untouched; PR #1 not
merged. Local tree verified 100% identical to the branch head
(115 blobs, 0 diff) before editing.

User decision 08/12 17:18: add a Mimvox voice mode to ALAD
live — the user picks a Mimvox voice on the PC to dub with,
assigned by speaker gender — knowing and accepting minutes of
lag (Mimvox on CPU reads a ~5 s sentence in ~65–99 s). Part A
(the PC hub bridge) is built in parallel against the API
contract below; this part codes the app against exactly that
contract. End-to-end emulator testing happens in a later round
once both parts exist; this round is code + build + APK.

## 1. Investigation (FIX58 code, read before editing)

- Gemini voice chunks arrive in
  `AudioDubbingForegroundService.onBinaryMessageReceived` and
  are played via `audioPlayerManager.playAudioData(...)` after
  the FIX30 noise gate. That single call is the choke point:
  dropping chunks there silences Gemini completely while
  liveness (`lastOutputAtMs`) still counts, so the stall /
  key-rotation watchdogs behave identically in both modes.
- Vietnamese text arrives in `onTextMessageReceived`
  (`outputTranscription` deltas), appended to the FIX54/55
  bubble. The same deltas feed the Mimvox sentence accumulator;
  the bubble stays real-time in both modes.
- `AudioPlayerManager` plays 24 kHz 16-bit mono PCM from a
  bounded channel (128 chunks, DROP_OLDEST), applies volume /
  FIX50 AGC + limiter / headphone routing, and accounts
  `isDubSounding()` (pending bytes + frames written vs playback
  head + 250 ms hangover) for the FIX53 half-duplex echo gate.
  Mimvox audio therefore goes through this same player —
  decoded to 24 kHz PCM and fed paced (200 ms chunks, never
  more than ~4 s queued) so the bounded channel can never drop
  the head of a long file. A separate MediaPlayer would have
  bypassed the echo gate and re-created the FIX52 feedback
  loop on the MIC path.
- The FIX58 pitch classifier already produces
  MALE / FEMALE_1 / FEMALE_2 / UNCERTAIN per utterance. In
  Mimvox mode the classified slot is tracked on every certain
  decision (UNCERTAIN keeps the previous slot) and used at
  sentence-completion time; no Gemini reconnect is needed for
  a speaker change — the next hub request just carries another
  `voice_id`.
- ALAD had no hub address or cleartext config (only the legacy
  `wsUrl` pref). See §4 for the cleartext decision.

## 2. API contract (part A implements this; app codes to it)

Base = hub address from Settings, default
`http://192.168.1.7:8081`. JSON.

1. `GET /api/mimvox/voices`
   - ready: `200 {success:true, mimvox_ready:true, voices:[{id, name}]}`
   - Mimvox API off: `200 {success:false, mimvox_ready:false,
     error_code:"MIMVOX_API_OFF", error:"..."}`
   - Connect failure/timeout in the app = hub/PC unreachable,
     shown distinctly from `MIMVOX_API_OFF`.
2. `POST /api/mimvox/tts` body `{text, voice_id, speed?}`
   (speed default 0.9)
   - ok: `200 {success:true, job_id, queue_position, estimated_wait_s}`
   - API off: `200 {success:false, error_code:"MIMVOX_API_OFF", error:...}`
   - bad body: `400 {success:false, error_code:"BAD_REQUEST", error:...}`
3. `GET /api/mimvox/tts/<job_id>`
   - `200 {success:true, status:"queued"|"running"|"done"|"error",
     queue_position, estimated_wait_s, audio_url, audio_sha256,
     duration_s, error_code, error}` — `audio_url` is relative
     to the hub base (`/api/audio/<sha>.<ext>`), only when done.
   - unknown job: `404 {success:false, error_code:"JOB_NOT_FOUND", error:...}`

Known PC voices (`nu-tre-sang`, `nu-trung-nien-am`,
`nam-tram-am-v2`, `nam-tram-am-kieu-xua`) are only the
pre-selected defaults (Nữ 1 / Nữ 2 / Nam / fixed). The picker
always lists the real voices from endpoint 1; an assignment
whose id is no longer on the PC is flagged in the picker.

## 3. Design

### Voice picker (main screen card + floating pill, same picker)
- Card/pill renamed "Giọng lồng tiếng" / "Giọng"; the picker
  keeps the full FIX58 Gemini section and adds a Mimvox
  section: latency warning in plain words, hub address,
  connection state (loading / ready + voice count / API off /
  hub unreachable / bad address), reload button, "Giọng Mimvox
  theo giới tính" row with current Nữ 1 / Nữ 2 / Nam
  assignments, and the real voice list — tap a voice for a
  fixed voice for every speaker, or use the Gán Nữ 1 / Nữ 2 /
  Nam chips. While Mimvox is active a one-tap "Chuyển về giọng
  Gemini" button is shown; picking any Gemini row also
  switches back, and vice versa. Mode switches apply
  mid-session without reconnecting Gemini.
- Queue status ("Giọng Mimvox: chờ N câu, trễ ~X phút", or the
  current error) shows on the main card, under the pill, and
  in the subtitle bubble footer.

### Settings
- New "Giọng Mimvox (máy tính)" card: mode switch, hub address
  field (validated live; changing the PC's LAN IP needs no
  reinstall), current assignments summary, and the optional
  auto-fallback switch (default OFF — the voice never switches
  on its own unless the user opted in).
- All Mimvox state persists in DataStore (`voice_mode`,
  `hub_base_url`, `mimvox_gender_enabled`,
  `mimvox_female_voice_1/2`, `mimvox_male_voice`,
  `mimvox_fixed_voice`, `mimvox_auto_fallback`).

### Dubbing flow (`MimvoxDubEngine`)
- Gemini Live translates as before. In Mimvox mode its voice
  chunks are dropped at the choke point above; the Vietnamese
  transcription deltas accumulate into complete sentences
  (terminator followed by more text; a terminated buffer
  flushes after 900 ms of silence, an unterminated phrase
  after 2.5 s; overlong buffers force-cut at a clause
  boundary). Noise-only sentences are filtered with the
  existing `UtteranceFilter`.
- Each sentence is assigned slot+voice at completion time
  (classifier slot, or the fixed voice) and queued. One job at
  a time: submit → poll every 2.5 s (timeout scales with the
  estimate, min 10 min, cap 20 min) → download → decode
  (MediaExtractor/MediaCodec, downmix + resample to 24 kHz
  mono) → paced playback through `AudioPlayerManager` in
  sentence order. The persona DSP is skipped via the existing
  fixed-voice sentinel; volume/AGC/routing/echo gate all apply
  exactly as for the Gemini voice.
- Lag policy: sentences arrive every ~5–10 s, synthesis takes
  ~1–1.5 min each, so backlog growth is certain.
  - Merge: when the worker picks up work, consecutive waiting
    sentences with the same slot+voice merge into one
    synthesis of up to 300 chars (never across a gender
    boundary). A lone sentence is sent immediately — merging
    never adds latency.
  - Drop: while estimated lag (in-flight remainder + waiting
    merged batches; estimate 45 s + 0.75 s/char, tracking the
    measured 65–99 s per ~60-char sentence) exceeds 4 minutes,
    the oldest waiting sentence is dropped until back under
    the cap. The voice eventually speaks the newest dialogue.
  - Every sentence is logged: queued (slot, voice, chars),
    merged, dropped (reason + text), submitted (job_id, queue
    position), done (duration, synthesis time), played.
- Errors: submit retries 3× at 10 s intervals for
  unreachable/API-off (status line says which, with the
  one-tap Gemini switch); `BAD_REQUEST`/bad address drops the
  batch at once; job `error` / `JOB_NOT_FOUND` / download or
  decode failure logs and skips that batch — the queue always
  moves on and the session never wedges. A readiness probe on
  mode switch / session start / hub-address change reports a
  dead PC or disabled API immediately, before the first
  sentence fails. Auto-fallback to Gemini only if the user
  enabled it (default off).
- Switching back to Gemini discards the Mimvox queue and
  aborts the in-flight poll/playback (generation counter), so
  no Mimvox audio can sound over the Gemini voice. Switching
  to Mimvox clears queued Gemini audio. A video seek clears
  the Mimvox queue like the Gemini pending audio. Session
  stop stops the engine. Subtitle-only mode has no player, so
  the engine does not start and the status line says why.

### Not breaking the old build
- Gemini mode is byte-for-byte the FIX58 behaviour: gender
  voices + reconnect switching, FIX56 continuous stream, FIX57
  VAD threshold persistence (mode switches never touch the
  socket or the gate), FIX54/55 bubble, watchdog, key
  rotation. The classifier additionally tracks the slot in
  Mimvox mode; in Gemini mode its decisions flow exactly as
  before. The first-audio latency seed is suppressed after a
  Mimvox → Gemini switch so a bogus 18 s delay cannot seed.

## 4. Hub address + cleartext

Android's network security config matches cleartext per host
name only — it cannot express a private CIDR range
(192.168.0.0/16, 10.0.0.0/8, 172.16.0.0/12). Pinning cleartext
to `192.168.1.7` would silently break the hub when the PC's
LAN address changes (the DubLive allowlist trap, which needed
a rebuild per IP). So `res/xml/network_security_config.xml`
permits cleartext at the platform level and the real boundary
is enforced in code: `MimvoxClient.normalizeHubUrl` accepts an
`http://` hub URL only for a private / loopback / link-local /
`.local` host; a public host must use `https://`. Gemini
traffic is wss/https, so nothing else can use the permission.
The hub address is editable in Settings (default
`http://192.168.1.7:8081`, stored in DataStore) and applies
live mid-session.

## 5. Files

New:
- `core/mimvox/MimvoxClient.kt` — hub HTTP client + contract +
  URL validation.
- `core/mimvox/MimvoxDubEngine.kt` — sentence accumulation,
  queue merge/drop, submit/poll/download, paced playback,
  status + logging.
- `core/mimvox/MimvoxAudioDecoder.kt` — file → 24 kHz mono PCM.
- `res/xml/network_security_config.xml` — cleartext (see §4).
- `FIX59_MIMVOX_VOICE_STATUS.md` — this doc.

Changed:
- `data/repository/UserPreferencesRepository.kt` — Mimvox prefs.
- `data/repository/DubbingSessionRepository.kt` — Mimvox status
  flow, manual-request kinds.
- `core/service/AudioDubbingForegroundService.kt` — mode state,
  engine wiring, Gemini-voice drop, classifier slot tracking,
  manual/settings mode switching, seek/stop handling.
- `presentation/voice/GeminiVoicePicker.kt` — Mimvox section.
- `presentation/main/MainScreen.kt`, `MainViewModel.kt` — card
  + picker wiring.
- `core/service/OverlayWidgetService.kt` — pill picker + status
  lines (pill and bubble).
- `presentation/settings/SettingsScreen.kt`,
  `SettingsViewModel.kt` — Mimvox card + hub address.
- `AndroidManifest.xml` — networkSecurityConfig.
- `app/build.gradle.kts` — 1.2.38 / versionCode 43.

## 6. Verification

Static review done this round (code reading only):
- Gemini-voice drop is at the single playback choke point,
  after liveness accounting, before latency/burst/playback.
- Echo gate: Mimvox PCM goes through `playAudioData`, so
  `isDubSounding()` + 250 ms hangover cover it; paced feeding
  keeps the player queue non-empty for the whole utterance.
- Merge/drop policy, poll timeout, submit retries, and every
  error branch reviewed against §3.
- Cleartext boundary reviewed against §4.

NOT yet verified (next round, end-to-end on the emulator with
the real hub from part A):
- Real hub round-trip: voices list, submit, poll, download,
  decode of the actual Mimvox file format, playback audibility
  (voice channel on the emulator — check by log + level meter
  if it cannot be heard there).
- Sentence accumulation against real outputTranscription
  deltas; gender assignment timing vs. the speaker.
- Queue behaviour under real synthesis times (merge sizes,
  drop rate, status-line lag estimate vs. reality).
- Mode switching mid-session (IN density unchanged, no voice
  overlap), hub-down / API-off messages, echo gate on the MIC
  path with Mimvox speaking.
- Install over FIX58 keeping the entered Gemini keys
  (backup/restore dance, debug signatures differ per build).
