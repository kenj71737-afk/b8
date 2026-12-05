# FIX51 — Fixed Dub Voice (v1.2.30)

## What this fixes

User test of FIX50 (05/12, 09:21): "Giọng không hay bằng Gemini 3.5" — the
dub voice on Gemini 4 does not sound as good as on 3.5. Two suspects were
named: the model-4 voice itself, or FIX50's normalization (AGC up to 4x +
tanh limiter) over-processing the voice. The user then chose (10:01 05/12)
"Đổi sang giọng lồng cố định hay hơn" — switch to a fixed, better dub voice —
after watching the professionally dubbed Hồng Quả short drama
"(Lồng tiếng) Kim Tiền Hạ phàm" ep. 2.

## What changed (FIX50 base + this only)

### 1. `speech_config` in the Live setup (`ALADWebSocketManager.kt`)

`sendGeminiSetup` now sends a fixed preset voice when one is picked:

```json
"generationConfig": {
  "responseModalities": ["AUDIO"],
  "translationConfig": { "targetLanguageCode": "vi", "echoTargetLanguage": true },
  "speechConfig": {
    "voiceConfig": {
      "prebuiltVoiceConfig": { "voiceName": "charon" }
    }
  }
}
```

- `speechConfig` is a **sibling of `translationConfig`** inside
  `generationConfig` (raw WebSocket, camelCase keys) — NOT nested inside
  `translationConfig`.
- The voice name is sent **verbatim** as listed by the Voices API.
- When the user picks "Giữ giọng diễn viên gốc", **no `speechConfig` is
  sent at all** and the model mirrors each speaker's own voice — the
  FIX44–FIX50 behaviour, unchanged.
- The stale FIX17 comment ("No voiceConfig is sent either") was updated.
- The voice is fixed when the session is set up, so it is re-sent on
  every `connect()` — main connect, `reconnectNow()`, and the
  language/dialect-change reconnect in `AudioDubbingForegroundService`.

### 2. Voice names were VERIFIED before hardcoding (the rule that matters)

Checked live on 05/12 via `GET /v1beta/voices?type=prebuilt&pageSize=1000`
(using the connected `custom.gemini` credential; full list = 1000 voices,
no next page):

| Voice in the picker | Verified? | API entry |
|---|---|---|
| charon (default) | YES | male, low, en-US, News & Podcast Host — "Informative and steady voice with a low pitch" |
| algenib | YES | male, low, en-US, Storyteller & Narrator — "Gravelly, grounded, and hard-hitting... dramatic narration" |
| alnilam | YES | male, low, en-US, High-Trust Advisor — "Firm, direct, and commanding" |
| aoede | YES | female, medium, en-US, Video Voiceover & Host — "Breezy, light, and relaxed" |
| achernar | YES | female, high, en-US, Storyteller & Narrator — "Soft, calm, and soothing" |
| callirrhoe | YES | female, medium, en-US, Companion & Peer — "Easy-going, relaxed, and casual" |

**Fenrir, Puck, Kore and Leda are NOT in the prebuilt list** — the brief
listed them, but the live check says they are gone from this key's
offering, so they are deliberately absent from the picker. (Only Charon
and Aoede of the classic Gemini voice names survive.) Do not re-add them
without re-checking the Voices API.

Caveats, stated honestly:
- There is **no vi-VN voice** in the prebuilt list. The preset voices
  carry an en-US origin, but the Live Translate model renders the target
  language (Vietnamese) with the preset voice — how natural that sounds
  in Vietnamese is a phone-test question, not something the API answers.
- The classic persona names (Puck, Charon, Kore, Fenrir, Aoede) in
  `AVAILABLE_VOICES` are the **local DSP filter**, a different thing
  from the model voices — they still exist and still work in mirroring
  mode. Do not confuse the two lists.

### 3. Persona DSP is skipped while a fixed voice is on (`AudioPlayerManager.kt`)

- New `setFixedDubVoice(voiceId)` (set once per session, next to
  `setVoicePersona`; reset to `""` in `stop()`).
- In the play loop, the `when (persona)` DSP filter is skipped entirely
  while `fixedDubVoice` is non-empty — the sample passes through
  unchanged. Reason: the filter was tuned for the mirrored actor voice;
  reshaping the chosen preset voice on top would distort it (e.g.
  Puck's presence boost on Charon's already-low voice).
- FIX50's AGC + tanh limiter + slider gain still apply either way
  (the voice still needs to be loud enough).
- The skip follows the **session's** voice, not the live preference:
  changing the picker mid-session takes effect from the next session
  (the model voice is fixed at setup), so `setFixedDubVoice` is NOT
  live-collected like `setVoicePersona`. The Settings hint says so.

### 4. Settings picker + main-screen display

- New Settings card "Giọng lồng cố định" (before the persona card):
  the 6 verified voices + "Giữ giọng diễn viên gốc". Pref key
  `dub_voice`, default `charon`. Hint states the trade-off in plain
  language: **one fixed voice means every character in the film shares
  it** — no more telling male/female/characters apart by voice.
- The main screen's subtitle line now shows the fixed voice name
  (e.g. "Charon • HYBRID") while one is on, and falls back to the
  persona name ("Puck • HYBRID") when mirroring — showing the persona
  while the DSP is skipped would be wrong.

## What is NOT in FIX51

- The model stays `gemini-4-live-translate` — the user chose to stay on
  4 and change the voice, not to go back to 3.5.
- Everything else from FIX50 is kept: USAGE_NOTIFICATION +
  STREAM_NOTIFICATION, periodic re-pin ~10 s, separate warning slots,
  "ROM ghi đè?" diagnosis, stall 60 s, fixed 2 s reconnect, no delay
  counters, no Settings "6. Độ trễ tự động" card, BLUETOOTH_CONNECT.
- The FIX50 AGC is NOT softened or disabled in this build. If the
  fixed voice still sounds worse than 3.5, the A/B test (FIX49 vs
  FIX50) is still open — but that is a separate decision, not this one.

## Verification (build run 05/12)

- Base: FIX50 tree verified byte-identical (105/105 blobs) before editing.
- GitHub: repo `kenj71737-afk/b8`, branch `alda-fix47-gemini4-only`,
  single commit `da9e8e37485235726534759f2799d557ff2ed7fc`, tag
  `v1.2.30-fix51`. Main NOT touched (still FIX46 `c21977b9`).
  Build Actions run `47471572053`, attempt 1 success: job "Build APK"
  success; the run's conclusion "failure" is only the Create GitHub
  Release job failing, as with every tag build (ignored). Artifact
  `alad-apks` id `15912162635`.
- aapt2: `com.alad.app` versionCode 35 / versionName 1.2.30, Debug APK,
  57,284,061 bytes, MD5 `549c709e94ab1050db4f5fe4c80d5e1d`.
- Dex markers (all 10 classes*.dex checked): `speechConfig` (1),
  `prebuiltVoiceConfig` (1), `voiceName` (1), `setFixedDubVoice` (3),
  `dubVoice` (9), `charon` (7), `algenib` (4), `alnilam` (4),
  `aoede` (6), `achernar` (4), `callirrhoe` (4); still present:
  `gemini-4-live-translate` (1), `BLUETOOTH_CONNECT` (3),
  `routeTrackDetailed` (1), `tryRepinIfNeeded` (2),
  `USAGE_NOTIFICATION` (1), `normGain` (1), `softLimit` (2),
  `alarmTargetFor` (1), `HeadphoneRouter` (20). Zero markers:
  `gemini-3.5-live-translate-preview`, "Mẫu trễ 60 s", "Mẫu bị bỏ",
  "Độ trễ tự động", "Trễ hiện tại" (all 0). The lowercase "fenrir" /
  "puck" hits (2 each) are only the string-resource names
  `voice_fenrir` / `voice_puck` (persona picker labels) — the capital
  "Fenrir" / "Puck" hits are the local DSP filter branches, not model
  voices; "Leda" is 0 everywhere.
- Manifest unchanged from FIX50 (not among the 11 changed files), so
  BLUETOOTH_CONNECT is intact by construction.
- Changed files vs FIX50: exactly 11 (9 code files + build.gradle.kts
  + this doc). ZIP source: 9,854,676 bytes, MD5
  `3e8e1b0a32eae93d7764fd0b28d17986`, 138 entries.

## Phone test

1. Install FIX51 over FIX50. Settings → "Giọng lồng cố định":
   Charon is selected by default.
2. Dub a film segment (male lead): the voice should be one deep male
   voice for every character, clearly different from the mirrored
   actor voices of FIX50. The main screen should read "Charon • HYBRID".
3. Change the voice in Settings (try Aoede for a female-led film,
   Algenib for a dramatic one), then start a new dubbing session —
   the new voice applies from the next session, not mid-session.
4. Pick "Giữ giọng diễn viên gốc" and start a new session: back to
   FIX50 behaviour (each character keeps their own voice, persona
   filter active again, main screen shows the persona name).
5. If a picked voice never speaks or the session errors, report the
   exact status error line — the voice name may have been removed
   since the 05/12 check, and the picker will need re-verifying.
