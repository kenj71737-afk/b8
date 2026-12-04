# FIX46 — Bluetooth permission for wireless headphone routing (v1.2.25)

- Date: 04/12/2026 ~22:30 VN. Base: FIX45 commit `8bdca66c` (v1.2.24), verified byte-identical (101 blobs) before editing.
- User report (22:18 04/12): wearing wireless earphones, the dub voice could not be heard — it played out of the phone speaker. Investigation: `hidden_files/alda-bluetooth-headphone-routing-2026-12-04.md`.

## Root cause

In alarm mode the dub track (`USAGE_ALARM`) is routed to the phone speaker by default; FIX44 pins it to earphones with `AudioTrack.setPreferredDevice` via `HeadphoneRouter.findHeadphones()`. But from Android 12 (API 31) `AudioManager.getDevices()` hides Bluetooth devices unless the app holds `BLUETOOTH_CONNECT` — and the app never declared or requested that permission (manifest had no Bluetooth permission at all, targetSdk 34, user on Android 16). So `findHeadphones()` never saw `TYPE_BLUETOOTH_A2DP`, `routeTrack()` returned false, and both callers ignored the return value — the failure was completely silent. Wired earphones worked (no permission needed), which is why FIX44 could pass a wired test and still fail on wireless.

## Changes

1. **Manifest** (`app/src/main/AndroidManifest.xml`): added
   `BLUETOOTH_CONNECT` + `BLUETOOTH`/`BLUETOOTH_ADMIN` with
   `maxSdkVersion="30"`.
2. **Runtime permission** (`MainActivity.kt:checkPermissionsAndConnect()`):
   `BLUETOOTH_CONNECT` is requested together with `RECORD_AUDIO` /
   `POST_NOTIFICATIONS` when API ≥ 31, with a short Toast explaining
   it ("Cấp quyền Bluetooth để giọng lồng vào tai nghe không dây").
   Denying it does NOT block dubbing — only wireless routing is lost.
   `onResume()` re-pins the running tracks (`ACTION_REAPPLY_ROUTING`)
   when the grant appears while dubbing (e.g. granted in Settings):
   a permission change fires no audio-device callback, so nothing
   else would retry the pin.
3. **Diagnostics, no more silent failure**
   (`HeadphoneRouter.kt`): new `routeTrackDetailed()` returns a
   `RoutingOutcome` — `PINNED`, `NO_EARPHONES`, `NO_BLUETOOTH_PERMISSION`
   (A2DP is on but the permission is missing, so the earphones are
   connected yet hidden), `PIN_FAILED`. `findHeadphones()` logs the
   output device types it actually saw when it finds nothing.
   `isBluetoothA2dpOn()` deliberately uses the deprecated
   `AudioManager.isBluetoothA2dpOn` — it needs no permission, so it is
   the only A2DP signal available while the permission is missing
   (best-effort hint, documented in code; may be stale on some ROMs).
4. **Status warning** (both players → service →
   `DubbingSessionRepository.routingWarning` → `MainViewModel` →
   `MainScreen`, shown in red under the status badge while dubbing):
   "Chưa cấp quyền Bluetooth — giọng lồng đang ra loa ngoài" (dub) /
   "…tiếng nền đang ra loa ngoài" (background), or "Không ghim được
   … sang tai nghe — đang ra loa ngoài" when the pin itself is
   refused. Cleared on `PINNED` / `NO_EARPHONES` and when the session
   ends. The players no longer ignore the routing result.
5. **Service** (`AudioDubbingForegroundService.kt`): new action
   `ACTION_REAPPLY_ROUTING` (re-pins both players); `onRoutingWarning`
   wired at all three player-creation sites (dub start, background
   start, FIX41 mid-session background rebuild).

## Deliberately NOT done

- **No `USAGE_MEDIA` for the dub track**: in alarm mode
  `STREAM_MUSIC = 0` would mute the dub, and the capture config
  matches `USAGE_MEDIA/GAME/UNKNOWN`, so the dub would be captured
  back as echo (breaks the FIX29 anti-echo design).
- **No `setCommunicationDevice()` / SCO**: mono, low quality, breaks
  the film's A2DP stream; the dub is media, not a call.
- **Residual risk (noted, not pre-fixed)**: the FIX44 doc warned the
  system may still override `setPreferredDevice` for alarm usage on
  some ROMs. If OriginOS still routes to the speaker after the
  permission is granted, the next step is pinning via a device from
  `BluetoothAdapter` (same permission) or another mechanism.

## Kept from FIX45 (unchanged)

Model `gemini-4-live-translate`, stall 30 s, reconnect backoff
2→4→8 s, HUD delay-sample counters, Settings "6. Độ trễ tự động",
key rotation during silence, single model, no fallback.

## Phone test

1. Install FIX46 (it already contains all of FIX45 — no need to
   install FIX45 first), open the app: the first connect must show
   the Bluetooth permission dialog → tap Allow.
2. Connect wireless earphones, dub in external-app mode + voice
   filter (alarm mode): dub + background must be in the earphones,
   phone speaker silent.
3. Unplug/re-plug earphones mid-session: the dub follows without
   restarting.
4. Deny the Bluetooth permission: the app must show the red
   "Chưa cấp quyền Bluetooth — giọng lồng đang ra loa ngoài" line
   under the status badge instead of failing silently; granting it
   later in Settings and returning to the app must move the dub
   into the earphones without restarting the dub.
