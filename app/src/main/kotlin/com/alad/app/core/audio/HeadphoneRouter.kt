package com.alad.app.core.audio

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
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

/**
 * FIX49 — supporting layer for the OriginOS routing override: make the
 * connected Bluetooth A2DP earphones the system-wide ACTIVE A2DP device
 * ([BluetoothA2dp.setActiveDevice]).
 *
 * Why this is only the supporting layer, not the fix: the primary fix is
 * the usage switch (alarm-mode tracks now use USAGE_NOTIFICATION, whose
 * STRATEGY_SONIFICATION_RESPECTFUL follows the media device). The media
 * device is the active A2DP device, so asserting it covers the
 * "earphones connected but not the active device" case — and gives the
 * watchdog something to escalate to when the ROM-override diagnosis
 * fires. In the normal single-earphones case this is a no-op: the
 * system itself activates a lone newly-connected A2DP device
 * (A2dpService.setActiveDevice on connect), so expect "already the
 * active A2DP device" in the log, not a switch.
 *
 * Permission (verified against AOSP BluetoothA2dp.java):
 * [BluetoothA2dp.setActiveDevice] is a public API (since API 29 = this
 * app's minSdk) annotated `@RequiresPermission(BLUETOOTH_CONNECT)` —
 * it does NOT need BLUETOOTH_PRIVILEGED (that is only for the
 * connection-policy APIs). The app already holds BLUETOOTH_CONNECT
 * (FIX46). No SCO / setCommunicationDevice is involved: the audio
 * stays stereo A2DP.
 *
 * Lifecycle: the service owns one instance per session — [activate] at
 * session start (alarm mode) and on ROM-override escalation, [close]
 * on stop (restores the previous active device when there was one;
 * when there was none, the earphones stay active — the user is wearing
 * them, and the system would have activated them on connect anyway).
 * [activate] is idempotent and safe to call again mid-session.
 */
class A2dpActivator(private val context: Context, private val audioManager: AudioManager) {

    companion object {
        private const val TAG = "A2dpActivator"
    }

    private var proxy: BluetoothA2dp? = null
    private var proxyPending = false
    private val pendingCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var previousActive: BluetoothDevice? = null
    private var previousRecorded = false
    // FIX49: set by close() — a proxy that connects after the session
    // stopped must be released at once, never activated.
    private var closed = false

    /**
     * Make the connected A2DP earphones the active A2DP device.
     * Asynchronous ([BluetoothAdapter.getProfileProxy] is async);
     * [onDone] reports whether the earphones ended up active.
     * Returns false immediately when there is nothing to activate
     * (no Bluetooth, no permission, no A2DP earphones found).
     */
    fun activate(onDone: (Boolean) -> Unit = {}) {
        if (closed) {
            onDone(false)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.i(TAG, "FIX49: setActiveDevice needs API 29+")
            onDone(false)
            return
        }
        if (!HeadphoneRouter.hasBluetoothPermission(context)) {
            Log.w(TAG, "FIX49: BLUETOOTH_CONNECT missing — cannot assert active A2DP device")
            onDone(false)
            return
        }
        val adapter = try {
            context.getSystemService(BluetoothManager::class.java)?.adapter
        } catch (e: Exception) {
            Log.w(TAG, "FIX49: BluetoothManager unavailable", e)
            null
        }
        if (adapter == null || !adapter.isEnabled) {
            Log.i(TAG, "FIX49: Bluetooth off or unavailable — no active-device assert")
            onDone(false)
            return
        }
        proxy?.let { runActivation(it, onDone); return }
        pendingCallbacks += onDone
        if (proxyPending) return
        proxyPending = true
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                proxyPending = false
                this@A2dpActivator.proxy = proxy as? BluetoothA2dp
                val callbacks = pendingCallbacks.toList()
                pendingCallbacks.clear()
                val p = this@A2dpActivator.proxy
                if (p == null) {
                    Log.w(TAG, "FIX49: A2DP proxy connected as the wrong profile")
                    callbacks.forEach { it(false) }
                    return
                }
                if (closed) {
                    // Session already stopped while the proxy was
                    // connecting — release it, never activate.
                    try {
                        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                        adapter?.closeProfileProxy(BluetoothProfile.A2DP, p)
                    } catch (_: Exception) {
                    }
                    this@A2dpActivator.proxy = null
                    callbacks.forEach { it(false) }
                    return
                }
                var result = false
                try {
                    result = runActivation(p)
                } catch (e: Exception) {
                    Log.w(TAG, "FIX49: activation failed", e)
                }
                callbacks.forEach { it(result) }
            }

            override fun onServiceDisconnected(profile: Int) {
                proxy = null
            }
        }
        try {
            adapter.getProfileProxy(context, listener, BluetoothProfile.A2DP)
        } catch (e: Exception) {
            proxyPending = false
            val callbacks = pendingCallbacks.toList()
            pendingCallbacks.clear()
            Log.w(TAG, "FIX49: getProfileProxy failed", e)
            callbacks.forEach { it(false) }
        }
    }

    /**
     * The actual switch, given a connected A2DP proxy. Matches the
     * earphones [HeadphoneRouter] sees (by MAC address, then by name,
     * then the single connected device) against the profile's connected
     * devices and makes that device active. Records the previous active
     * device the first time, for [restorePrevious].
     */
    private fun runActivation(proxy: BluetoothA2dp, onDone: (Boolean) -> Unit = {}) {
        val result = runActivation(proxy)
        onDone(result)
    }

    private fun runActivation(proxy: BluetoothA2dp): Boolean {
        val headphones = HeadphoneRouter.findHeadphones(audioManager)
        if (headphones == null || headphones.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
            Log.i(
                TAG,
                "FIX49: no Bluetooth A2DP earphones to activate " +
                    "(found=${headphones?.let { it.type } ?: "none"})"
            )
            return false
        }
        val connected = try {
            proxy.connectedDevices
        } catch (e: Exception) {
            Log.w(TAG, "FIX49: getConnectedDevices failed", e)
            return false
        }
        val target = connected.firstOrNull { it.address == headphones.address }
            ?: connected.firstOrNull { it.name == headphones.productName?.toString() }
            ?: connected.singleOrNull()
        if (target == null) {
            Log.w(
                TAG,
                "FIX49: A2DP earphones visible to AudioManager but not " +
                    "connected via BluetoothA2dp (connected=${connected.size})"
            )
            return false
        }
        val current = try {
            proxy.activeDevice
        } catch (e: Exception) {
            Log.w(TAG, "FIX49: getActiveDevice failed", e)
            null
        }
        if (current?.address == target.address) {
            Log.i(TAG, "FIX49: ${target.name} is already the active A2DP device")
            return true
        }
        if (!previousRecorded) {
            previousActive = current
            previousRecorded = true
        }
        return try {
            val ok = proxy.setActiveDevice(target)
            Log.i(
                TAG,
                "FIX49: setActiveDevice(${target.name}, ${target.address}) -> $ok " +
                    "(was ${current?.name ?: "none"})"
            )
            ok
        } catch (e: Exception) {
            Log.w(TAG, "FIX49: setActiveDevice failed", e)
            false
        }
    }

    /**
     * Best-effort: hand the active A2DP device back to whatever it was
     * before this session. Only restores when there WAS a previous
     * active device — when there was none (earphones connected but not
     * active), the earphones stay active: the user is wearing them.
     */
    fun restorePrevious() {
        val p = proxy ?: return
        val prev = previousActive
        if (prev == null) {
            Log.i(TAG, "FIX49: no previous active A2DP device to restore — leaving earphones active")
            return
        }
        try {
            val ok = p.setActiveDevice(prev)
            Log.i(TAG, "FIX49: restored previous active A2DP device ${prev.name} -> $ok")
        } catch (e: Exception) {
            Log.w(TAG, "FIX49: restoring previous active device failed", e)
        }
    }

    /** Restore the previous active device (if any) and release the
     *  profile proxy. Call once when the session stops. */
    fun close() {
        closed = true
        restorePrevious()
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            proxy?.let { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) }
        } catch (e: Exception) {
            Log.w(TAG, "FIX49: closeProfileProxy failed", e)
        }
        proxy = null
    }
}
