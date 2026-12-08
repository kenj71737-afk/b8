# FIX58 — Gender-matched dub voices + "Giọng Gemini" button (v1.2.37)

User request 08/12/2026 16:27 (apply the Mimvox voice rule to the
ALAD APK): a female speaker gets a female dub voice, two different
women speaking in turn get two different female voices, a male
speaker gets a male voice. Supplement 16:28: when the PC is off and
there is no dub voice, there must be a button to switch to choosing
a Gemini voice.

## Investigation

1. **Changing the preset voice mid-session: not possible.**
   The voice is set in the Live session setup
   (`generationConfig.speechConfig.voiceConfig.prebuiltVoiceConfig.voiceName`,
   FIX51). The Live API takes its configuration in the first setup
   frame; there is no message to update `speechConfig` on an open
   connection (parameters can only change when resuming/reconnecting
   a session). So every voice change is a reconnect
   (`setupComplete` measured ~1.3 s in FIX55, plus warm-up). The
   design therefore debounces switches hard (see below).
2. **Diarization: none in live streaming.** Gemini Live Translate
   returns `inputTranscription` text only — no speaker id, no
   gender metadata (speaker diarization exists only on the
   non-streaming transcription endpoint). The app classifies the
   speaker itself from the captured audio.
3. **Preset genders** (verified against the Voices API on
   05/12/2026, FIX51 doc — full prebuilt list, 1000 voices):
   Charon/Algenib/Alnilam = male, low pitch; Aoede/Callirrhoe =
   female, medium; Achernar = female, high. Defaults: Nữ 1 = Aoede,
   Nữ 2 = Callirrhoe, Nam = Charon.
4. **Audio hook:** every input path is PCM16 mono 16 kHz before it
   is sent to Gemini (system capture, WebAudio tap, MIC fallback
   incl. the 44.1 kHz resample). The classifier is fed from the
   same callbacks that send audio. On the MIC path, echo-gate-held
   chunks (our own dub voice coming back through the speakers) do
   not vote — only their timestamp advances — so the classifier can
   never classify the dub voice itself and loop.

## Design

- `SpeakerPitchClassifier.kt` (new, pure Kotlin): 32 ms frames,
  normalized autocorrelation over 85–260 Hz lags with an octave
  guard (shortest near-best peak wins, so a strong second harmonic
  does not halve a woman's pitch into the male range), clarity +
  RMS + spectral-shape gates so music/noise frames do not vote.
  Median F0 per utterance: ≤160 Hz male, ≥170 Hz female, between =
  uncertain (keep the current voice, never guess). Decisions are
  emitted while the utterance is still running (≥16 confident
  frames, ≥450 ms voiced) so the voice can switch before the new
  speaker's translation is spoken, and again as a final log line
  when the utterance closes (700 ms voicing gap). Synthetic
  harmonic-voice simulation (95–245 Hz, vibrato + noise): medians
  within ~1 Hz of the true F0; silence/noise produce no votes.
- **Two female voices:** female utterance medians cluster into at
  most two centres. The first woman forms cluster 1; a second
  cluster forms only when a sustained utterance (≥1.2 s voiced
  running, or final) differs by ≥40 Hz; same-cluster tolerance
  35 Hz with a slow EMA centre. This is the hardest part: one
  woman's intonation range can approach the gap between two women,
  so the second voice may take a turn to engage, and two women
  with similar pitch will share one voice. Reported honestly from
  the test log.
- **Anti-flap:** a new slot must be confirmed (two utterances, or
  one utterance with ≥1.8 s voiced), automatic switches are at
  least 7 s apart, and a switch waits for the current dub phrase
  to finish (max 2.5 s). Manual picks are immediate.
- **Reconnects keep the active voice:** key rotation, stall
  watchdog, disconnect and language-change reconnects all re-send
  the ACTIVE (gender-matched or manually picked) voice, not the
  stored fixed-voice preference. Voice-switch reconnects use
  `disconnect(resetGate=false)`, so the adapted FIX57 VAD
  threshold survives.
- **Settings:** "Giọng theo giới tính người nói" switch (default
  ON) + Nữ 1 / Nữ 2 / Nam pickers (female slots only list female
  presets, male slot only male presets; stored values sanitized).
  Like the FIX51 voice picker, these write through immediately and
  are also persisted by "Lưu cài đặt". Mirroring ("Giữ giọng diễn
  viên gốc") still wins over the toggle; Settings says so.
- **"Giọng Gemini" button (16:28 supplement):** a prominent card
  on the main screen and a "Giọng" button on the floating pill,
  both opening the same picker (`GeminiVoicePicker.kt`): auto
  gender-matched row, Nữ 1 / Nữ 2 / Nam assignments, and the fixed
  preset list. Picking a fixed voice applies immediately
  mid-session (reconnect through the same voice-switch path) and
  turns auto off; the auto row re-enables gender matching. All
  preset voices are rendered on the phone by Gemini — **nothing
  in this feature depends on a PC/hub** (unlike the offline Mimvox
  voices, ~1 min CPU per sentence). PC off, ALAD still dubs with
  Gemini voices as long as the phone has network and key quota.
- **Logging:** every utterance logs F0 median, confident frames,
  voiced ms, slot, female cluster centres, active voice/slot;
  candidate confirmations, switch requests, switches and
  reconnects (with reason and voice) are all logged.

## Files changed

- `core/audio/SpeakerPitchClassifier.kt` (new)
- `core/service/AudioDubbingForegroundService.kt` — classifier
  feed on all 5 input callbacks (held mic chunks timestamp-only),
  decision hysteresis, voice-switch loop, manual-request
  collector, active voice on every reconnect path.
- `data/repository/UserPreferencesRepository.kt` — gender toggle +
  Nữ 1/Nữ 2/Nam prefs, verified preset lists.
- `data/repository/DubbingSessionRepository.kt` — active voice
  state + manual voice request flow.
- `presentation/voice/GeminiVoicePicker.kt` (new, shared picker)
- `presentation/main/MainScreen.kt` + `MainViewModel.kt` —
  "Giọng Gemini" card + dialog.
- `core/service/OverlayWidgetService.kt` — "Giọng" pill button +
  picker panel.
- `presentation/settings/SettingsScreen.kt` +
  `SettingsViewModel.kt` — toggle + slot pickers.
- `res/values/strings.xml`, `app/build.gradle.kts`
  (1.2.37 / versionCode 42).

## Verification

Build: tag `v1.2.37-fix58`, commit
`0cf08a3f2b3fb463cb0210bb52c0de5bd7ed2bd3`, Actions run
`48031203466` — "Build APK" success on attempt 1 ("Create GitHub
Release" failed as usual, APK unaffected). APK debug
57,489,944 bytes, MD5 `e9515da03a54377d4bb36c922ce85445`,
aapt2: `com.alad.app` versionName 1.2.37, versionCode 42,
minSdk 29.

Emulator test 08/12/2026 16:47–17:02 VN, MEmu-Android12,
VB-Cable MIC fallback (session started while the video was
muted, then unmuted; STREAM_MUSIC restored to 8/15), CCTV
《新闻联播》20261206 browser mode, video 0:55→15:52. Installed
by root backup/restore (backup 11,165,902 bytes, 590 entries,
DataStore 273 bytes listed only, never read); both Gemini keys
survived — the session connected and translated throughout.

- **Voice switching works.** 9 automatic gender switches
  (Charon↔Aoede) plus the manual ones below; every switch
  reconnected and reached `setupComplete` in 0.42–0.68 s.
  Switch timeline (VN clock): 16:49:55 →Aoede (F0 176 Hz),
  16:50:27 →Charon (156), 16:51:09 →Aoede (174), 16:55:12
  →Charon (159), 16:55:40 →Aoede (173), 16:57:59 →Charon
  (154), 16:59:22 →Aoede (171), 17:01:31 →Aoede (190, female
  anchor on screen at video 14:46), 17:02:39 →Charon (155),
  17:02:50 →Aoede (219). No flapping: the shortest gap between
  automatic switches was 28 s, most were minutes. Pending time
  before each switch was 7–220 ms (the output-quiet wait rarely
  binds because decisions arrive between phrases).
- **Classification:** 158 final utterances — 37 FEMALE_1
  (F0 median 179 Hz, range 171–215), 18 MALE (median 155 Hz,
  range 122–160), 103 UNCERTAIN. Of the uncertain, 75 had too
  few confident frames (<16) and 28 sat in the 161–170 Hz
  buffer band: these two anchors' pitches are close (male
  ~155, female ~179), so the band absorbs a real share of
  utterances and confirmation can take a while — the first
  female candidate appeared at 16:48:08 but the switch only
  confirmed at 16:49:55 after intervening male/uncertain
  utterances reset the candidate. The voice therefore lags a
  speaker change by up to ~1–2 minutes in the worst case here,
  typically much less. Uncertain utterances never flip the
  voice (by design).
- **Two female voices: not directly verified.** Only one
  female cluster formed (centre drifted 176→200 Hz as higher
  female utterances pulled the EMA); no FEMALE_2 assignment
  occurred. The video's female speech may be one anchor plus
  similar-pitched reporters, and the 40 Hz new-cluster gap was
  never crossed by a sustained utterance. The clustering logic
  is in place and logged, but a two-women test on real content
  is still owed; do not claim it works yet.
- **"Giọng Gemini" button:** main-screen card and pill "Giọng"
  button both open the picker (screenshots 307/308/318). At
  16:59:47 a manual fixed pick (Charon) applied immediately
  (log: manual request → switch → reconnect → setupComplete
  0.51 s) and translation kept flowing; the picker then showed
  "Đang đọc bằng: Charon" with auto off (320). Re-enabling
  auto at 17:01:19 resumed gender switching (→Aoede at
  17:01:31). Minor: re-enabling auto when the slot voice equals
  the manual voice still reconnects once (slot label change).
- **No PC dependency:** the picker and classifier run on the
  phone; preset voices are Gemini's. Grep of the new code
  shows no PC/hub endpoint. PC off = ALAD still dubs (phone
  network + key quota permitting).
- **Regression:** first IN fragment 16:47:57, ~6 s after
  unmute; IN density 22–29 fragments/min every minute
  (381 IN / 456 OUT total), longest IN gap 9.7 s, no stall —
  FIX57 behaviour intact. Stream stats: fed 920.0 s / sent
  919.8 s, droppedOldest=0, congested=0, vadThr=300 on all
  92 ticks (threshold survived every voice-switch reconnect).
  0 closes 1008. Auto-delay 126 samples, converging ~3.0–4.9 s.
  Bubble auto-showed and auto-hid with the session. Echo gate
  cycled normally; Vietnamese-looking IN fragments (42) are
  the known echoTargetLanguage mirroring, no echo loop.
- **Limits:** the dub voice rides the voice channel on the
  emulator, so switching was verified by log + picker state,
  not by ear. Real-phone test is still the final check for
  voice quality/AEC/lip-sync, and for two-women content.
- PC audio restored after the test (playback → Headphones
  "Ready", verified by COM default-endpoint query; recording
  stayed CABLE Output). MT5 (PID 4632) and Mimvox untouched.
