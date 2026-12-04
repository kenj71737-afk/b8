# FIX47 — Gemini 4 Live model only, on FIX44 base (v1.2.26)

- Date: 04/12/2026. Branch: `alda-fix47-gemini4-only` (from FIX44 commit
  `75df78aeda8ff3b2baa2bc94921fda32c05f7970`), tag `v1.2.26-fix47` for the build.
  Main was NOT touched: FIX45 (`8bdca66c`) and FIX46 (`c21977b9`) stay on main.
- Change: exactly ONE functional change — the Live model in
  `ALADWebSocketManager.kt` (`put("model", ...)` in the setup payload) from
  `models/gemini-3.5-live-translate-preview` to `models/gemini-4-live-translate`.
  Version bumped to 1.2.26 / versionCode 31. Nothing else changed.
- NOT included (deliberately, user decision 22:43 04/12):
  - FIX45: stall 60 s → 30 s, reconnect backoff 2 s → 4 s → 8 s, real-cause
    give-up message, HUD "Mẫu trễ 60 s / Mẫu bị bỏ" counters, Settings card
    "6. Độ trễ tự động", status line showing the model name.
  - FIX46: `BLUETOOTH_CONNECT` permission (manifest + runtime request),
    `routeTrackDetailed()`, red routing warning line. Wireless (Bluetooth)
    earphones in alarm mode still leak to the phone speaker exactly as in
    FIX44 — use FIX46 if that matters.
- Model verification: `gemini-4-live-translate` confirmed present in the
  connected key's model list (04/12, exact string, no version suffix);
  `gemini-3.5-live-translate-preview` still listed too. The list-models API
  returns no `supportedMethods` for any Live model (including the working
  3.5 one), so `bidiGenerateContent` support is not provable from the list
  call — the live session test on the phone is the real check. Rollback to
  the old model is one line: the `put("model", ...)` string above.
- Test on the phone: install over FIX44 (1.2.23), watch a film and compare
  the wait for the first translated sentence against FIX44 (Google's numbers:
  3.20 s on 3.5 Live Translate → 1.83 s on 4 Live Translate).
