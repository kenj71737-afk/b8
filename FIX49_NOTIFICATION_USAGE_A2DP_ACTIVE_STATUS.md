# FIX49 — Notification usage + active A2DP device (v1.2.28)

- Base: FIX48 (`dddb3657`, branch `alda-fix47-gemini4-only`, v1.2.27).
- Scope: fix the OriginOS routing override the user proved with the
  phone test 23:44 04/12 — both tracks pinned PINNED yet still on the
  speaker ("Đã ghim nhưng hệ thống vẫn phát giọng lồng ra loa ngoài
  (ROM ghi đè?)" + "…tiếng nền…" + diagnostics "Giọng lồng → Loa ngoài
  • Tiếng nền → Loa ngoài"). The FIX48 diagnosis was right; this build
  is the step the FIX44/FIX46 docs named: change the routing strategy
  the ROM overrides, and assert the earphones as the active A2DP device.
- NOT in this build: splitting the alarm/notification channel for
  separate speaker/earphone volumes (breaks FIX29 — the original can
  no longer be muted and the dub could be re-captured into an echo
  loop); SCO / `setCommunicationDevice` (mono, low quality, breaks the
  film's A2DP stream); `FLAG_BYPASS_MUTE` / `FLAG_BYPASS_INTERRUPTION_POLICY`
  (hidden `@SystemApi`, not callable from a normal app).

## 0. Research — why the pin failed, and the two directions

The FIX48 phone test proved `AudioTrack.setPreferredDevice` can return
success while the ROM still plays the track out of the speaker. The
Android docs confirm the pin is only a hint: `AudioRouting.getPreferredDevice()`
"is not guaranteed to correspond to the actual device being used for
playback". So a stronger pin was never the answer — the answer is a
routing *strategy* the ROM does not override.

Direction (a) — pin via a `BluetoothAdapter` device (the FIX46 doc's
named next step): `BluetoothA2dp.setActiveDevice(BluetoothDevice)`.
Verified against AOSP `BluetoothA2dp.java` (current master): it is a
public API since API 29 (= this app's minSdk) annotated
`@RequiresPermission(BLUETOOTH_CONNECT)` (+ `@UnsupportedAppUsage`) —
it does NOT need `BLUETOOTH_PRIVILEGED` (that is only for the
connection-policy APIs). It sets the system-wide active A2DP device,
which is what the media strategy routes to. BUT it is only a
supporting layer: in the normal single-earphones case the system
itself already activates a lone newly-connected A2DP device
(`A2dpService.setActiveDevice` on connect), so on the user's phone it
is usually a no-op — and it cannot fix a ROM that overrides the
alarm strategy for every device. Verdict: implement, as the
escalation / safety net for "connected but not active".

Direction (b) — change the usage so the strategy changes. Verified
against AOSP `AudioPolicyManager.getStrategyForAttr` and
`AudioAttributes.toLegacyStreamType`:

| usage | strategy | volume stream |
| --- | --- | --- |
| `USAGE_ALARM` (until FIX48) | `STRATEGY_SONIFICATION` — routes to the speaker by default; this is the branch OriginOS forces | `STREAM_ALARM` |
| `USAGE_NOTIFICATION` (FIX49) | `STRATEGY_SONIFICATION_RESPECTFUL` — "if media is playing, route to the SAME device as the media" (the BT earphones while the film plays); re-evaluated whenever music starts/stops | `STREAM_NOTIFICATION` |
| `USAGE_ASSISTANT` (rejected) | also `STRATEGY_MEDIA`, and the non-alarm mode already proves non-alarm usages reach the earphones — BUT `toLegacyStreamType` has no `USAGE_ASSISTANT` case, so it falls to `default:` → `STREAM_MUSIC`. Alarm mode sets `STREAM_MUSIC = 0` to mute the film, which would silence the dub too. A straight swap to ASSISTANT is dead. | `STREAM_MUSIC` |
| `USAGE_MEDIA` (rejected) | `STRATEGY_MEDIA` — but the capture config matches `USAGE_MEDIA/GAME/UNKNOWN`, so the dub would be re-captured into an echo loop (FIX29). | `STREAM_MUSIC` |

Verdict: (b) with `USAGE_NOTIFICATION` is the primary fix. It keeps
everything the alarm stream was chosen for — its own volume stream
(set/restored with the same formula as before), not in the capture
list (no echo), `STREAM_MUSIC = 0` still mutes the film — and changes
only the strategy, from the one OriginOS forces to the speaker to the
one that follows the media device. In-app proof the override is
strategy-specific, not a blanket speaker force: the FIX47 session's
dub track (ALARM) DID reach the earphones, and the non-alarm
`USAGE_ASSISTANT` tracks always do.

## 1. Primary fix: alarm-mode tracks use USAGE_NOTIFICATION

- Both tracks, in all three creation sites: `AudioPlayerManager.start()`
  (session start), `AudioPlayerManager.switchToAlarmStream()` (mid-session
  delayed-background switch), `BackgroundAudioPlayer.start()`.
- The volume stream follows the usage: `STREAM_ALARM` →
  `STREAM_NOTIFICATION` in `start()`, `switchToAlarmStream()` and
  `stop()` (save / set / restore). The mapping is unchanged —
  `alarmTargetFor()` still rounds and floors at 2 steps (FIX48);
  the max is read dynamically from the notification stream, like the
  alarm stream before it. Volume keys during the session adjust the
  notification stream (the active stream), as they adjusted the alarm
  stream before.
- Naming: the MODE is still called "alarm mode" in code and UI
  (`alarmMode`, `useAlarmStream`, `switchToAlarmStream`,
  `alarmTargetFor`, `initialAlarmVolume`/`maxAlarmVolume`) — only the
  stream/usage changed. The user-facing strings that said "kênh báo
  thức" now say "kênh thông báo" (service status lines,
  `MainScreen` filter toggle description). The mode toggle itself is
  unchanged.
- Files: `AudioPlayerManager.kt`, `BackgroundAudioPlayer.kt`,
  `AudioDubbingForegroundService.kt` (status strings + comments),
  `MainScreen.kt` (string + comment), `AudioCaptureManager.kt`
  (comment: the notification usage is deliberately NOT in the capture
  list, like the alarm usage before it).

## 2. Supporting layer: A2dpActivator (BluetoothA2dp.setActiveDevice)

- New class `A2dpActivator` in `HeadphoneRouter.kt` (same package, no
  new file). `activate()` gets the A2DP profile proxy
  (`BluetoothAdapter.getProfileProxy`, async), finds the connected
  A2DP device matching the earphones `HeadphoneRouter.findHeadphones`
  sees (by MAC address, then by name, then the single connected
  device), records the previous active device the first time, and
  calls `setActiveDevice(target)`. Idempotent — already-active is a
  no-op, logged as such. `close()` restores the previous active device
  (only when there was one; when there was none the earphones stay
  active — the user is wearing them) and releases the proxy. A
  `closed` guard releases a proxy that connects after the session
  stopped instead of activating it.
- Wiring (service): created + activated once at session start in alarm
  mode; re-asserted after `switchToAlarmStream()` (the dub track was
  just rebuilt); closed in `stopDubbing()`. Needs no new permission:
  `BLUETOOTH_CONNECT` only (FIX46), already declared + requested.
- Files: `HeadphoneRouter.kt` (`A2dpActivator`),
  `AudioDubbingForegroundService.kt` (field, start, switch, stop).

## 3. Escalation: the ROM-override diagnosis now answers back

- Both players expose `isRomOverrideSuspected` (true once the FIX48
  diagnosis fired — pin PINNED but still on the speaker twice in a
  row). The service watchdog, after the periodic re-pin, re-asserts
  the earphones as the active A2DP device once per override episode
  (resets when the override clears, so a later override escalates
  again). The FIX48 diagnostics are unchanged: the red "ROM ghi đè?"
  lines and the "Giọng lồng → … • Tiếng nền → …" line still report
  the ground truth from `getRoutedDevice()` — after this fix they must
  read "Tai nghe Bluetooth" and the red lines must disappear.
- The override log lines now say USAGE_NOTIFICATION (was USAGE_ALARM).
- Files: `AudioPlayerManager.kt`, `BackgroundAudioPlayer.kt`
  (`isRomOverrideSuspected`), `AudioDubbingForegroundService.kt`
  (watchdog escalation).

## 4. Unchanged from FIX48

- Periodic re-pin ~10 s, per-player warning slots, routed-device
  diagnostics, alarm-volume formula (round, floor 2 nấc), single gain
  application (makeup 1.35), model `gemini-4-live-translate`, stall
  60 s, reconnect fixed 2 s, no delay-sample counting, no "6. Độ trễ
  tự động" card, `BLUETOOTH_CONNECT` permission. No channel split, no
  SCO, no `setCommunicationDevice`.

## 5. If the override fires on the notification usage too

The phone test decides. If the red "ROM ghi đè?" lines still appear
on FIX49, the ROM overrides the respectful strategy as well, and the
next build's candidate is the media-strategy route: `USAGE_ASSISTANT`
(STRATEGY_MEDIA, proven to reach the earphones) with the volume
problem solved separately — e.g. muting the film another way than
`STREAM_MUSIC = 0`, or `FLAG_BYPASS_MUTE` if a callable path exists.
That is a bigger redesign; do not attempt it on the strength of this
build's logs alone — report the exact red line + diagnostics line.

## 6. Phone test (FIX49)

1. Install FIX49 over FIX48 (v1.2.28, versionCode 33). No new
   permission prompt — `BLUETOOTH_CONNECT` was granted for FIX47/48.
2. Connect the wireless earphones, start dubbing in alarm mode, play
   a film. Expected: dub voice + background in the earphones, phone
   speaker silent, both red "ROM ghi đè?" lines GONE, diagnostics
   line reads "Giọng lồng → Tai nghe Bluetooth • Tiếng nền → Tai
   nghe Bluetooth".
3. If a red line is still there, report it verbatim + the diagnostics
   line — that is the verdict for §5, not a retry.
4. Also check: volume keys still change the dub loudness; stopping
   the dub restores the previous volumes; unplugging the earphones
   mid-session still moves the audio to the speaker (device callback),
   and plugging them back moves it back.
