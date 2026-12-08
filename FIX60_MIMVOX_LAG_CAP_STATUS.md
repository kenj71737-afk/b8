# FIX60 — Looser Mimvox lag cap + full live voice list

Version 1.2.39 (versionCode 44), tag `v1.2.39-fix60`, on top
of FIX59 (branch head `c5d58cbe`, doc commit; code commit
`ee9d2c03`, tag `v1.2.38-fix59`). Branch
`alda-fix47-gemini4-only`; main (FIX46) untouched; PR #1 not
merged. Local tree verified 100% identical to the branch head
(120 blobs, 0 diff) before editing.

User decisions 08/12: 18:46 loosen the Mimvox queue lag cap
so the voice reads more sentences; 18:47 the picker must show
every voice currently on Mimvox on the PC (8 at the time) and
stay current when voices are added, renamed, or removed in
Mimvox.

## 1. Why FIX59 read so few sentences

FIX59 emulator session (21m39s, CCTV news): 152 sentences
queued (avg 162 chars), 6 jobs / 7 sentences played, 138
dropped by the fixed 240 s estimated-lag cap. Synthesis took
77–283 s per job. Input was ~1,137 chars/min; the PC
synthesizes roughly 54 chars/min, so no queue policy can read
everything — the voice can only ever speak a small sample.
But the 4-minute cap made it worse than necessary: one long
in-flight job alone estimates over 240 s, so almost every
waiting sentence was dropped while that job synthesized.

Replaying the FIX59 queue log through policy variants
(cap × merge ceiling, same arrival/slot/char stream) showed:
raising the cap keeps a real waiting queue instead of
discarding nearly everything; merging beyond ~450 chars does
not help inside a normal viewing stretch because a single
job then takes so long that nothing completes; picking the
newest batch instead of the oldest does not increase the
spoken count. So FIX60 raises the cap and the merge ceiling
moderately, and keeps oldest-first order.

## 2. Changes

- **Lag cap is now user-selectable**: 4 / 8 / **10 (default)**
  / 12 / 20 minutes, persisted in DataStore
  (`mimvox_max_lag_minutes`, sanitized to the option list).
  Chips in the Mimvox section of the voice picker (main
  screen + floating pill) and in Settings → Giọng Mimvox.
  Changing it applies live mid-session through the service
  collector (`MimvoxDubEngine.updateMaxLagMinutes`): lowering
  drops oldest waiting sentences back under the new cap at
  once; raising lets the queue hold more from then on. The
  status line shows the current estimate and the cap
  ("chờ N câu, trễ ~X phút (trần 10 phút)").
- **Merge ceiling 300 → 450 chars** for consecutive
  same-slot+same-voice waiting sentences (never across a
  gender boundary), amortizing per-job overhead. The lag
  estimator now also breaks batches on slot change, matching
  the real batch picker.
- **Full live voice list**: the picker already listed every
  voice returned by `GET /api/mimvox/voices` with no
  hard-coded filtering (FIX59 showed all 8). FIX60 makes the
  freshness explicit: the request sends
  `Cache-Control: no-cache`, the hub calls Mimvox
  `voices.list` on every request (no server cache), the
  picker refetches on open and on "Tải lại danh sách giọng",
  the section text states the count and that add/rename/
  remove in Mimvox shows up after reload, and the client logs
  every voice id+name received. Assignments pointing at a
  removed voice are still flagged for re-picking.
- **Measurement logging**: engine logs queued/played/dropped
  totals, the active cap, batch picks, and each played
  sentence's lag (enqueue → playback start), so a session's
  spoken ratio is countable from logcat alone.

Unchanged: real-time subtitles, Gemini voice chunks dropped
in Mimvox mode, echo gate covering Mimvox playback, clear
PC/API-off reporting + one-tap switch back to Gemini, no
automatic voice switching (auto-fallback still default OFF),
FIX57 VAD threshold, FIX56 continuous stream, FIX58 gender
voices in Gemini mode, hub bridge (no hub change needed).

## 3. Files

- `core/mimvox/MimvoxDubEngine.kt` — selectable cap, merge
  450, live cap update, counters + lag logging.
- `core/mimvox/MimvoxClient.kt` — no-cache voice list, full
  id/name logging.
- `data/repository/UserPreferencesRepository.kt` — cap pref.
- `core/service/AudioDubbingForegroundService.kt` — cap state
  + live collector into the engine.
- `presentation/voice/GeminiVoicePicker.kt` — cap chips,
  full-list wording.
- `presentation/main/MainScreen.kt`, `MainViewModel.kt`,
  `core/service/OverlayWidgetService.kt` — picker wiring.
- `presentation/settings/SettingsScreen.kt`,
  `SettingsViewModel.kt` — cap chips in Settings.
- `app/build.gradle.kts` — 1.2.39 / versionCode 44.
- `FIX60_MIMVOX_LAG_CAP_STATUS.md` — this doc.

## 4. Verification (emulator, 08/12/2026 evening)

Build: run 48053523247, "Build APK" success on attempt 1
(the overall run is red only because the separate
"Create GitHub Release" job failed, as in FIX52–FIX59).
APK Debug 57,784,424 bytes, MD5
`0edc2d2a1128831a1d6f67d32b21dab4`, aapt2 package
`com.alad.app`, versionName 1.2.39, versionCode 44,
minSdk 29. Installed over FIX59 via fresh root backup
(13,891,837 bytes, 643 entries, DataStore file present;
contents not read) → uninstall → install → restore +
chown to the new UID + restorecon + overlay/record
permissions re-granted. Both Gemini keys still present
(masked UI) and Gemini connected at session start.

Cap UI: default showed 10 minutes. Changing to 12 in the
picker persisted across an app restart; changing back to
10 also persisted. Mid-session, 10 → 12 applied live
(sentences queued after the tap log `maxLag=12min`), then
12 → 10 applied live again (status line back to
"trần 10 phút"). The measured session below ran at the
default 10-minute cap except for that brief live-change
check after the 20-minute mark.

Full voice list: hub `GET /api/mimvox/voices` returned 8
voices and the picker listed all 8 with matching id+name,
no filtering: `nam-tram-am-kieu-xua`, `nu-tre-sang`,
`nu-trung-nien-am`, `nam-tram-am-v2`, `voice-huy-ho`,
`voice-nguyen-vinh`, `voice-the-thanh`, `voice-bich-ngoc`.
Freshness was proven live: renaming the designed voice
`nu-tre-sang` to "Nu tre sang FIX60" in Mimvox and
tapping "Tải lại danh sách giọng" showed the new name in
ALAD; renaming it back and reloading showed the original
name again. Only the three designed voices were assigned
(Nữ 1 `nu-tre-sang`, Nữ 2 `nu-trung-nien-am`, Nam
`nam-tram-am-v2`); the four pre-existing voices were only
checked for presence, never assigned or synthesized.

Measured session (MEmu Android 12, VB-Cable, media volume
8/15, browser mode, CCTV 《新闻联播》20261206, started
muted → MIC fallback, then unmuted; 19:09:14–19:35:57,
Mimvox mode until the Gemini switch):

- At the 20-minute mark (19:29:14): 141 sentences queued,
  4 played, 132 dropped. Played ratio 4/141 ≈ 2.8%.
- Whole Mimvox stretch until the switch: 199 queued,
  7 played (4 jobs), 185 dropped, 1 waiting discarded on
  switch. Played ratio 7/199 ≈ 3.5%.
- Jobs: 36 chars → 63 s synthesis, 2.2 s audio, lag 62 s;
  344 chars → 425 s, 24.1 s audio, lag 438 s;
  387 chars (2 sentences) → 445 s, 25.5 s audio,
  lags 465/462 s; 374 chars (3 sentences) → 537 s,
  24.6 s audio, lags 579/574/563 s. Total spoken audio
  76.4 s. Longest waiting queue observed: 10 sentences.
- Honest comparison: this run did **not** beat FIX59's
  7/152 ≈ 4.6% sentence ratio. Synthesis was slower this
  evening (~1.15–1.24 s/char on the long jobs vs FIX59's
  77–283 s jobs) and sentences were long (avg 155 chars
  in the first 20 minutes), so the 450-char merge ceiling
  produced 344–387-char jobs that each took 7–9 minutes;
  the estimator then dropped most waiting sentences even
  under the 10-minute cap. The cap is now user-tunable
  (12/20 min holds more queue at the cost of older
  content), but CPU synthesis speed remains the binding
  constraint; no queue policy reads everything.
- Gender assignment: queued sentences were FEMALE_1 →
  `nu-tre-sang` (145) and MALE → `nam-tram-am-v2` (54);
  no FEMALE_2 batch formed this session, so Nữ 2 remains
  unverified by real audio. No wrong-gender job.
- Regression: subtitles real-time throughout; 6,100
  Gemini voice chunks dropped in Mimvox mode; continuous
  stream fed=sent (1,598.5 s), `vadThr=300` in all 164
  stream logs; 5 `setupComplete` (key rotations), no
  1008 close; no echo loop observed.
- API off mid-session: the in-flight job still completed
  and played; the next submit returned `MIMVOX_API_OFF`,
  retried, and the pill/subtitle footer reported clearly
  with the switch-to-Gemini prompt. No automatic switch.
  Tapping "Chuyển về giọng Gemini" switched immediately
  (engine STOP log with totals) and translation continued.
- Restore: session stopped; Mimvox API left OFF
  (`MIMVOX_API_OFF` verified via hub); PC playback back
  to Headphones (Ready) default, recording still CABLE
  Output default; MT5 untouched (same PID 4632 since
  07:49); emulator left on FIX60, keys present, cap at
  10 minutes, voice mode Gemini after the switch test.
