package com.dublive.live.core.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * FIX44 — route the alarm-mode tracks (dub voice + delayed background)
 * to connected earphones instead of the phone speaker.
 *
 * FIX49: the tracks used USAGE_ALARM until FIX48, and Android routes
 * USAGE_ALARM to the speaker by default (an alarm must wake you even
 * with earphones in) — OriginOS even overrides a successful pin and
 * keeps the alarm usage on the speaker (FIX48 diagnosis, confirmed on
 * the phone). Since FIX49 the tracks use USAGE_NOTIFICATION, whose
 * strategy follows the media device, but the pin is still needed so a
 * track lands on the earphones even before/after media starts, and on
 * wired/USB earphones. [AudioTrack.setPreferredDevice] (API 31+) lets
 * a track pin itself to a specific output device; this helper finds the
 * connected earphones (wired headset/headphones, USB headset, then
 * Bluetooth A2DP) and pins the track to them. When no earphones are
 * connected it is a no-op and the system default routing applies.
 * Re-apply on every track rebuild (switchToAlarmStream) and on device
 * changes via [registerCallback], so plugging/unplugging earphones
 * mid-session takes effect without restarting the dub.
 *
 * FIX46 — the FIX44 pin never saw wireless earphones: from Android 12
 * (API 31) [AudioManager.getDevices] hides Bluetooth devices unless
 * the app holds BLUETOOTH_CONNECT, and the app never declared or
 * requested that permission, so [findHeadphones] returned null and
 * [routeTrack] failed silently (both callers ignored the Boolean).
 * [routeTrackDetailed] now returns WHY routing failed so the UI can
 * tell "Bluetooth permission missing" apart from "no earphones" and
 * from a real pin failure, and [findHeadphones] logs the output
 * device types it actually saw when it finds nothing.
 */
object HeadphoneRouter {
    private const val TAG = "HeadphoneRouter"

    /** Earphone device types, in preference order. */
    private val PRIORITY = listOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
    )

    /** Why a track ended up (not) pinned to earphones. */
    enum class RoutingOutcome {
        /** Track pinned to the earphones found. */
        PINNED,
        /** No earphone-type device is connected; speaker is expected. */
        NO_EARPHONES,
        /** A Bluetooth A2DP output is on but BLUETOOTH_CONNECT is not
         *  granted, so getDevices() hides it and no pin is possible. */
        NO_BLUETOOTH_PERMISSION,
        /** An earphone was found but setPreferredDevice failed (or the
         *  API is unavailable below API 31). */
        PIN_FAILED
    }

    /** True when the app may see Bluetooth devices in getDevices(). */
    fun hasBluetoothPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Best-effort check whether a Bluetooth A2DP output is currently
     * on. Uses the deprecated [AudioManager.isBluetoothA2dpOn] on
     * purpose: it needs no permission (unlike getDevices() /
     * BluetoothAdapter queries, which hide Bluetooth without
     * BLUETOOTH_CONNECT), so it is the only signal available while
     * the permission is missing. May be stale on some ROMs — treat
     * it as a hint, never as proof.
     */
    @Suppress("DEPRECATION")
    fun isBluetoothA2dpOn(audioManager: AudioManager): Boolean {
        return try {
            audioManager.isBluetoothA2dpOn
        } catch (e: Exception) {
            Log.w(TAG, "isBluetoothA2dpOn failed", e)
            false
        }
    }

    /**
     * FIX48 — which device [track] is actually playing through right
     * now (AudioTrack.getRoutedDevice, API 31+), in plain words for
     * the diagnostics line. This is the ground truth for the next
     * phone test: a pin can report success while the ROM still plays
     * the track out of the speaker (OriginOS override, FIX44 doc),
     * and only the routed device tells the two apart.
     */
    fun routedDeviceLabel(track: AudioTrack?): String {
        if (track == null) return "chưa có track"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "không rõ (API < 31)"
        return try {
            val device = track.routedDevice ?: return "không rõ"
            val name = device.productName?.toString()?.takeIf { it.isNotBlank() } ?: ""
            when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Loa ngoài"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> if (name.isEmpty()) "Tai nghe Bluetooth" else "Tai nghe Bluetooth ($name)"
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> if (name.isEmpty()) "Tai nghe dây" else "Tai nghe dây ($name)"
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE -> if (name.isEmpty()) "Tai nghe USB" else "Tai nghe USB ($name)"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Tai nghe (cuộc gọi)"
                else -> typeName(device.type)
            }
        } catch (e: Exception) {
            Log.w(TAG, "getRoutedDevice failed", e)
            "không rõ"
        }
    }

    /** FIX48 — true when [track] is actually playing through an
     *  earphone-type device right now (not just pinned on paper). */
    fun isRoutedToEarphones(track: AudioTrack?): Boolean {
        if (track == null) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            val device = track.routedDevice
            device != null && device.type in PRIORITY
        } catch (e: Exception) {
            false
        }
    }

    private fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        else -> "type=$type"
    }

    /** First connected earphone-type output device, or null. */
    fun findHeadphones(audioManager: AudioManager): AudioDeviceInfo? {
        val devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (e: Exception) {
            Log.w(TAG, "getDevices failed", e)
            return null
        }
        for (type in PRIORITY) {
            val found = devices.firstOrNull { it.type == type }
            if (found != null) return found
        }
        // FIX46: log what the system actually returned, so "no
        // earphones" can be told apart from "Bluetooth hidden by a
        // missing BLUETOOTH_CONNECT permission" in the log.
        Log.i(
            TAG,
            "No earphones found; outputs: " +
                devices.joinToString(", ") { "${typeName(it.type)}(${it.productName})" }
        )
        return null
    }

    /**
     * Pin [track] to the connected earphones, if any (API 31+).
     * Returns [RoutingOutcome.PINNED] when the track was pinned and
     * the reason otherwise — never fail silently.
     */
    fun routeTrackDetailed(
        track: AudioTrack?,
        audioManager: AudioManager,
        context: Context
    ): RoutingOutcome {
        if (track == null) return RoutingOutcome.PIN_FAILED
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            Log.w(TAG, "setPreferredDevice needs API 31+")
            return RoutingOutcome.PIN_FAILED
        }
        val device = findHeadphones(audioManager)
        if (device == null) {
            // FIX46: no earphone-type device visible. If Bluetooth
            // A2DP is on but the permission is missing, the wireless
            // earphones are connected yet hidden from getDevices().
            return if (!hasBluetoothPermission(context) &&
                isBluetoothA2dpOn(audioManager)
            ) {
                Log.w(
                    TAG,
                    "Bluetooth A2DP is on but BLUETOOTH_CONNECT is not " +
                        "granted — wireless earphones are hidden from getDevices()"
                )
                RoutingOutcome.NO_BLUETOOTH_PERMISSION
            } else {
                RoutingOutcome.NO_EARPHONES
            }
        }
        return try {
            val ok = track.setPreferredDevice(device)
            Log.i(TAG, "Routed track to ${device.productName} (type=${device.type}): $ok")
            if (ok) RoutingOutcome.PINNED else RoutingOutcome.PIN_FAILED
        } catch (e: Exception) {
            Log.w(TAG, "setPreferredDevice failed", e)
            RoutingOutcome.PIN_FAILED
        }
    }

    /**
     * Watch for earphones being plugged/unplugged; [onChange] runs on
     * the main thread. Returns the callback to pass to
     * [unregisterCallback], or null when the API is unavailable.
     */
    fun registerCallback(audioManager: AudioManager, onChange: () -> Unit): AudioDeviceCallback? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                onChange()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                onChange()
            }
        }
        return try {
            audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
            callback
        } catch (e: Exception) {
            Log.w(TAG, "registerAudioDeviceCallback failed", e)
            null
        }
    }

    fun unregisterCallback(audioManager: AudioManager?, callback: AudioDeviceCallback?) {
        if (audioManager == null || callback == null) return
        try {
            audioManager.unregisterAudioDeviceCallback(callback)
        } catch (_: Exception) {
        }
    }
}

