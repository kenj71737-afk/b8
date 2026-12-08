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

## 4. Verification

Pending emulator test (filled in by the doc commit after the
test round): install over FIX59 via root backup/restore,
voice list vs hub response, reload freshness, ≥20 min
Mimvox session at the default 10-minute cap with
queued/played/dropped counts vs FIX59 (7/152), cap change
persistence + live effect, gender assignment, API-off
mid-session + switch to Gemini, regression checks, restore
(API off, PC audio back, MT5 untouched).
