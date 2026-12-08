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

(Pending build + emulator test — filled in after the test run.)
