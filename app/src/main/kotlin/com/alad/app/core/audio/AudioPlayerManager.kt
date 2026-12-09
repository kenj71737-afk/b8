package com.alad.app.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.alad.app.core.util.LagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.tanh

class AudioPlayerManager(private val context: Context) {
    private var audioTrack: AudioTrack? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    // FIX44: when earphones are connected, the alarm-stream dub must play
    // through them, not the phone speaker. Re-applied on every track
    // rebuild and whenever the output devices change.
    private var deviceCallback: android.media.AudioDeviceCallback? = null

    /** FIX46: warning text shown under the status badge when the dub
     *  cannot be pinned to earphones (null = routing is fine / no
     *  earphones, speaker is expected). Set by the service. */
    var onRoutingWarning: ((String?) -> Unit)? = null

    /** FIX48: outcome of the last pin attempt, kept so the service
     *  watchdog can retry a track that missed its one-time pin
     *  (FIX47 report §3.2.1) instead of leaving it on the speaker
     *  for the whole session. */
    @Volatile var lastRoutingOutcome: HeadphoneRouter.RoutingOutcome? = null
        private set

    /** FIX48: consecutive watchdog observations where the pin
     *  reported PINNED but the track is still on the speaker — a
     *  ROM override (OriginOS, FIX44 doc) rather than a slow
     *  routing switch. Only warned about after 2 in a row. */
    private var overrideSuspectStreak = 0

    /** FIX44: pin the current track to connected earphones, if any.
     *  FIX46: the outcome is no longer ignored — a pin failure caused
     *  by the missing BLUETOOTH_CONNECT permission (or by the ROM
     *  overriding the pin) is reported to the UI instead of failing
     *  silently while the dub plays out of the speaker. */
    private fun applyHeadphoneRouting() {
        val manager = audioManager ?: return
        val outcome = HeadphoneRouter.routeTrackDetailed(audioTrack, manager, context)
        // FIX48: remember the outcome for the periodic re-pin, and
        // drop any ROM-override suspicion on a fresh (non-PINNED)
        // outcome — the suspicion is only meaningful while the pin
        // keeps reporting success.
        lastRoutingOutcome = outcome
        if (outcome != HeadphoneRouter.RoutingOutcome.PINNED) overrideSuspectStreak = 0
        when (outcome) {
            HeadphoneRouter.RoutingOutcome.PINNED,
            HeadphoneRouter.RoutingOutcome.NO_EARPHONES -> onRoutingWarning?.invoke(null)
            HeadphoneRouter.RoutingOutcome.NO_BLUETOOTH_PERMISSION ->
                onRoutingWarning?.invoke("Chưa cấp quyền Bluetooth — giọng lồng đang ra loa ngoài")
            HeadphoneRouter.RoutingOutcome.PIN_FAILED ->
                onRoutingWarning?.invoke("Không ghim được giọng lồng sang tai nghe — đang ra loa ngoài")
        }
    }

    /** FIX48: which device this track is actually playing through
     *  right now (for the diagnostics line in the UI). */
    fun routedDeviceLabel(): String = HeadphoneRouter.routedDeviceLabel(audioTrack)

    /**
     * FIX48: periodic re-pin, called by the service watchdog about
     * every 10 s. A track whose one-time pin missed (Bluetooth
     * still connecting, getDevices() momentarily empty) used to
     * stay on the speaker for the whole session; now it is retried
     * until it lands on the earphones. Returns true when a re-pin
     * was actually attempted.
     *
     * The retry is gated so it never spams the log on a phone with
     * no earphones at all: it only runs after a failed pin, after
     * a missing-permission pin, or while Bluetooth A2DP is on
     * (the transient "earphones connected but not visible yet"
     * case). Plug/unplug is still handled immediately by the
     * device callback.
     *
     * Also the ROM-override diagnosis (FIX47 report §3.2.2): when
     * the pin keeps reporting PINNED but the track is still on the
     * speaker 10 s later — and again 10 s after that — the ROM is
     * overriding setPreferredDevice for USAGE_NOTIFICATION. That is
     * logged clearly (and warned in the UI). If it fires on the
     * notification usage too, the next build's candidate is the
     * media-strategy route (see FIX49 doc §5) — pinning via
     * BluetoothA2dp.setActiveDevice is NOT available: it is a hidden
     * @UnsupportedAppUsage API, absent from the public SDK (FIX49
     * attempt 1 failed to compile on it).
     */
    fun tryRepinIfNeeded(): Boolean {
        val track = audioTrack ?: return false
        val manager = audioManager ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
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
                    "Đã ghim nhưng hệ thống vẫn phát giọng lồng ra loa ngoài (ROM ghi đè?)"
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

    private val playerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    // Short bounded queue: discard stale translated audio instead of accumulating delay.
    private val audioChannel = Channel<ByteArray>(
        // Hold a few seconds of translated PCM while it is aligned to delayed source audio.
        capacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private var playbackJob: Job? = null
    // FIX20: how many translated-audio bytes are still waiting in the queue.
    // The auto catch-up loop reads this (as milliseconds) to know how far
    // the dub is behind the picture. Incremented on offer, decremented when
    // the player takes a chunk; reset whenever the queue is known empty so
    // a DROP_OLDEST discard can never leave a stale count behind.
    private val pendingAudioBytes = AtomicLong(0L)
    // FIX53: half-duplex echo gate for the MIC fallback path (see
    // isDubSounding). totalFramesWritten counts 16-bit mono frames
    // actually handed to the AudioTrack; lastDubSoundEndMs is the
    // wall-clock time the last of it will have sounded (plus the
    // hangover). Both reset in start()/switchToAlarmStream()/stop()
    // so a rebuilt track never inherits a stale position.
    @Volatile private var totalFramesWritten = 0L
    @Volatile private var lastDubSoundEndMs = 0L
    // FIX61: last real voice chunk written (lag log VOICE_WRITE gaps).
    @Volatile private var lastVoiceWriteMs = 0L
    // FIX62: voice-segment tracking for the lag log. A segment is a
    // run of real voice chunks separated by >= 700 ms without a
    // write (same boundary as VOICE_WRITE, but EVERY segment is
    // reported, not only sparse gap markers). The service pairs
    // segment starts with speech phrase onsets (LagTracker).
    // cumVoiceFramesWritten never resets on track rebuilds
    // (switchToAlarmStream zeroes totalFramesWritten), so the
    // heartbeat's cumulative speech-vs-voice seconds stay honest.
    @Volatile var onVoiceSegmentStart: ((writeMs: Long, audibleMs: Long, pendingMs: Long) -> Unit)? = null
    @Volatile var onVoiceSegmentEnd: ((endMs: Long, durMs: Long) -> Unit)? = null
    @Volatile private var cumVoiceFramesWritten = 0L
    @Volatile private var voiceSegOpen = false
    @Volatile private var voiceSegFrames = 0L
    @Volatile private var voiceSegAudibleStartMs = 0L
    // FIX54: how many consecutive digital-silence chunks were dropped
    // from the model output (see launchPlaybackLoop). Only used for
    // the resume log; reset with the gate state in start()/stop().
    @Volatile private var silentChunksDropped = 0
    // FIX65: smoothness stats for the lag log (heartbeat fields).
    // voiceGap300/1000 count audible write gaps >= 300 ms / 1 s
    // (the "khung" the user hears mid-sentence); silenceTrimmedMs
    // is internal near-silence compressed out of the model stream;
    // prebufferCount/lastPrebufferMs describe the jitter buffer.
    @Volatile private var voiceGap300Count = 0
    @Volatile private var voiceGap1000Count = 0
    @Volatile private var silenceTrimmedMsTotal = 0L
    @Volatile private var prebufferCount = 0
    @Volatile private var lastPrebufferMs = 0L
    // FIX65: consecutive near-silent samples seen across chunks
    // (silence compression state) and a queue generation so a
    // seek (clearPendingAudio) aborts an in-flight prebuffer.
    @Volatile private var quietRunSamples = 0
    @Volatile private var queueGeneration = 0
    @Volatile private var initialVoiceDelayMs: Long = 0L
    @Volatile private var initialVoiceDelayApplied: Boolean = false

    fun setInitialVoiceDelayMs(delayMs: Long) {
        // FIX31: voice hold cap 10s -> 20s (the media delay can be 20s now).
        initialVoiceDelayMs = delayMs.coerceIn(0L, 20000L)
        initialVoiceDelayApplied = false
    }

    private var initialMusicVolume: Int = -1
    private var maxMusicVolume: Int = 15
    // FIX29 (cách B): in alarm mode the dub + filtered background play
    // on the notification stream (FIX49; was the alarm stream) while
    // STREAM_MUSIC is 0 (the other app is muted).
    // FIX49: the stream is now STREAM_NOTIFICATION, not STREAM_ALARM
    // (USAGE_NOTIFICATION follows the media device instead of being
    // forced to the speaker — see the FIX49 doc). The field names keep
    // "Alarm" because they belong to the alarm MODE, not the stream.
    private var initialAlarmVolume: Int = -1
    private var maxAlarmVolume: Int = 7
    @Volatile private var alarmMode: Boolean = false

    companion object {
        private const val TAG = "AudioPlayerManager"
        private const val SAMPLE_RATE = 24000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        // FIX50: dub-voice level normalization (AGC), peak-based.
        // Peak (not RMS) was chosen because it preserves the speech
        // dynamics — RMS normalization would compress quiet and loud
        // syllables toward the same level. Target 0.70 FS pre-slider:
        // at slider 1.0 (gain 1.35) the output peak is ~0.945 FS —
        // just under the soft-limiter knee (0.95 FS), so the limiter
        // only catches transients instead of working all the time.
        // Max gain +12 dB: model peaks down to ~0.175 FS are lifted
        // to target; anything quieter stays quiet (no hiss boost).
        private const val NORM_TARGET_PEAK = 22937f // 0.70 * 32767
        private const val NORM_MAX_GAIN = 4.0f
        private const val NORM_ATTACK = 0.7f // raise gain fast on a quiet sentence start
        private const val NORM_RELEASE = 0.05f // lower gain slowly — no pumping on loud passages
        private const val NORM_SILENCE_FLOOR = 32f // ~0.001 FS: hold the gain, don't chase noise
        private const val SOFT_LIMIT_KNEE = 31129f // 0.95 * 32767
        private const val LEVEL_DECAY = 0.9f // peak-hold decay per chunk (HUD meter)
        // FIX53: half-duplex echo gate — how long the mic stays held
        // after the last dub frame sounds, so the room tail dies
        // before the mic re-opens.
        private const val ECHO_GATE_HANGOVER_MS = 250L
        // FIX54: a model-output chunk whose peak is below this is
        // digital silence (the FIX53 test: 98% of chunks were
        // all-zero PCM). Such chunks carry no voice.
        private const val SILENCE_PEAK = 16
        // FIX65: jitter prebuffer. The model streams voice at
        // roughly real-time pace (phone log 09/12: voice_written
        // tracked elapsed time, pending ~0) into a ~42 ms track
        // buffer, so any arrival pause became an audible gap
        // mid-sentence ("khung, khong suon cau"). Holding the
        // first ~650 ms of a segment before writing keeps a
        // cushion that absorbs fragment waits; the applied
        // picture delay (~2.4 s) already has the headroom, and
        // the segment-lag estimator re-measures the extra hold.
        private const val JITTER_PREBUFFER_MS = 650L
        private const val PREBUFFER_MAX_WAIT_MS = 850L
        private const val REBUFFER_GAP_MS = 700L
        // FIX65: internal near-silence longer than this is
        // compressed to the cap. Digital-silence chunks are
        // already dropped (FIX54); this catches low-level PCM
        // pauses inside mixed chunks. 240 ms keeps natural
        // phrase pauses while removing dead air.
        private const val SILENCE_CAP_MS = 240
        private const val QUIET_SAMPLE = 128
    }

    @Volatile private var currentVolume: Float = 1.0f
    @Volatile private var isDubbingMuted: Boolean = false
    @Volatile private var currentVoicePersona: String = "Puck"
    // FIX51: preset voice id the model is speaking with this
    // session ("" = the model mirrors each speaker). Set once at
    // session start, next to setVoicePersona; reset in stop().
    // While a fixed voice is on, the persona DSP below is skipped:
    // the filter was tuned for the mirrored actor voice, and
    // reshaping the chosen preset voice on top would distort it
    // (e.g. Puck's presence boost on Charon's already-low voice).
    // FIX50 AGC + limiter + slider gain still apply either way.
    @Volatile private var fixedDubVoice: String = ""
    @Volatile private var currentPlaybackSpeed: Float = 1.0f

    // FIX50: dub-voice level normalization (AGC) + output level meter.
    // Gemini 4's PCM comes out quiet (peak ~0.3 FS) and the old chain
    // had no normalization at all, so even at slider 1.0 the voice
    // peaked at ~0.4 FS in the earphones (FIX49 phone test 05/12) —
    // the channel was fine, the PCM was small. normGain is a smoothed
    // per-chunk AGC gain (fast attack, slow release); normScratch
    // holds the persona-filtered chunk so its peak is known before
    // any gain is applied; levelEma is a peak-hold meter of the audio
    // actually written to the track (after normalization + limiter).
    // Both are reset in stop() so a new session starts from unity.
    @Volatile private var normGain: Float = 1.0f
    private var normScratch = FloatArray(0)
    @Volatile private var levelEma: Float = 0f

    /** FIX50: output peak of the dub voice, 0-100% of full scale
     *  (peak-hold with decay, read by the service for the HUD line). */
    fun dubLevelPercent(): Int =
        (levelEma / 32767f * 100f).roundToInt().coerceIn(0, 100)

    /** FIX50: notification channel volume the dub plays on in alarm
     *  mode (X/7); "—" when the dub is on the assistant usage
     *  (non-alarm mode) or the volume cannot be read. */
    fun notificationVolumeText(): String {
        if (!alarmMode) return "—"
        val cur = try {
            audioManager?.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
        } catch (e: Exception) {
            null
        } ?: return "—"
        return "$cur/${maxAlarmVolume.coerceAtLeast(1)}"
    }

    fun setPlaybackSpeed(speed: Float) {
        currentPlaybackSpeed = speed.coerceIn(0.75f, 1.35f)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val track = audioTrack
                if (track != null) {
                    track.playbackParams = track.playbackParams.setSpeed(currentPlaybackSpeed)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Playback speed change unavailable on this device", e)
        }
    }

    fun setVoicePersona(persona: String) {
        currentVoicePersona = persona
        Log.d(TAG, "Active voice persona set to: $persona")
    }

    /** FIX51: which preset voice the model is speaking with this
     *  session ("" = mirroring the speaker). Only the session-start
     *  value matters — the model voice is fixed when the session is
     *  set up, so this is NOT live-collected mid-session (unlike
     *  setVoicePersona): changing the picker mid-session takes
     *  effect from the next session, and the DSP skip follows the
     *  session's voice, not the latest preference. */
    fun setFixedDubVoice(voiceId: String) {
        fixedDubVoice = voiceId
        Log.d(TAG, "Fixed dub voice set to: ${voiceId.ifEmpty { "(mirror speaker)" }} — persona DSP ${if (voiceId.isEmpty()) "active" else "skipped"}")
    }

    /**
     * FIX48: map the user's music loudness onto the alarm MODE's stream
     * (FIX49: STREAM_NOTIFICATION, was STREAM_ALARM).
     * Rounds instead of truncating (the old `.toInt()` lost up to a
     * whole step) and floors at 2 steps instead of 1 — the old
     * formula left the dub barely audible in the earphones whenever
     * the music was quiet at session start (FIX47 report §2.1: music
     * 5/15 gave alarm 2/7, music 3/15 gave alarm 1/7).
     * FIX49: the target is now applied to STREAM_NOTIFICATION (same
     * formula, same floor) — the stream changed, the mapping did not.
     * The name keeps "alarm" because it is the alarm MODE's target.
     */
    private fun alarmTargetFor(musicVolume: Int): Int {
        val ratio = if (maxMusicVolume > 0 && musicVolume > 0) {
            musicVolume.toFloat() / maxMusicVolume
        } else 0.7f
        return (ratio * maxAlarmVolume).roundToInt().coerceIn(2, maxAlarmVolume)
    }

    /**
     * FIX29: when [useAlarmStream] is true (external-app mode + voice
     * filter), the dub plays on the notification stream instead of the
     * assistant stream, STREAM_MUSIC is set to 0 (the other app is
     * muted entirely), and the notification volume is set to match the
     * user's music loudness.
     * FIX49: the stream was the alarm stream until FIX48, and that is
     * what OriginOS overrode — USAGE_ALARM maps to
     * STRATEGY_SONIFICATION, which the ROM forces to the speaker even
     * when setPreferredDevice reports success (FIX48 diagnosis,
     * confirmed on the phone 04/12). USAGE_NOTIFICATION maps to
     * STRATEGY_SONIFICATION_RESPECTFUL, whose rule is: while media is
     * playing, route to the SAME device as the media — the Bluetooth
     * earphones while the film plays. The notification stream has its
     * own volume like the alarm stream, and it is not in the capture
     * list (USAGE_MEDIA/GAME/UNKNOWN only), so no echo. "Alarm" in the
     * parameter/field names is the MODE, not the stream.
     * No audio-focus request: the other app is muted by volume, and
     * asking for focus could make some video apps pause. Both volumes are
     * restored in [stop]. Default behaviour is unchanged.
     */
    fun start(useAlarmStream: Boolean = false) {
        alarmMode = useAlarmStream
        // FIX53: fresh echo-gate state for the new track.
        totalFramesWritten = 0L
        lastDubSoundEndMs = 0L
        silentChunksDropped = 0
        // FIX65: fresh smoothness stats for the new session.
        voiceGap300Count = 0
        voiceGap1000Count = 0
        silenceTrimmedMsTotal = 0L
        prebufferCount = 0
        lastPrebufferMs = 0L
        quietRunSamples = 0
        // FIX62: fresh voice-segment state for the new session.
        cumVoiceFramesWritten = 0L
        voiceSegOpen = false
        voiceSegFrames = 0L
        lastVoiceWriteMs = 0L
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        try {
            initialMusicVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1
            maxMusicVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15
            if (initialMusicVolume <= 0) {
                initialMusicVolume = (maxMusicVolume * 0.7f).toInt().coerceAtLeast(1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not query STREAM_MUSIC volume", e)
        }

        if (useAlarmStream) {
            try {
                initialAlarmVolume = audioManager?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: -1
                maxAlarmVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION) ?: 7
                // Map the user's music loudness onto the notification
                // stream so the dub + background come out at a familiar
                // volume (FIX49: was STREAM_ALARM).
                val alarmTarget = alarmTargetFor(initialMusicVolume)
                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                audioManager?.setStreamVolume(AudioManager.STREAM_NOTIFICATION, alarmTarget, 0)
                Log.i(TAG, "Alarm mode: STREAM_MUSIC muted, STREAM_NOTIFICATION set to $alarmTarget/$maxAlarmVolume")
            } catch (e: Exception) {
                Log.w(TAG, "Could not set alarm-mode volumes", e)
            }
        }

        val audioAttributes = AudioAttributes.Builder()
            // FIX49: USAGE_NOTIFICATION, not USAGE_ALARM — the
            // notification usage follows the media device (earphones)
            // while the film plays; the alarm usage was forced to the
            // speaker by OriginOS even with a successful pin.
            .setUsage(if (useAlarmStream) AudioAttributes.USAGE_NOTIFICATION else AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        if (!useAlarmStream) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(audioAttributes)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener { }
                    .build()

                audioManager?.requestAudioFocus(focusRequest!!)
            } else {
                @Suppress("DEPRECATION")
                audioManager?.requestAudioFocus(
                    { },
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        }

        val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        // Smaller AudioTrack buffer reduces the extra delay before translated voice is heard.
        val bufferSize = maxOf(minBufferSize, SAMPLE_RATE * 2 / 4) // FIX65: ~250 ms track buffer (was ~42 ms)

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
        setPlaybackSpeed(currentPlaybackSpeed)
        // FIX44: route the dub to earphones when they are connected
        // (the notification usage follows the media device, but the
        // pin is still needed so the track lands on the earphones
        // even before/after media starts, and on wired/USB
        // earphones), and keep routing it when earphones are
        // plugged/unplugged mid-session.
        applyHeadphoneRouting()
        deviceCallback = audioManager?.let { manager ->
            HeadphoneRouter.registerCallback(manager) { applyHeadphoneRouting() }
        }

        launchPlaybackLoop()
    }

    // FIX54: peak absolute sample of a 16-bit mono PCM chunk (0 =
    // digital silence). Single linear scan; chunks are ~3 KB,
    // negligible next to the DSP pass that follows.
    private fun peakAbs(chunk: ByteArray): Int {
        var peak = 0
        var i = 0
        while (i + 1 < chunk.size) {
            val low = chunk[i].toInt() and 0xFF
            val high = chunk[i + 1].toInt()
            val sample = ((high shl 8) or low).toShort().toInt()
            val a = if (sample < 0) -sample else sample
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }

    // FIX41: the playback loop, shared by start() and switchToAlarmStream()
    // (the switch restarts the loop on the same scope after rebuilding the
    // track, so queued translated audio survives it).
    // FIX65: persona DSP filter state (was a loop local; the
    // playback loop is now split into take/prebuffer/write steps).
    @Volatile private var dspPrevSample = 0f

    /** FIX65: compress internal near-silence: keep at most
     *  SILENCE_CAP_MS of consecutive quiet samples (across chunk
     *  boundaries), drop the excess. Returns the trimmed chunk,
     *  possibly empty. */
    private fun trimSilence(chunk: ByteArray): ByteArray {
        val capSamples = SILENCE_CAP_MS * SAMPLE_RATE / 1000
        val out = ByteArray(chunk.size)
        var outLen = 0
        var dropped = 0
        var i = 0
        while (i + 1 < chunk.size) {
            val low = chunk[i].toInt() and 0xFF
            val high = chunk[i + 1].toInt()
            val sample = ((high shl 8) or low).toShort().toInt()
            val a = if (sample < 0) -sample else sample
            if (a < QUIET_SAMPLE) {
                quietRunSamples++
                if (quietRunSamples > capSamples) {
                    dropped++
                    i += 2
                    continue
                }
            } else {
                quietRunSamples = 0
            }
            out[outLen++] = chunk[i]
            out[outLen++] = chunk[i + 1]
            i += 2
        }
        if (dropped > 0) silenceTrimmedMsTotal += dropped * 1000L / SAMPLE_RATE
        return if (outLen == chunk.size) chunk else out.copyOf(outLen)
    }

    /** FIX65: take the next real voice chunk from the queue,
     *  skipping muted/digital-silence chunks and compressing
     *  internal near-silence. Null only on timeout. */
    private suspend fun nextVoiceChunk(timeoutMs: Long?): ByteArray? {
        while (true) {
            val chunk = if (timeoutMs == null) {
                audioChannel.receive()
            } else {
                withTimeoutOrNull(timeoutMs) { audioChannel.receive() } ?: return null
            }
            pendingAudioBytes.addAndGet(-chunk.size.toLong())
            if (audioChannel.isEmpty) pendingAudioBytes.set(0L)
            if (isDubbingMuted || currentVolume <= 0.01f) continue
            // FIX54: drop digital-silence chunks (see git history:
            // 98% of model chunks were all-zero PCM).
            if (peakAbs(chunk) < SILENCE_PEAK) {
                silentChunksDropped++
                continue
            }
            val trimmed = trimSilence(chunk)
            if (trimmed.isEmpty()) {
                silentChunksDropped++
                continue
            }
            if (silentChunksDropped > 0) {
                Log.d(TAG, "FIX54: voice resumed after $silentChunksDropped silent chunks dropped")
                silentChunksDropped = 0
            }
            return trimmed
        }
    }

    /** FIX65: smoothness fields for the heartbeat lag log. */
    fun smoothnessStats(): String =
        "voice_gaps300=$voiceGap300Count voice_gaps1000=$voiceGap1000Count " +
            "silence_trimmed_ms=$silenceTrimmedMsTotal prebuffers=$prebufferCount " +
            "last_prebuffer_ms=$lastPrebufferMs"

    // FIX41: the playback loop, shared by start() and switchToAlarmStream()
    // (the switch restarts the loop on the same scope after rebuilding the
    // track, so queued translated audio survives it).
    // FIX65: segment starts (first chunk, or after a >=700 ms write
    // gap) go through a jitter prebuffer: collect ~650 ms of voice
    // (max wait 850 ms) before writing, so model fragment waits
    // mid-sentence are absorbed by the cushion instead of becoming
    // audible gaps. Continuous chunks write immediately.
    private fun launchPlaybackLoop() {
        playbackJob = playerScope.launch {
            while (true) {
                val chunk = nextVoiceChunk(null) ?: continue
                val now = SystemClock.elapsedRealtime()
                val gapMs = if (lastVoiceWriteMs == 0L) Long.MAX_VALUE
                    else now - lastVoiceWriteMs
                if (gapMs >= REBUFFER_GAP_MS) {
                    val batch = mutableListOf(chunk)
                    var bufferedMs = chunk.size / 48L
                    val t0 = SystemClock.elapsedRealtime()
                    val gen = queueGeneration
                    while (bufferedMs < JITTER_PREBUFFER_MS) {
                        val waited = SystemClock.elapsedRealtime() - t0
                        if (waited >= PREBUFFER_MAX_WAIT_MS) break
                        val next = nextVoiceChunk(PREBUFFER_MAX_WAIT_MS - waited) ?: break
                        if (gen != queueGeneration) {
                            batch.clear()
                            break
                        }
                        batch.add(next)
                        bufferedMs += next.size / 48L
                    }
                    if (batch.isEmpty()) continue
                    val waitedMs = SystemClock.elapsedRealtime() - t0
                    prebufferCount++
                    lastPrebufferMs = bufferedMs
                    LagLog.event(
                        "VOICE_PREBUFFER",
                        "buffered_ms=$bufferedMs waited_ms=$waitedMs chunks=${batch.size}"
                    )
                    if (!initialVoiceDelayApplied) {
                        initialVoiceDelayApplied = true
                        // The prebuffer wait already spent part of
                        // the initial alignment hold.
                        val waitMs = (initialVoiceDelayMs - waitedMs).coerceAtLeast(0L)
                        if (waitMs > 0L) delay(waitMs)
                    }
                    for (c in batch) processAndWrite(c)
                } else {
                    if (!initialVoiceDelayApplied) {
                        initialVoiceDelayApplied = true
                        if (initialVoiceDelayMs > 0L) delay(initialVoiceDelayMs)
                    }
                    processAndWrite(chunk)
                }
            }
        }
    }

    /** DSP (persona filter, AGC, limiter) + write one chunk.
     *  FIX65: also counts/logs audible write gaps >= 300 ms. */
    private fun processAndWrite(chunk: ByteArray) {
        if (lastVoiceWriteMs > 0L) {
            val gap = SystemClock.elapsedRealtime() - lastVoiceWriteMs
            if (gap >= 300L) {
                voiceGap300Count++
                if (gap >= 1000L) voiceGap1000Count++
                LagLog.event("VOICE_GAP", "gap_ms=$gap pending_ms=${getPendingAudioMs()}")
            }
        }
            try {
                // Direct software PCM scaling with logarithmic curve for 100% audible control on all devices
                val vol = currentVolume.coerceIn(0f, 1f)
                val gain = (vol * vol * 1.35f)
                val persona = currentVoicePersona

                val numSamples = chunk.size / 2
                if (normScratch.size < numSamples) normScratch = FloatArray(numSamples)

                // 1. Voice Persona Character Filtering (DSP timbre
                // shaping), into a scratch buffer. FIX50: the
                // filter changes the peak, so the chunk peak must
                // be measured AFTER the filter, before any gain.
                // FIX51: skipped entirely while a fixed dub voice
                // is on — the sample passes through unchanged (the
                // preset voice must not be reshaped on top). The
                // persona filter only runs when the model mirrors
                // the speaker (fixedDubVoice empty).
                var chunkPeak = 0f
                for (i in 0 until numSamples) {
                    val byteIndex = i * 2
                    val low = chunk[byteIndex].toInt() and 0xFF
                    val high = chunk[byteIndex + 1].toInt()
                    var sample = ((high shl 8) or low).toShort().toFloat()

                    if (fixedDubVoice.isEmpty()) {
                        sample = when (persona) {
                            "Charon" -> {
                                // Deep & Resonant: warm low-end boost and smooth high roll-off
                                val filtered = (sample * 0.70f) + (dspPrevSample * 0.30f)
                                filtered * 1.08f
                            }
                            "Puck" -> {
                                // Energetic & Crisp: presence high-shelf boost
                                val diff = sample - dspPrevSample
                                (sample * 0.85f) + (diff * 0.28f)
                            }
                            "Aoede" -> {
                                // Melodic & Warm: balanced harmonic warmth
                                (sample * 0.82f) + (dspPrevSample * 0.18f)
                            }
                            "Fenrir" -> {
                                // Authoritative & Bold: firm dynamic presence
                                val diff = sample - dspPrevSample
                                (sample * 0.90f) + (diff * 0.18f)
                            }
                            "Kore" -> {
                                // Gentle & Calm: gentle softening
                                (sample * 0.75f) + (dspPrevSample * 0.25f)
                            }
                            else -> sample
                        }
                    }
                    dspPrevSample = sample
                    normScratch[i] = sample
                    val a = abs(sample)
                    if (a > chunkPeak) chunkPeak = a
                }

                // 2. FIX50: level normalization (AGC), per chunk —
                // no lookahead, no added delay. The smoothed gain
                // lifts a quiet model output (peak ~0.3 FS) to
                // the 0.70 FS target in ~3 chunks; on a loud
                // onset it is pulled down AT ONCE if the smoothed
                // gain would push the chunk past the limiter knee,
                // so the soft limiter stays a safety net instead
                // of doing the work (and distorting) all the time.
                // Never attenuates below unity; silence holds the
                // gain instead of chasing noise.
                if (chunkPeak > NORM_SILENCE_FLOOR) {
                    val desired = (NORM_TARGET_PEAK / chunkPeak)
                        .coerceIn(1.0f, NORM_MAX_GAIN)
                    normGain += (desired - normGain) *
                        if (desired > normGain) NORM_ATTACK else NORM_RELEASE
                    val fitGain = SOFT_LIMIT_KNEE / (chunkPeak * gain)
                    if (fitGain < normGain) normGain = fitGain.coerceAtLeast(1.0f)
                }

                // 3. Volume Gain Scaling with Soft Limiter
                val processedChunk = ByteArray(chunk.size)
                var outPeak = 0f
                for (i in 0 until numSamples) {
                    val byteIndex = i * 2
                    val limited = softLimit(normScratch[i] * normGain * gain)
                    val scaled = limited.toInt()

                    processedChunk[byteIndex] = (scaled and 0xFF).toByte()
                    processedChunk[byteIndex + 1] = ((scaled shr 8) and 0xFF).toByte()
                    val a = abs(limited)
                    if (a > outPeak) outPeak = a
                }
                // FIX50: peak-hold level meter of the audio
                // actually written (after normalization + limiter).
                levelEma = if (outPeak > levelEma) outPeak else levelEma * LEVEL_DECAY

                // FIX53: count frames actually handed to the
                // track — the echo gate (isDubSounding) compares
                // this against the playback head position.
                // FIX62: audible-start estimate for a segment
                // beginning with this chunk: frames already in
                // the track ahead of it, at playback speed.
                val segGapMs = SystemClock.elapsedRealtime() - lastVoiceWriteMs
                val isSegStart = lastVoiceWriteMs == 0L || segGapMs >= 700L
                var audibleMs = 0L
                if (isSegStart) {
                    val head = try {
                        audioTrack?.playbackHeadPosition?.toLong() ?: -1L
                    } catch (e: Exception) { -1L }
                    val speed = currentPlaybackSpeed.coerceIn(0.75f, 1.35f)
                    val aheadMs = if (head >= 0L)
                        ((totalFramesWritten - head).coerceAtLeast(0L) * 1000L /
                            (SAMPLE_RATE * speed)).toLong()
                    else 0L
                    audibleMs = SystemClock.elapsedRealtime() + aheadMs
                }
                val written = audioTrack?.write(processedChunk, 0, processedChunk.size) ?: 0
                if (written > 0) {
                    // FIX61: first real chunk written after a
                    // >=700 ms gap = a new voice segment reaching
                    // the track (audible start follows within the
                    // track buffer). Logged for lag analysis.
                    val writeNow = SystemClock.elapsedRealtime()
                    if (isSegStart) {
                        LagLog.event("VOICE_WRITE", "gap_ms=${if (lastVoiceWriteMs == 0L) -1 else writeNow - lastVoiceWriteMs} pending_ms=${getPendingAudioMs()}")
                        // FIX62: close the previous segment, then
                        // report this one (every segment, so
                        // per-segment lag can be computed).
                        if (voiceSegOpen) {
                            val speed = currentPlaybackSpeed.coerceIn(0.75f, 1.35f)
                            val durMs = (voiceSegFrames * 1000L /
                                (SAMPLE_RATE * speed)).toLong()
                            onVoiceSegmentEnd?.invoke(
                                voiceSegAudibleStartMs + durMs, durMs)
                        }
                        voiceSegOpen = true
                        voiceSegFrames = 0L
                        voiceSegAudibleStartMs = audibleMs
                        onVoiceSegmentStart?.invoke(
                            writeNow, audibleMs, getPendingAudioMs())
                    }
                    lastVoiceWriteMs = writeNow
                    totalFramesWritten += written / 2
                    cumVoiceFramesWritten += written / 2
                    voiceSegFrames += written / 2
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error writing audio chunk", e)
            }
    }

    /**
     * FIX50: soft limiter — replaces the old hard clamp
     * `.coerceIn(-32767f, 32767f)`. Below the knee (0.95 FS) the
     * sample passes through untouched; above it a tanh curve bends
     * the peak asymptotically toward full scale, so a transient
     * never clips flat. C1-continuous at the knee (tanh'(0) = 1).
     */
    private fun softLimit(x: Float): Float {
        val absX = abs(x)
        if (absX <= SOFT_LIMIT_KNEE) return x
        val sign = if (x >= 0f) 1f else -1f
        val over = (absX - SOFT_LIMIT_KNEE) / (32767f - SOFT_LIMIT_KNEE)
        return sign * (SOFT_LIMIT_KNEE + (32767f - SOFT_LIMIT_KNEE) * tanh(over))
    }

    /**
     * FIX41: move the dub voice to the notification stream mid-session.
     * Used when the WebAudio tap dies after session start (CORS/DRM):
     * the original audio is then delayed through the background player
     * on the notification stream, STREAM_MUSIC must be muted, and the
     * dub would go silent if it stayed on the assistant usage. Rebuilds
     * the AudioTrack with USAGE_NOTIFICATION (FIX49; was USAGE_ALARM)
     * and restarts the playback loop on the same scope, so queued
     * translated audio survives and the initial voice hold is NOT
     * re-applied (it was already applied at session start).
     */
    fun switchToAlarmStream() {
        if (alarmMode) return
        alarmMode = true
        try {
            initialAlarmVolume = audioManager?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: -1
            maxAlarmVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION) ?: 7
            // Map the CURRENT music loudness onto the notification
            // stream (the user may have changed the volume since
            // session start). FIX49: was STREAM_ALARM.
            val currentMusicVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC)
                ?: initialMusicVolume
            val alarmTarget = alarmTargetFor(currentMusicVolume)
            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            audioManager?.setStreamVolume(AudioManager.STREAM_NOTIFICATION, alarmTarget, 0)
            Log.i(TAG, "Switch to alarm: STREAM_MUSIC muted, STREAM_NOTIFICATION set to $alarmTarget/$maxAlarmVolume")
        } catch (e: Exception) {
            Log.w(TAG, "Could not set alarm-mode volumes", e)
        }
        // Abandon the audio focus requested for the assistant usage
        // (alarm mode does not request focus).
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager?.abandonAudioFocus { }
            }
            focusRequest = null
        } catch (e: Exception) {
            Log.w(TAG, "Could not abandon audio focus", e)
        }
        // Rebuild the track with USAGE_NOTIFICATION (FIX49; was
        // USAGE_ALARM). Cancel the playback loop first so it never
        // writes to a released track; the channel keeps its queued
        // chunks and the loop restarts on the same scope.
        playbackJob?.cancel()
        playbackJob = null
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping audioTrack for alarm switch", e)
        }
        audioTrack = null
        // FIX53: the rebuilt track starts its head position at 0 —
        // the old frame count would keep the echo gate closed for
        // the rest of the session.
        totalFramesWritten = 0L
        lastDubSoundEndMs = 0L
        silentChunksDropped = 0
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val bufferSize = maxOf(minBufferSize, SAMPLE_RATE * 2 / 4) // FIX65: ~250 ms track buffer (was ~42 ms)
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
        setPlaybackSpeed(currentPlaybackSpeed)
        // FIX44: the rebuilt notification track needs routing again (a
        // new track has no preferred device); the device callback
        // registered in start() keeps handling plug/unplug after this.
        applyHeadphoneRouting()
        launchPlaybackLoop()
    }

    fun playAudioData(data: ByteArray) {
        pendingAudioBytes.addAndGet(data.size.toLong())
        audioChannel.trySend(data)
    }

    /** FIX20: translated audio still waiting to be played, in milliseconds
     * (24 kHz 16-bit mono = 48 000 bytes per second). */
    fun getPendingAudioMs(): Long {
        val bytes = pendingAudioBytes.get().coerceAtLeast(0L)
        return bytes * 1000L / (SAMPLE_RATE * 2)
    }

    /** FIX62: cumulative real voice seconds written this session
     * (heartbeat speech-vs-voice drift check). */
    fun cumVoiceWrittenSec(): Double = cumVoiceFramesWritten / SAMPLE_RATE.toDouble()

    /**
     * FIX53: is the dub voice currently sounding (or about to sound)
     * on the speaker? Used by the service's half-duplex echo gate
     * for the MIC fallback path: while the dub is sounding, the mic
     * hears it and would feed it back to Gemini (FIX52 emulator
     * test looped one Vietnamese sentence forever:
     * inputTranscription == outputTranscription).
     *
     * The estimate is the audio still in the pipeline: bytes queued
     * in the channel plus frames written to the track but not yet
     * rendered (totalFramesWritten minus the playback head
     * position), at the current playback speed. Once the pipeline
     * drains, the gate stays closed for a 250 ms hangover so the
     * room tail dies before the mic re-opens. Returns false when
     * there is no track and nothing queued (session not started /
     * dub muted — muted chunks are dropped, never written, so they
     * never hold the gate).
     */
    fun isDubSounding(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val queuedMs = pendingAudioBytes.get().coerceAtLeast(0L) * 1000L / (SAMPLE_RATE * 2)
        val track = audioTrack
        var remainingMs = 0L
        if (track != null) {
            val head = try {
                track.playbackHeadPosition.toLong()
            } catch (e: Exception) {
                -1L
            }
            if (head >= 0) {
                val speed = currentPlaybackSpeed.coerceIn(0.75f, 1.35f)
                remainingMs = ((totalFramesWritten - head).coerceAtLeast(0L) * 1000L / (SAMPLE_RATE * speed)).toLong()
            }
        }
        val pipelineMs = remainingMs + queuedMs
        if (pipelineMs > 0) {
            lastDubSoundEndMs = now + pipelineMs + ECHO_GATE_HANGOVER_MS
            return true
        }
        return now < lastDubSoundEndMs
    }

    /** FIX16: drop translated-audio chunks queued for the pre-seek position,
     * so the old scene's dub is not played over the new picture. */
    fun clearPendingAudio() {
        queueGeneration++ // FIX65: abort any in-flight prebuffer
        var dropped = 0
        while (audioChannel.tryReceive().isSuccess) dropped++
        pendingAudioBytes.set(0L)
        if (dropped > 0) Log.d(TAG, "Cleared $dropped pending translated-audio chunks after seek")
    }

    fun setDubbingAudio(volume: Float, isMuted: Boolean) {
        currentVolume = volume.coerceIn(0f, 1f)
        isDubbingMuted = isMuted
        // FIX48: the slider was applied THREE times — software gain
        // vol² × 1.35 in the playback loop AND AudioTrack.setVolume(vol)
        // here, for a total of ≈ vol³ × 1.35 — so the dub collapsed
        // fast below 1.0 (vol 0.5 → 0.17, vol 0.3 → 0.036). Now the
        // slider is applied once, in the software gain; the track
        // volume stays at full and is only 0 while muted (muting
        // also skips the chunks in the loop, so no buffered audio
        // leaks through).
        try {
            audioTrack?.setVolume(if (isMuted) 0f else 1f)
        } catch (e: Exception) {
            Log.e(TAG, "Error setting dubbing volume", e)
        }
    }

    fun setOriginalMediaAudio(volumeRatio: Float, isMuted: Boolean) {
        // FIX29: in alarm mode STREAM_MUSIC stays 0 (the other app is
        // muted); the "original" the user hears is the filtered
        // background, whose loudness the service routes to
        // BackgroundAudioPlayer instead.
        if (alarmMode) return
        try {
            val baseVol = if (initialMusicVolume > 0) initialMusicVolume else (maxMusicVolume * 0.7f).toInt()
            val targetVolume = if (isMuted) {
                0
            } else {
                (baseVol * volumeRatio.coerceIn(0f, 1f)).toInt().coerceIn(0, maxMusicVolume)
            }
            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Error adjusting STREAM_MUSIC volume", e)
        }
    }

    /**
     * FIX53: when the MIC fallback is the live input, the media
     * stream must be audible — the mic hears the speakers, and
     * alarm mode muted STREAM_MUSIC at session start (FIX52
     * emulator test: STREAM_MUSIC stayed 0, the mic heard silence
     * and Gemini closed the session every 2 minutes for
     * inactivity). Restores the pre-session level (start() already
     * floors it to 70% of max when the saved level was 0, so a
     * silent phone still gets a usable level; if it is somehow
     * still <= 0, use ~50% of max — the level measured clean on
     * the emulator, ~8/15). No-op outside alarm mode (nothing was
     * muted there). Called by the service as soon as the capture
     * source flips to MIC; stop() still restores the same saved
     * level at session end, so the user's volume is unchanged
     * overall.
     *
     * Investigation note: the mute does NOT break the
     * AudioPlaybackCapture path on a real phone — ALAD dubs fine
     * there with the same alarm-mode mute, because playback
     * capture taps the mix before the stream volume reaches the
     * speaker. Only the MIC path (which hears the actual speaker
     * output) needs the restore, so the fix is scoped to MIC
     * fallback only.
     */
    fun restoreMusicVolumeForMicCapture() {
        if (!alarmMode) return
        try {
            // FIX54: the MIC hears the speaker, so the media volume
            // IS the input level — and the VAD gate needs it loud
            // enough to open. The FIX53 test restored the saved
            // level (6/15) and the session stayed deaf for ~50 min:
            // the mic RMS sat below the VAD threshold, zero audio
            // ever reached Gemini (inactivity closes every 2 min).
            // 8/15 was measured clean on the emulator, so the MIC
            // restore now floors at 50% of max. The user's own
            // volume is still restored at session end by stop().
            val floor = (maxMusicVolume * 0.5f).toInt().coerceAtLeast(1)
            val target = maxOf(initialMusicVolume, floor)
            audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            Log.i(TAG, "FIX54: MIC fallback active — STREAM_MUSIC restored to $target/$maxMusicVolume (saved $initialMusicVolume, floor $floor; was muted for alarm mode)")
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore STREAM_MUSIC for MIC fallback", e)
        }
    }

    fun stop() {
        // Restore original system music volume
        if (initialMusicVolume >= 0) {
            try {
                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, initialMusicVolume, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Error restoring STREAM_MUSIC volume", e)
            }
        }
        // FIX29: restore the notification volume too (it was raised
        // for the dub). FIX49: was STREAM_ALARM.
        if (alarmMode && initialAlarmVolume >= 0) {
            try {
                audioManager?.setStreamVolume(AudioManager.STREAM_NOTIFICATION, initialAlarmVolume, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Error restoring STREAM_NOTIFICATION volume", e)
            }
        }
        alarmMode = false

        // FIX50: a new session starts from unity AGC gain and an
        // empty level meter (no stale loudness carried over).
        normGain = 1.0f
        levelEma = 0f

        // FIX51: a new session starts with no fixed voice until the
        // service sets it again (mirroring until then).
        fixedDubVoice = ""

        // FIX62: close the open voice segment for the lag log.
        if (voiceSegOpen) {
            val speed = currentPlaybackSpeed.coerceIn(0.75f, 1.35f)
            val durMs = (voiceSegFrames * 1000L / (SAMPLE_RATE * speed)).toLong()
            onVoiceSegmentEnd?.invoke(voiceSegAudibleStartMs + durMs, durMs)
            voiceSegOpen = false
            voiceSegFrames = 0L
        }

        // FIX53: gate state must not leak into the next session.
        totalFramesWritten = 0L
        lastDubSoundEndMs = 0L
        silentChunksDropped = 0

        // FIX44: stop watching output-device changes.
        HeadphoneRouter.unregisterCallback(audioManager, deviceCallback)
        deviceCallback = null

        playbackJob?.cancel()
        playbackJob = null
        pendingAudioBytes.set(0L)
        playerScope.cancel()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager?.abandonAudioFocus { }
        }

        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping audioTrack", e)
        }
        audioTrack = null
    }
}
