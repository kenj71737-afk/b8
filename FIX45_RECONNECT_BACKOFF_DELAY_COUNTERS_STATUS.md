# FIX45 — Gemini 4 Live model + reconnect backoff + delay-sample counters (04/12/2026)

**Base:** FIX44 (commit `75df78ae`, versionCode 28 / 1.2.23) — verified byte-identical to the GitHub tree before editing. **New version: versionCode 29 / versionName 1.2.24.**

## What changed

### 1. Main Live model: `gemini-3.5-live-translate-preview` → `gemini-4-live-translate`
- Verified 04/12 via the Gemini list-models API: `gemini-4-live-translate` exists exactly under this name (no version suffix) and supports `bidiGenerateContent`.
- The model name is a single constant — `ALADWebSocketManager.MODEL_NAME` / `MODEL_ID` (`"models/gemini-4-live-translate"`). **Rollback = change that one constant back to `gemini-3.5-live-translate-preview`.**
- The running model name is shown on the status line (MainScreen, under the status badge) via `DubbingSessionRepository.liveModelName`.
- ⚠️ **Not verified end-to-end from the VM:** the Live API needs the API key in the `?key=` query string, but the stored credential only swaps into the `x-goog-api-key` header, so a real Live session could not be opened from this VM (handshake 101 + pong work, but the server never sends `setupComplete` with header-only auth — the same result as the known-good 3.5 model, so it is an auth-placement limitation of the VM, not a model problem). The model name is verified as offered; the real-device test is the proof. If the new model misbehaves on the phone, roll back with the one-line change above.

### 2. Stall + reconnect (audit item #2)
- `STALL_TIMEOUT_MS`: 60 s → **30 s**. The FIX34 "speech flowing" condition is UNCHANGED — a quiet scene (music, action without dialogue) still does not count as a stall.
- Reconnect wait: fixed 2 s → **backoff 2 s → 4 s → 8 s** (capped at 8 s, attempts 1–5). The status line shows the wait and the attempt number: "Mất kết nối — nối lại sau Xs (lần n/5)".
- After 5 failed reconnects the message now names the real cause:
  - model gone (HTTP 404 / NOT_FOUND): "Model gemini-4-live-translate không còn tồn tại hoặc không gọi được — kiểm tra tên model rồi bật lại"
  - network down (DNS / connect failure, no HTTP response): "Mất mạng — kiểm tra mạng rồi bật lại"
  - anything else: "Mất kết nối Gemini — đã thử nối lại 5 lần, bật lại để thử tiếp"
- The model-gone signal is also shown immediately when detected (not only after 5 tries), and both failure flags are cleared on "Gemini Ready".
- `ALADWebSocketManager` additions: `isModelError()` (404 / NOT_FOUND), `isTransportError()` (UnknownHost / Connect / SocketTimeout / "Unable to resolve host" / "Failed to connect"), new callbacks `onModelNotFound` / `onNetworkError`. Key-error handling (FIX27) is unchanged.

### 3. Delay-sample counters + adjustable margin / floor / ceiling (audit item #3)
- HUD (MainScreen, under the status badge, while dubbing): **"Trễ hiện tại: X s • Mẫu trễ 60 s: n • Mẫu bị bỏ: m"** plus **"Model: gemini-4-live-translate"**.
  - "Mẫu trễ 60 s" = latency samples that moved the delay in the last 60 s.
  - "Mẫu bị bỏ" = samples skipped since session start: burst older than 20 s, no utterance seen yet, sentence outside 1–20 s (FIX39 tracker), or a sample below the 500 ms deadband (sample WAS fed to the EMA, only the UI update was skipped).
  - Counters reset at every session start. A rising "mẫu bị bỏ" with a flat "mẫu trễ 60 s" means the delay on screen is stale.
- Settings card **"6. Độ trễ tự động"** (new): margin (0–5 s, default 2 s), trễ tối thiểu (1–10 s, default 3 s), trễ tối đa (5–30 s, default 20 s). Changes apply **live mid-session** (service collector #8 → `LatencyEma.updateConfig` + `DubbingSessionRepository.setDelayBounds`), no restart needed. The EMA formula and the 500 ms deadband are UNCHANGED.
- `LatencyEma`: constructor params are now `var` + `updateConfig()` (with clamping, max > min enforced). `SentenceDurationTracker`: `takeDroppedCount()` drains rejected sentences. `DubbingSessionRepository`: `setDelayBounds()` replaces the hard-coded `coerceIn(3000, 20000)` in both delay setters.

## What did NOT change (frozen)
- ONE model only — no fallback model/service, no Groq, no Gemini text (item #1 was dropped by the user 21:33 04/12 and stays dropped).
- Key rotation during silence (5 min, quiet 3 s, keep 6 s audio), continuous delay measurement, separate audio channels, catch-up 1.20×/1.35× (external mode only), external-app mode, HeadphoneRouter + SpectralGate (FIX44), all FIX40–43 features.

## Files changed (vs FIX44)
- `app/src/main/kotlin/com/alad/app/core/network/ALADWebSocketManager.kt` — MODEL_NAME/MODEL_ID constants, model/transport error classification, new callbacks.
- `app/src/main/kotlin/com/alad/app/core/service/AudioDubbingForegroundService.kt` — stall 30 s, backoff, classified give-up message, model name on session start, delay prefs read + live collector, sample counters at all three drop points, seed delay uses live margin/floor/ceiling.
- `app/src/main/kotlin/com/alad/app/core/audio/LatencyEma.kt` — configurable margin/min/max + `updateConfig()`.
- `app/src/main/kotlin/com/alad/app/core/audio/SentenceDurationTracker.kt` — dropped-sentence counter.
- `app/src/main/kotlin/com/alad/app/core/audio/TvbVoiceDirector.kt` — comment only (model name).
- `app/src/main/kotlin/com/alad/app/data/repository/DubbingSessionRepository.kt` — live model name, delay bounds, sample counters.
- `app/src/main/kotlin/com/alad/app/data/repository/UserPreferencesRepository.kt` — `delay_margin_ms` / `delay_min_ms` / `delay_max_ms` keys.
- `app/src/main/kotlin/com/alad/app/presentation/main/MainViewModel.kt`, `MainScreen.kt` — HUD diagnostics.
- `app/src/main/kotlin/com/alad/app/presentation/settings/SettingsViewModel.kt`, `SettingsScreen.kt` — card 6 sliders.
- `app/build.gradle.kts` — versionCode 29, versionName 1.2.24.
- `README.md` — model name in the architecture diagram.
- `FIX45_RECONNECT_BACKOFF_DELAY_COUNTERS_STATUS.md` — this file.

## Phone test checklist
1. Install FIX45 (1.2.24), start a dub — status area shows **"Model: gemini-4-live-translate"** and the delay line with both counters.
2. Normal viewing: "Mẫu trễ 60 s" should climb while dialogue flows; "Mẫu bị bỏ" stays low (a few per minute from deadband skips is normal).
3. Turn off the network mid-dub (or let a key die): Live should go quiet, then reconnect — first retry after ~2 s, then ~4 s, then ~8 s (status line shows the countdown). Stall reconnect should now fire after ~30 s of dead Live, not 60 s.
4. Settings → "6. Độ trễ tự động": drag margin to 1 s — lip-sync should tighten; set it back to 2 s if the voice starts lagging behind the lips. Drag sàn/trần and watch the "Trễ hiện tại" value respect the new bounds.
5. If `gemini-4-live-translate` fails to connect or produces no translation at all while the 3.5 model worked: roll back by changing `MODEL_NAME` in `ALADWebSocketManager.kt` to `gemini-3.5-live-translate-preview` (one line) — and report the exact error text the status line showed.
