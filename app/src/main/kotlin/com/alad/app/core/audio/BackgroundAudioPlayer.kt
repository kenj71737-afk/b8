package com.alad.app.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * FIX29 (cách B) — plays the voice-filtered background of the other app's
 * audio (music + effects, dialogue removed by [VocalRemover]) while the
 * translated voice is dubbed over it.
 *
 * FIX49 — the track now uses USAGE_NOTIFICATION, not USAGE_ALARM:
 * in this mode the service mutes the other app by setting STREAM_MUSIC
 * to 0, so anything ALAD plays must leave the music stream — otherwise
 * the background and the dub would be muted along with the original.
 * The notification stream has its own volume, which AudioPlayerManager
 * sets to match the user's music loudness when the mode starts and
 * restores when it stops. The alarm stream was used until FIX48, but
 * OriginOS forces USAGE_ALARM (STRATEGY_SONIFICATION) to the speaker
 * even when setPreferredDevice reports success (FIX48 diagnosis,
 * confirmed on the phone 04/12); USAGE_NOTIFICATION maps to
 * STRATEGY_SONIFICATION_RESPECTFUL, which routes to the same device as
 * the playing media — the Bluetooth earphones while the film plays.
 *
 * The capture config (see AudioCaptureManager) only matches
 * USAGE_MEDIA/GAME/UNKNOWN, so this USAGE_NOTIFICATION output is never
 * re-captured — no feedback loop.
 *
 * [feedPcm] is called from the audio-capture thread; AudioTrack.write
 * blocks when the track buffer is full, which is the backpressure that
 * keeps playback in step with the capture (~100-250 ms behind the
 * picture — unnoticeable for background music and effects).
 *
 * FIX37: the player can also delay the audio ([setDelayMs]) and skip the
 * vocal filter ([setFilterEnabled]). In browser mode, when the site
 * blocks WebAudio (so the DelayNode can't delay the original audio), the
 * service falls back to system capture — the original audio then plays
 * live while the picture is delayed. This player replays the captured
 * audio delayed by the picture delay, so the background (music, effects,
 * ambient noise) matches the picture again; the live WebView audio is
 * muted and the dub voice rides the same notification stream (FIX49).
 * Filtered blocks are queued with their arrival time and a playback
 * block once it is due; blocks overdue by > 500 ms are dropped so a
 * delay decrease catches up instead of trailing behind.
 */
class BackgroundAudioPlayer(private val context: Context) {

    companion object {
        private const val TAG = "BackgroundAudioPlayer"
        const val SAMPLE_RATE = 48000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_STEREO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        /** One 10 ms stereo chunk at 48 kHz: 480 frames x 2 ch x 2 bytes. */
        private const val CHUNK_BYTES = 1920
    }

    private var audioTrack: AudioTrack? = null
    private var audioManager: AudioManager? = null
    // FIX44: route the notification-stream background to earphones
    // when they are connected (FIX49: was the alarm stream — the
    // notification usage follows the media device instead of being
    // forced to the speaker).
    private var deviceCallback: AudioDeviceCallback? = null
    private val vocalRemover = VocalRemover()

    @Volatile private var volumeRatio: Float = 1.0f
    @Volatile private var muted: Boolean = false

    /** FIX37: false = play the captured audio as-is (dialogue included);
     * true = remove centered dialogue first (FIX29 external mode). */
    @Volatile private var filterEnabled: Boolean = true

    /** FIX37: playback delay in ms (0 = live, as before). Read live by
     * the playback loop, so a delay change takes effect immediately. */
    @Volatile private var delayMs: Long = 0L

    private val delayQueue = DelayedAudioQueue()
    private var playbackScope: CoroutineScope? = null

    fun setFilterEnabled(enabled: Boolean) {
        filterEnabled = enabled
    }

    fun setDelayMs(ms: Long) {
        delayMs = ms.coerceIn(0L, 25000L)
    }

    /** Fired when the mono guard flips (mono film -> original passes
     * through unfiltered, or back to filtering). */
    var onPassthroughChanged: ((Boolean) -> Unit)? = null

    // Scratch buffers, reused every chunk (capture delivers 10 ms chunks).
    private val shortIn = ShortArray(CHUNK_BYTES / 2)
    private val shortOut = ShortArray(CHUNK_BYTES / 2)
    private val byteOut = ByteArray(CHUNK_BYTES)

    /** True while the input is (near-)mono and the original is passing
     * through unfiltered. */
    val isPassthrough: Boolean get() = vocalRemover.isPassthrough

    /** FIX46: warning text shown under the status badge when the
     *  background cannot be pinned to earphones (null = routing is
     *  fine / no earphones, speaker is expected). Set by the service. */
    var onRoutingWarning: ((String?) -> Unit)? = null

    /** FIX48: outcome of the last pin attempt, kept so the service
     *  watchdog can retry a track that missed its one-time pin
     *  (FIX47 report §3.2.1) instead of leaving it on the speaker
     *  for the whole session. */
    @Volatile var lastRoutingOutcome: HeadphoneRouter.RoutingOutcome? = null
        private set

    /** FIX48: consecutive watchdog observations where the pin
     *  reported PINNED but the track is still on the speaker — a
     *  ROM override (OriginOS, FIX44 doc). Only warned about after
     *  2 in a row, so a slow routing switch is never mistaken for
     *  an override. */
    private var overrideSuspectStreak = 0

    /** FIX49: true once the ROM-override diagnosis has fired (pin
     *  PINNED but the track is still on the speaker twice in a row).
     *  The service reads this to escalate: re-assert the earphones
     *  as the system-wide active A2DP device (A2dpActivator). */
    val isRomOverrideSuspected: Boolean get() = overrideSuspectStreak >= 2

    /** FIX44: pin the current track to connected earphones, if any.
     *  FIX46: the outcome is no longer ignored — a pin failure caused
     *  by the missing BLUETOOTH_CONNECT permission (or by the ROM
     *  overriding the pin) is reported to the UI instead of failing
     *  silently while the background plays out of the speaker. */
    private fun applyHeadphoneRouting() {
        val manager = audioManager ?: return
        val outcome = HeadphoneRouter.routeTrackDetailed(audioTrack, manager, context)
        // FIX48: remember the outcome for the periodic re-pin, and
        // drop any ROM-override suspicion on a fresh (non-PINNED)
        // outcome.
        lastRoutingOutcome = outcome
        if (outcome != HeadphoneRouter.RoutingOutcome.PINNED) overrideSuspectStreak = 0
        when (outcome) {
            HeadphoneRouter.RoutingOutcome.PINNED,
            HeadphoneRouter.RoutingOutcome.NO_EARPHONES -> onRoutingWarning?.invoke(null)
            HeadphoneRouter.RoutingOutcome.NO_BLUETOOTH_PERMISSION ->
                onRoutingWarning?.invoke("Chưa cấp quyền Bluetooth — tiếng nền đang ra loa ngoài")
            HeadphoneRouter.RoutingOutcome.PIN_FAILED ->
                onRoutingWarning?.invoke("Không ghim được tiếng nền sang tai nghe — đang ra loa ngoài")
        }
    }

    /** FIX48: which device this track is actually playing through
     *  right now (for the diagnostics line in the UI). */
    fun routedDeviceLabel(): String = HeadphoneRouter.routedDeviceLabel(audioTrack)

    /**
     * FIX48: periodic re-pin, called by the service watchdog about
     * every 10 s — same logic as AudioPlayerManager.tryRepinIfNeeded
     * (one-time pin miss no longer sticks the background on the
     * speaker for the whole session; a pin that keeps reporting
     * PINNED while the track is still on the speaker is diagnosed
     * as a ROM override after 2 consecutive observations).
     * Returns true when a re-pin was actually attempted.
     * FIX49: the override diagnosis now concerns USAGE_NOTIFICATION
     * (was USAGE_ALARM); the service answers it by re-asserting the
     * earphones as the active A2DP device (A2dpActivator, read via
     * [isRomOverrideSuspected]).
     */
    fun tryRepinIfNeeded(): Boolean {
        val track = audioTrack ?: return false
        val manager = audioManager ?: return false
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return false
        if (lastRoutingOutcome == HeadphoneRouter.RoutingOutcome.PINNED) {
            if (HeadphoneRouter.isRoutedToEarphones(track)) {
                overrideSuspectStreak = 0
                return false
            }
            overrideSuspectStreak++
            Log.w(
                TAG,
                "FIX48: track reported PINNED but is actually routed to " +
                    "${HeadphoneRouter.routedDeviceLabel(track)} " +
                    "($overrideSuspectStreak/2) — ROM may be overriding " +
                    "setPreferredDevice for USAGE_NOTIFICATION"
            )
            if (overrideSuspectStreak >= 2) {
                onRoutingWarning?.invoke(
                    "Đã ghim nhưng hệ thống vẫn phát tiếng nền ra loa ngoài (ROM ghi đè?)"
                )
            }
            return false
        }
        val shouldRetry = lastRoutingOutcome == HeadphoneRouter.RoutingOutcome.PIN_FAILED ||
            lastRoutingOutcome == HeadphoneRouter.RoutingOutcome.NO_BLUETOOTH_PERMISSION ||
            HeadphoneRouter.isBluetoothA2dpOn(manager)
        if (!shouldRetry) return false
        Log.i(TAG, "FIX48: periodic re-pin attempt (last outcome=$lastRoutingOutcome)")
        applyHeadphoneRouting()
        return true
    }

    /** FIX46: re-pin the running track, e.g. after the user grants
     *  BLUETOOTH_CONNECT in Settings mid-session. A permission change
     *  fires no audio-device callback, so this must be called
     *  explicitly (the service exposes ACTION_REAPPLY_ROUTING). */
    fun reapplyHeadphoneRouting() {
        applyHeadphoneRouting()
    }

    fun start() {
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val audioAttributes = AudioAttributes.Builder()
            // FIX49: USAGE_NOTIFICATION, not USAGE_ALARM — the
            // notification usage follows the media device (earphones)
            // while the film plays; the alarm usage was forced to the
            // speaker by OriginOS even with a successful pin.
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val bufferSize = maxOf(minBufferSize, CHUNK_BYTES * 6) // ~60 ms of headroom

        val audioFormat = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(CHANNEL_CONFIG)
            .setEncoding(AUDIO_FORMAT)
            .build()

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        audioTrack?.play()
        applyTrackVolume()
        // FIX44: route the background to earphones when they are
        // connected, and keep routing it on plug/unplug mid-session.
        applyHeadphoneRouting()
        deviceCallback = audioManager?.let { manager ->
            HeadphoneRouter.registerCallback(manager) { applyHeadphoneRouting() }
        }
        Log.i(TAG, "Background player started (notification stream, ${SAMPLE_RATE}Hz stereo)")

        // FIX37: delayed playback loop. Each queued block is written once
        // (now - arrival) >= delayMs; with delay 0 that is immediately.
        playbackScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        playbackScope?.launch {
            while (isActive) {
                val track = audioTrack
                if (track == null) {
                    delay(10)
                    continue
                }
                var block = delayQueue.pollDue(SystemClock.elapsedRealtime(), delayMs)
                while (block != null) {
                    try {
                        track.write(block, 0, block.size)
                    } catch (e: Exception) {
                        Log.w(TAG, "Background write failed", e)
                        break
                    }
                    block = delayQueue.pollDue(SystemClock.elapsedRealtime(), delayMs)
                }
                delay(5)
            }
        }
    }

    /**
     * Filter one stereo PCM16 chunk (little-endian, 48 kHz) and queue it
     * for delayed playback. Any length is accepted; it is processed in
     * 10 ms blocks and a trailing partial frame (fewer than 4 bytes) is
     * dropped.
     */
    fun feedPcm(stereoPcm: ByteArray) {
        var offset = 0
        while (offset + 4 <= stereoPcm.size) {
            val blockLen = minOf(CHUNK_BYTES, (stereoPcm.size - offset) / 4 * 4)
            val samples = blockLen / 2
            for (i in 0 until samples) {
                val b = offset + i * 2
                shortIn[i] = ((stereoPcm[b + 1].toInt() shl 8) or (stereoPcm[b].toInt() and 0xFF)).toShort()
            }
            val changed = filterBlock(samples)
            if (changed) {
                try { onPassthroughChanged?.invoke(vocalRemover.isPassthrough) } catch (_: Exception) { }
            }
            // Software gain (same vol^2 curve as the dub voice) + to bytes.
            val vol = if (muted) 0f else volumeRatio.coerceIn(0f, 1f)
            val gain = vol * vol * 1.35f
            for (i in 0 until samples) {
                val scaled = (shortOut[i].toFloat() * gain).coerceIn(-32767f, 32767f).toInt()
                byteOut[i * 2] = (scaled and 0xFF).toByte()
                byteOut[i * 2 + 1] = ((scaled shr 8) and 0xFF).toByte()
            }
            // FIX37: queue for the playback loop instead of writing here.
            // byteOut is a reused scratch buffer, so copy the block.
            delayQueue.add(SystemClock.elapsedRealtime(), byteOut.copyOf(blockLen))
            offset += blockLen
        }
    }

    /**
     * Filter the first [samples] shorts of [shortIn] into [shortOut].
     * VocalRemover works on whole arrays, so a short block is filtered
     * through a right-sized copy; the common 10 ms case uses the scratch
     * arrays directly with no allocation. When the filter is off
     * (FIX37 browser mode) the input passes through untouched.
     */
    private fun filterBlock(samples: Int): Boolean {
        if (!filterEnabled) {
            shortIn.copyInto(shortOut, 0, 0, samples)
            return false
        }
        if (samples == shortIn.size) {
            return vocalRemover.process(shortIn, shortOut)
        }
        val inCopy = ShortArray(samples)
        val outCopy = ShortArray(samples)
        shortIn.copyInto(inCopy, 0, 0, samples)
        val changed = vocalRemover.process(inCopy, outCopy)
        outCopy.copyInto(shortOut, 0, 0, samples)
        return changed
    }

    /** The "original media" slider now drives this background loudness
     * (STREAM_MUSIC stays 0 in this mode). */
    fun setVolume(ratio: Float, isMuted: Boolean) {
        volumeRatio = ratio.coerceIn(0f, 1f)
        muted = isMuted
        applyTrackVolume()
    }

    private fun applyTrackVolume() {
        // FIX48: same triple-application bug as the dub voice — the
        // slider was applied in the software gain (vol² × 1.35 in
        // feedPcm) AND in AudioTrack.setVolume(ratio) here, for a
        // total of ≈ vol³ × 1.35 (at the 0.30 default: 0.036). Now
        // the slider is applied once, in the software gain; the
        // track volume stays at full (0 only while muted).
        try {
            audioTrack?.setVolume(if (muted) 0f else 1f)
        } catch (e: Exception) {
            Log.w(TAG, "Could not set background track volume", e)
        }
    }

    fun stop() {
        // FIX44: stop watching output-device changes.
        HeadphoneRouter.unregisterCallback(audioManager, deviceCallback)
        deviceCallback = null
        // FIX37: stop the playback loop first so it never writes to a
        // released track, then drop any queued (undelayed) audio.
        playbackScope?.cancel()
        playbackScope = null
        delayQueue.clear()
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping background track", e)
        }
        audioTrack = null
    }
}
