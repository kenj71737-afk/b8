# FIX47 — Gemini 4 Live model + Bluetooth headphone fix, on FIX44 base (v1.2.26)

- Date: 04/12/2026. Branch: `alda-fix47-gemini4-only` (from FIX44 commit
  `75df78aeda8ff3b2baa2bc94921fda32c05f7970`), tag `v1.2.26-fix47` for the
  build. Main was NOT touched: FIX45 (`8bdca66c`) and FIX46 (`c21977b9`)
  stay on main.
- Scope (user decision 22:43 + 22:47 04/12): FIX44 base + TWO changes only —
  (1) the Live model, (2) the Bluetooth headphone fix ported from FIX46.
  NOTHING from FIX45.

## 1. Model: Gemini 3.5 → 4

- Exactly one functional line in
  `ALADWebSocketManager.kt` (`put("model", ...)` in the setup payload):
  `models/gemini-3.5-live-translate-preview` →
  `models/gemini-4-live-translate`. Version bumped to 1.2.26 / versionCode 31.
- Model verification: `gemini-4-live-translate` confirmed present in the
  connected key's model list (04/12, exact string, no version suffix);
  `gemini-3.5-live-translate-preview` still listed too. The list-models API
  returns no `supportedMethods` for any Live model (including the working
  3.5 one), so `bidiGenerateContent` support is not provable from the list
  call — the live session test on the phone is the real check. Rollback to
  the old model is one line: the `put("model", ...)` string above.

## 2. Bluetooth headphone fix — ported from FIX46 (commit `c21977b9`)

- Port source: diff FIX45 → FIX46 (11 files). 5 files copied wholesale
  (FIX45 never touched them): `AndroidManifest.xml`, `MainActivity.kt`,
  `AudioPlayerManager.kt`, `BackgroundAudioPlayer.kt`, `HeadphoneRouter.kt`
  (+ the FIX46 status doc, kept for the record).
- 4 files ported by hand because FIX45 also touched them (FIX46 hunks
  applied onto the FIX44 versions, anchors verified one by one):
  `AudioDubbingForegroundService.kt` (ACTION_REAPPLY_ROUTING +
  `onRoutingWarning` wired at all 3 player-creation sites),
  `DubbingSessionRepository.kt` (`routingWarning` flow + cleared on reset),
  `MainViewModel.kt` (`routingWarning` flow after `statusMessage`),
  `MainScreen.kt` (`routingWarning` collected + red warning Text placed
  directly under the status badge — in FIX46 it sat in the FIX45 delay
  counters column, which does not exist on FIX44).
- What it does (same as FIX46): `BLUETOOTH_CONNECT` permission (manifest
  + runtime request with Toast, API ≥ 31); `onResume()` re-pins the running
  tracks via `ACTION_REAPPLY_ROUTING` when the grant appears mid-session;
  `HeadphoneRouter.routeTrackDetailed()` reports `PINNED` /
  `NO_EARPHONES` / `NO_BLUETOOTH_PERMISSION` / `PIN_FAILED`; a red warning
  line shows under the status badge while dubbing when the dub/background
  cannot be pinned to earphones.
- Deliberately NOT done (as in FIX46): no `USAGE_MEDIA` for the dub track
  (alarm mode would mute it + capture echo); no `setCommunicationDevice()` /
  SCO (mono, breaks A2DP).
- Port conflicts resolved: none were real conflicts — every FIX46 hunk had
  an intact anchor in FIX44 except the two UI anchor points (MainScreen
  warning placement, MainViewModel insertion point), which were adapted as
  noted above. Verified: every non-blank line added by FIX46 is present in
  FIX47 (MainScreen warning block identical except indentation), and no
  FIX45 line leaked in (no `STALL_TIMEOUT_MS = 30000`, no backoff, no
  delay-sample counters, no "6. Độ trễ tự động" settings card).

## NOT included (deliberately, user decision)

- FIX45: stall 60 s → 30 s, reconnect backoff 2 s → 4 s → 8 s, real-cause
  give-up message, HUD "Mẫu trễ 60 s / Mẫu bị bỏ" counters, Settings card
  "6. Độ trễ tự động", status line showing the model name. Stall stays at
  60 s, reconnect stays at a fixed 2 s, as in FIX44.

## Phone test

1. Install FIX47 over FIX44 (1.2.23) — it already contains the FIX46
   Bluetooth fix, so FIX46 itself is not needed.
2. Open the app: the first connect must show the Bluetooth permission
   dialog → tap Allow.
3. Connect wireless earphones, dub in external-app mode + voice filter
   (alarm mode): dub + background must be in the earphones, phone
   speaker silent. Unplug/re-plug earphones mid-session: the dub follows
   without restarting.
4. Deny the Bluetooth permission: the app must show the red
   "Chưa cấp quyền Bluetooth — giọng lồng đang ra loa ngoài" line under
   the status badge instead of failing silently; granting it later in
   Settings and returning to the app must move the dub into the earphones
   without restarting the dub.
5. Watch a film and compare the wait for the first translated sentence
   against FIX44 (Google's numbers: 3.20 s on 3.5 Live Translate →
   1.83 s on 4 Live Translate).
