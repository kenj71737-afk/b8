package com.dublive.live.core.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.dublive.live.core.audio.AudioCaptureManager
import com.dublive.live.core.audio.AudioPlayerManager
import com.dublive.live.core.audio.AudioUtils
import com.dublive.live.core.audio.AudioBurstDetector
import com.dublive.live.core.audio.BackgroundAudioPlayer
import com.dublive.live.core.audio.BrowserAudioBridge
import com.dublive.live.core.audio.LatencyEma
import com.dublive.live.core.audio.RotationPolicy
import com.dublive.live.core.network.DubLiveWebSocketManager
import com.dublive.live.core.util.LagLog
import com.dublive.live.core.util.LagTracker
import com.dublive.live.core.util.UtteranceFilter
import com.dublive.live.data.repository.DubbingSessionRepository
import com.dublive.live.data.repository.UserPreferencesRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AudioDubbingForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "alad_dubbing_channel"
        private const val NOTIFICATION_ID = 101

        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        // FIX46: the user granted BLUETOOTH_CONNECT (e.g. in Settings)
        // while dubbing. getDevices() can now see Bluetooth A2DP, so
        // re-pin the running tracks — a permission change fires no
        // audio-device callback, so nothing else would retry the pin.
        const val ACTION_REAPPLY_ROUTING = "ACTION_REAPPLY_ROUTING"
        // FIX18: the browser video was seeked to a new scene. The service
        // drops everything that belongs to the old position.
        const val ACTION_RESYNC = "ACTION_RESYNC"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        private const val TAG = "DubbingService"

        // FIX28: the free Gemini Live key silently stops translating after
        // ~5 minutes — no error message, no socket close — so the FIX27
        // error-only failover never fires. The service now (a) rotates to
        // the other key every 5 minutes, (b) watches for a stall (no
        // translated output for 60 s after output had been flowing) and
        // switches keys, and (c) reconnects on any unexpected disconnect.
        // With a single key the same reconnects still run — a fresh
        // session revives the key — they just keep the current key.
        // FIX34: the rotation waits for a quiet moment (no speech and no
        // translated output for 3 s) so it never cuts a sentence mid-flow,
        // and the stall check requires speech to have been flowing — a
        // quiet scene is not a dead key.
        private const val KEY_ROTATION_INTERVAL_MS = 5 * 60 * 1000L
        private const val FORCE_ROTATION_MS = 6 * 60 * 1000L
        private const val ROTATION_QUIET_MS = 3000L
        private const val STALL_TIMEOUT_MS = 60_000L
        private const val STALL_CHECK_INTERVAL_MS = 10_000L
        private const val MAX_AUTO_RECONNECTS = 5
        // FIX56: input-transcription stall watchdog. In the FIX55
        // emulator test the model wedged: speech kept flowing in,
        // silence padding kept coming out, but no input
        // transcription arrived for ~8 minutes. The old output-stall
        // check could not see it while silence chunks counted as
        // "output" (now only meaningful output counts — text or a
        // non-silent voice chunk), and key rotation alone did not
        // revive it. This check watches the input transcription
        // directly: speech detected recently but no transcription
        // for 40 s means the session is wedged — reconnect fresh,
        // same key first, rotate only if it stalls again. Armed
        // only after the first transcription of the session (the
        // warm-up can take tens of seconds) and never during a
        // genuinely quiet scene (no recent speech).
        private const val IN_STALL_TIMEOUT_MS = 40_000L
        private const val IN_STALL_SPEECH_RECENT_MS = 15_000L
        private const val IN_STALL_MIN_SESSION_AGE_MS = 45_000L
        private const val IN_STALL_COOLDOWN_MS = 45_000L
        // FIX56: a model-output chunk whose peak is below this is
        // digital-silence padding, not voice (same threshold as
        // AudioPlayerManager's SILENCE_PEAK). Only voice chunks may
        // start a latency burst or count as translated output.
        private const val VOICE_CHUNK_PEAK = 16

        // Delegated to DubbingSessionRepository for backward compatibility
        val isRunning: StateFlow<Boolean> get() = DubbingSessionRepository.isDubbingRunning
        val audioAmplitude: StateFlow<Float> get() = DubbingSessionRepository.audioAmplitude
    }

    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled exception in serviceScope", throwable)
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + coroutineExceptionHandler)

    private var mediaProjection: MediaProjection? = null
    private var audioCaptureManager: AudioCaptureManager? = null
    // FIX52: every capture manager reports which input the session is
    // actually listening to (system capture or MIC fallback) on the
    // status line, so a silent session says why instead of just
    // showing "Waiting for speech input..." forever.
    private fun newCaptureManager(): AudioCaptureManager {
        return AudioCaptureManager().apply {
            onSourceChanged = { source ->
                currentCaptureSourceName = source.name
                LagLog.event("CAPTURE_SOURCE", source.name)
                DubbingSessionRepository.setConnectionStatus(source.statusText)
                // FIX53: the MIC fallback hears the speakers — alarm
                // mode muted STREAM_MUSIC at session start, which
                // would leave the mic listening to silence. Restore
                // it as soon as the fallback engages (no-op on the
                // system path / outside alarm mode).
                if (source.isMic) {
                    audioPlayerManager?.restoreMusicVolumeForMicCapture()
                }
                // FIX56: the MIC path sends a continuous real-time
                // stream (gate-held time becomes silence) so the
                // model does not wedge on a time-compressed, hole-y
                // input; the system path keeps dropping as before.
                webSocketManager?.setContinuousStream(source.isMic)
            }
        }
    }
    private var audioPlayerManager: AudioPlayerManager? = null
    // FIX29: filtered-background player (notification stream since
    // FIX49; was the alarm stream), external-app mode only.
    private var backgroundAudioPlayer: BackgroundAudioPlayer? = null
    private var webSocketManager: DubLiveWebSocketManager? = null
    private var settingsObservationJob: Job? = null
    private var keyWatchdogJob: Job? = null
    private var levelWatchdogJob: Job? = null
    // FIX62: 5 s capture heartbeat into the lag log.
    private var heartbeatJob: Job? = null
    @Volatile private var currentCaptureSourceName: String = "NONE"
    // FIX55: true when THIS session auto-started the overlay widget
    // (it was not already running), so stopDubbing removes it again.
    // A widget the user started manually from the main screen is not
    // session-owned and survives the session.
    @Volatile
    private var overlayAutoStartedBySession = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        when (action) {
            ACTION_START -> {
                val notification = createNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    }
                    startForeground(NOTIFICATION_ID, notification, serviceType)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)

                if (resultCode != 0 && data != null) {
                    startDubbing(resultCode, data)
                }
            }
            ACTION_STOP -> {
                stopDubbing()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_REAPPLY_ROUTING -> {
                audioPlayerManager?.reapplyHeadphoneRouting()
                backgroundAudioPlayer?.reapplyHeadphoneRouting()
                // FIX48: refresh the routed-device diagnostics too.
                audioPlayerManager?.let {
                    DubbingSessionRepository.setRoutedDeviceDub(it.routedDeviceLabel())
                }
                backgroundAudioPlayer?.let {
                    DubbingSessionRepository.setRoutedDeviceBackground(it.routedDeviceLabel())
                }
            }
            ACTION_RESYNC -> {
                // FIX18: the browser video jumped to a new scene (user seek).
                // Discard translated audio still waiting to play and clear
                // the subtitle, so nothing from the old scene is spoken over
                // the new picture. The WebAudio/frame delay re-syncs itself
                // in JS (see __dubliveSeekAt in BrowserActivity).
                audioPlayerManager?.clearPendingAudio()
                DubbingSessionRepository.clearSubtitle()
                Log.i(TAG, "Re-sync after video seek: pending audio + subtitle cleared")
            }
        }

        return START_NOT_STICKY
    }

    private fun startDubbing(resultCode: Int, data: Intent) {
        DubbingSessionRepository.setDubbingRunning(true)
        DubbingSessionRepository.setConnectionStatus("Initializing...")
        DubbingSessionRepository.clearSubtitle()

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data)
        if (projection == null) {
            Log.e(TAG, "Failed to get MediaProjection! ResultCode: $resultCode")
            DubbingSessionRepository.setConnectionStatus("Capture Denied")
            DubbingSessionRepository.setDubbingRunning(false)
            return
        }

        // CRITICAL FOR ANDROID 14 (API 34): Register MediaProjection.Callback before starting capture
        val projectionCallback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.d(TAG, "MediaProjection stopped by system")
                serviceScope.launch(Dispatchers.Main) {
                    try {
                        stopDubbing()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error stopping dubbing from projection callback", e)
                    }
                }
            }
        }
        projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        mediaProjection = projection

        serviceScope.launch {
            try {
                val repository = UserPreferencesRepository(applicationContext)

                val apiKey = repository.apiKeyFlow.first()
                val targetLang = repository.targetLangFlow.first()
                val targetDialect = repository.targetDialectFlow.first()
                val volumeRatio = repository.volumeRatioFlow.first()
                val isDubbingMuted = repository.isDubbingMutedFlow.first()
                val originalVolume = repository.originalVolumeFlow.first()
                val isOriginalMuted = repository.isOriginalMutedFlow.first()
                val voicePersona = repository.voicePersonaFlow.first()
                // FIX51: fixed dub voice for this session ("" =
                // mirror the speaker). Read once at session start —
                // the model voice is fixed when the session is set
                // up, so changing the picker mid-session takes
                // effect from the next dub start, like the
                // external-app switch.
                val dubVoice = repository.dubVoiceFlow.first()
                val dubbingMode = repository.dubbingModeFlow.first()
                val showDualSubtitles = repository.showDualSubtitlesFlow.first()
                // FIX37: browser delayed-background mode. In browser mode the
                // service falls back to system capture when the WebAudio tap
                // is inactive (the site blocks WebAudio, so the DelayNode
                // can't delay the original audio) — the translation input
                // still works, but the original audio then plays live while
                // the picture is delayed. In that case route the original
                // audio through the delayed background player (system
                // capture -> delay -> notification stream, FIX49) so it
                // matches the picture, with the dub voice on the
                // notification stream too and the live WebView audio
                // muted. Decided once at session start, like the other
                // session flags. The voice-filter switch controls
                // filtering in both alarm modes.
                val useSystemCapture = !BrowserAudioBridge.isActive
                val browserDelayedBackground = useSystemCapture
                val alarmMode = browserDelayedBackground &&
                    dubbingMode != UserPreferencesRepository.MODE_SUBTITLE_ONLY
                // FIX41: live delayed-background flag. Starts as the
                // session-start decision; set to true if the WebAudio tap
                // dies mid-session (CORS/DRM fallback fires ~2s after the
                // video starts, AFTER session start) so the original audio
                // is delayed to match the picture even when the tap was
                // alive at session start. AtomicBoolean because the
                // onModeChanged callback and the settings collectors run
                // on different threads.
                val delayedBackgroundActive = AtomicBoolean(browserDelayedBackground)
                // FIX35: dịch nguyên câu hoàn chỉnh. Đọc một lần lúc bắt
                // đầu phiên — đổi công tắc giữa chừng có hiệu lực từ lần
                // bật lồng tiếng sau (lời dặn gửi cho model lúc mở phiên).
                val wholeSentence = repository.wholeSentenceFlow.first()
                // FIX44: lọc nhạc nền bằng phổ tần số (port từ DubLive
                // v1.0.8). Đọc một lần lúc bắt đầu phiên, như wholeSentence.
                val spectralMusicFilter = repository.spectralMusicFilterFlow.first()
                // FIX27: two Gemini keys (two Google accounts). Key 1 is the
                // existing "api_key"; key 2 is optional. The active key is
                // shared by this whole session; a failover moves it to the
                // other key and persists the choice, so the next session
                // starts on the working key.
                val geminiKeys = listOf(apiKey, repository.geminiApiKey2Flow.first())
                val storedActiveKey = repository.geminiActiveKeyFlow.first().coerceIn(0, 1)
                val activeGeminiKeyIndex = AtomicInteger(
                    when {
                        geminiKeys[storedActiveKey].isNotEmpty() -> storedActiveKey
                        geminiKeys[1 - storedActiveKey].isNotEmpty() -> 1 - storedActiveKey
                        else -> 0
                    }
                )
                val geminiFailoverTried = AtomicBoolean(false)
                fun currentGeminiKey(): String =
                    geminiKeys.getOrNull(activeGeminiKeyIndex.get()).orEmpty()

                // FIX27: switch to the other Gemini key (1 -> 2 or 2 -> 1)
                // and persist the choice. Returns false when there is no
                // other key or the other key already failed in this error
                // episode — the caller then reports that both keys are spent.
                // The flag resets on the next successful Live setup, so a
                // later error can flip back.
                // FIX28: `reason` also picks the status text — rotation /
                // stall / disconnect get their own message instead of the
                // quota wording. Watchdog callers ignore the return value:
                // with a single key they reconnect on the current key.
                fun switchGeminiKey(reason: String): Boolean {
                    if (!geminiFailoverTried.compareAndSet(false, true)) return false
                    val other = 1 - activeGeminiKeyIndex.get()
                    if (geminiKeys.getOrNull(other).isNullOrEmpty()) return false
                    activeGeminiKeyIndex.set(other)
                    serviceScope.launch {
                        try { repository.updateGeminiActiveKey(other) } catch (_: Exception) { }
                    }
                    val msg = when (reason) {
                        "rotation" -> "Xoay key 5 phút — đang dùng Key ${other + 1}"
                        "stall" -> "Gemini ngừng dịch — đã chuyển sang Key ${other + 1}"
                        "disconnect" -> "Mất kết nối — đã chuyển sang Key ${other + 1}"
                        else -> "Key ${2 - other} hết hạn mức — đã chuyển sang Key ${other + 1}"
                    }
                    Log.i(TAG, "Gemini key failover ($reason): $msg")
                    LagLog.event("KEY_ROTATE", "reason=$reason to_key=${other + 1}")
                    DubbingSessionRepository.setConnectionStatus(msg)
                    return true
                }

                // FIX28: liveness tracking + reconnect helpers. A free Live
                // key dies SILENTLY after ~5 minutes (no error, no close),
                // so the service watches the session itself instead of
                // waiting for an error that never comes.
                val lastConnectAtMs = AtomicLong(SystemClock.elapsedRealtime())
                // FIX34: seeded with the connect time (was 0) so the stall
                // check measures "no output since connect" correctly.
                // FIX56: only MEANINGFUL output updates this (translated
                // text or a non-silent voice chunk) — the model's
                // silence padding used to keep it fresh forever, which
                // blinded both the stall check and the rotation
                // quiet-moment check during the FIX55 wedge.
                val lastOutputAtMs = AtomicLong(SystemClock.elapsedRealtime())
                // FIX56: input-transcription liveness for the stall
                // watchdog (see IN_STALL_TIMEOUT_MS). Armed after the
                // first transcription of the session; consecutive
                // stalls escalate same-key reconnect -> key rotation;
                // any transcription resets the escalation.
                val lastInputTranscriptionAtMs = AtomicLong(SystemClock.elapsedRealtime())
                val inputTranscriptionSeen = AtomicBoolean(false)
                val consecutiveInStalls = AtomicInteger(0)
                val lastStallReconnectAtMs = AtomicLong(0L)
                val reconnectInFlight = AtomicBoolean(false)
                val failedReconnects = AtomicInteger(0)

                // Reconnect with the CURRENT key (fresh prefs, new session).
                // Single-flight: overlapping triggers (stall + disconnect
                // at once) collapse into one reconnect. Aborts when the
                // user stopped the dub while the reconnect was queued.
                fun reconnectNow() {
                    if (!reconnectInFlight.compareAndSet(false, true)) return
                    serviceScope.launch {
                        try {
                            if (!DubbingSessionRepository.isDubbingRunning.value) return@launch
                            val lang = repository.targetLangFlow.first()
                            val dialect = repository.targetDialectFlow.first()
                            val voice = repository.voicePersonaFlow.first()
                            // FIX51: reconnects open a new session, so
                            // the fixed voice must be re-read and
                            // re-sent here too (same as voicePersona).
                            val reconnectDubVoice = repository.dubVoiceFlow.first()
                            val mode = repository.dubbingModeFlow.first()
                            val whole = repository.wholeSentenceFlow.first()
                            val spectral = repository.spectralMusicFilterFlow.first()
                            // FIX36: keep the VAD gate state across the
                            // reconnect (same dubbing session) so the
                            // sentence start in its pre-roll is not lost.
                            webSocketManager?.disconnect(resetGate = false)
                            val now = SystemClock.elapsedRealtime()
                            lastConnectAtMs.set(now)
                            lastOutputAtMs.set(now)
                            // FIX56: the fresh session gets a full
                            // IN-stall window to prove itself before
                            // the watchdog judges it again.
                            lastInputTranscriptionAtMs.set(now)
                            webSocketManager?.connect(
                                apiKey = currentGeminiKey(),
                                sourceLang = "",
                                targetLang = lang,
                                voicePersona = voice,
                                fixedDubVoice = reconnectDubVoice,
                                dubbingMode = mode,
                                targetDialect = dialect,
                                wholeSentence = whole,
                                spectralMusicFilter = spectral
                            )
                        } catch (e: Exception) {
                            Log.e(TAG, "Reconnect failed", e)
                        } finally {
                            reconnectInFlight.set(false)
                        }
                    }
                }

                // Switch to the other key when one exists, then reconnect
                // either way: with a single key the fresh session alone
                // revives the dub.
                fun rotateKeyAndReconnect(reason: String) {
                    switchGeminiKey(reason)
                    reconnectNow()
                }

                // FIX53: half-duplex echo gate for the MIC fallback
                // path. While the dub voice is sounding on the
                // speaker, the MIC hears it and would feed it back
                // to Gemini (FIX52 emulator test: the session looped
                // one Vietnamese sentence forever). Mic chunks are
                // held while the gate is closed (+250 ms hangover
                // for the room tail, inside isDubSounding). Only on
                // the MIC path: system capture never hears our own
                // voice (its usages are excluded from the capture
                // config) and the WebAudio tap is page audio, not
                // the mic — gating either would drop real input.
                // Logs only on transitions so the log stays readable.
                // FIX56: held chunks are no longer dropped — a
                // silence chunk of the same size is fed instead
                // (holdMicChunkAsSilence below), so the stream
                // Gemini receives keeps real-time pace with a
                // natural pause where the dub voice sounded,
                // instead of spliced-together speech with mid-word
                // holes that wedged transcription in the FIX55
                // test. Echo protection is unchanged: the mic audio
                // during the dub voice still never reaches Gemini.
                val micEchoGateClosed = AtomicBoolean(false)
                fun micInputHeld(): Boolean {
                    val manager = audioCaptureManager ?: return false
                    if (manager.activeSource?.isMic != true) return false
                    val held = audioPlayerManager?.isDubSounding() == true
                    if (held) {
                        if (micEchoGateClosed.compareAndSet(false, true)) {
                            Log.i(TAG, "FIX53 echo gate CLOSED: dub sounding, MIC input held")
                        }
                    } else if (micEchoGateClosed.compareAndSet(true, false)) {
                        Log.i(TAG, "FIX53 echo gate OPEN: dub finished, MIC input flowing")
                    }
                    return held
                }

                // FIX56: if the echo gate holds this mic chunk, feed
                // digital silence of the same size in its place and
                // return true (the caller then skips the real chunk).
                // Returns false when the chunk may flow normally.
                fun holdMicChunkAsSilence(pcmData: ByteArray): Boolean {
                    if (!micInputHeld()) return false
                    webSocketManager?.sendAudioData(ByteArray(pcmData.size))
                    return true
                }

                // Sync repository values into the active session
                DubbingSessionRepository.setDubbingVolume(volumeRatio)
                DubbingSessionRepository.setDubbingMuted(isDubbingMuted)
                DubbingSessionRepository.setOriginalVolumeRatio(originalVolume)
                DubbingSessionRepository.setOriginalMuted(isOriginalMuted)
                DubbingSessionRepository.setShowDualSubtitles(showDualSubtitles)

                val okHttpClient = OkHttpClient.Builder()
                    .pingInterval(15, TimeUnit.SECONDS)
                    .retryOnConnectionFailure(true)
                    .build()

                webSocketManager = DubLiveWebSocketManager(okHttpClient)

                // FIX28: key watchdog — one loop, two checks, every 10 s.
                // (1) STALL: speech has been flowing but no translated
                // output for 60 s — the key died silently. Switch keys (or
                // just reconnect with the same key) and the dub resumes.
                // FIX34: the old check fired on ANY 60 s output gap once
                // any output had arrived, so long quiet scenes (music, an
                // action scene without dialogue) caused pointless
                // reconnects that each lost a sentence. Now the stall
                // requires speech to have been flowing recently.
                // (2) ROTATION: the session is 5 minutes old — switch to
                // the other key before the free key's silent ~5-minute
                // death. FIX34: the rotation waits for a quiet moment (no
                // speech and no translated output for 3 s) because every
                // reconnect drops 1-3 s of source audio while the new
                // session sets up — rotating mid-sentence loses that
                // sentence. Forced at 6 minutes so non-stop dialogue
                // cannot defer it forever. Any reconnect resets the
                // 5-minute clock.
                keyWatchdogJob?.cancel()
                keyWatchdogJob = serviceScope.launch {
                    val rotationPolicy = RotationPolicy(
                        rotationIntervalMs = KEY_ROTATION_INTERVAL_MS,
                        forceRotationMs = FORCE_ROTATION_MS,
                        quietMs = ROTATION_QUIET_MS,
                        stallTimeoutMs = STALL_TIMEOUT_MS
                    )
                    // FIX54: last "deaf session" warning (see below).
                    var lastMicWarnMs = 0L
                    while (isActive) {
                        delay(STALL_CHECK_INTERVAL_MS)
                        val now = SystemClock.elapsedRealtime()
                        val lastSpeech = webSocketManager?.lastSpeechAtMs() ?: -1L
                        // FIX56: send-path measurement (audio-seconds
                        // fed vs sent, where queued audio is lost) —
                        // the numbers that prove whether the stream
                        // keeps real-time pace on the MIC path.
                        webSocketManager?.let {
                            Log.i(TAG, "FIX56 stream: ${it.streamStats()}")
                        }
                        if (rotationPolicy.shouldReconnectForStall(now, lastOutputAtMs.get(), lastSpeech)) {
                            Log.i(TAG, "Key watchdog: speech flowing but no translated output for ${STALL_TIMEOUT_MS / 1000}s — switching key")
                            rotateKeyAndReconnect("stall")
                            continue
                        }
                        // FIX56: input-transcription stall — speech is
                        // being detected (and sent) but the model has
                        // not transcribed anything for 40 s: the
                        // session is wedged (FIX55: ~8 min of silence
                        // padding, no transcription, key rotation
                        // alone did not revive it). Force a fresh
                        // session: same key first, rotate only if it
                        // stalls again. Armed only after the first
                        // transcription; a quiet scene (no recent
                        // speech) never triggers it.
                        val lastIn = lastInputTranscriptionAtMs.get()
                        if (inputTranscriptionSeen.get() &&
                            lastSpeech > 0L && now - lastSpeech <= IN_STALL_SPEECH_RECENT_MS &&
                            now - lastIn > IN_STALL_TIMEOUT_MS &&
                            now - lastConnectAtMs.get() > IN_STALL_MIN_SESSION_AGE_MS &&
                            now - lastStallReconnectAtMs.get() > IN_STALL_COOLDOWN_MS
                        ) {
                            val attempt = consecutiveInStalls.incrementAndGet()
                            lastStallReconnectAtMs.set(now)
                            if (attempt <= 1) {
                                Log.w(TAG, "FIX56 stall watchdog: speech flowing but no input transcription for ${(now - lastIn) / 1000}s — reconnecting fresh session on the same key (attempt $attempt)")
                                DubbingSessionRepository.setConnectionStatus("Gemini ngừng phiên âm — đang nối lại phiên mới")
                                reconnectNow()
                            } else {
                                Log.w(TAG, "FIX56 stall watchdog: still no input transcription for ${(now - lastIn) / 1000}s after a fresh session — rotating key (attempt $attempt)")
                                rotateKeyAndReconnect("stall")
                            }
                            continue
                        }
                        if (rotationPolicy.shouldRotate(now, lastConnectAtMs.get(), lastOutputAtMs.get(), lastSpeech)) {
                            Log.i(TAG, "Key watchdog: 5-minute rotation (quiet moment)")
                            rotateKeyAndReconnect("rotation")
                        }

                        // FIX54: "deaf session" watch — the FIX53 test
                        // ran ~50 min with the mic too quiet for the
                        // VAD gate (no audio ever reached Gemini;
                        // sessions closed for inactivity every 2 min)
                        // and nothing in the log said why. If no
                        // speech has been detected at all 30 s after
                        // connect, log the mic level + gate threshold
                        // (at most once a minute) so the cause is
                        // visible in seconds, not an hour. Fires only
                        // until the first speech is detected.
                        if (lastSpeech < 0 && now - lastConnectAtMs.get() > 30_000L &&
                            now - lastMicWarnMs >= 60_000L
                        ) {
                            lastMicWarnMs = now
                            Log.w(TAG, "FIX54 mic watch: no speech detected ${(now - lastConnectAtMs.get()) / 1000}s after connect, no translated output yet — ${webSocketManager?.micDiagnostics() ?: "no socket"}")
                        }

                        // FIX48: periodic headphone re-pin + routed-device
                        // diagnostics, every watchdog tick (~10 s). A
                        // track whose one-time pin missed (Bluetooth
                        // still connecting when the track was created)
                        // used to stay on the speaker for the whole
                        // session — now it is retried until it lands on
                        // the earphones, and the UI shows exactly which
                        // device each track is actually playing through.
                        audioPlayerManager?.let {
                            it.tryRepinIfNeeded()
                            DubbingSessionRepository.setRoutedDeviceDub(it.routedDeviceLabel())
                        }
                        backgroundAudioPlayer?.let {
                            it.tryRepinIfNeeded()
                            DubbingSessionRepository.setRoutedDeviceBackground(it.routedDeviceLabel())
                        }
                    }
                }

                // FIX50: dub-level readout, every second. The level is
                // a peak-hold meter of the audio actually written to
                // the track (after normalization), plus the live
                // notification channel volume — so the user can see
                // whether a quiet voice is the model level, the
                // channel volume, or the dub slider. Separate from the
                // 10 s key watchdog: a level meter that only moves
                // every 10 s would be useless as a diagnostic.
                levelWatchdogJob?.cancel()
                levelWatchdogJob = serviceScope.launch {
                    while (isActive) {
                        delay(1000L)
                        val player = audioPlayerManager ?: continue
                        DubbingSessionRepository.setDubLevelText(
                            "Mức giọng lồng: ${player.dubLevelPercent()}% • " +
                                "Kênh thông báo: ${player.notificationVolumeText()}"
                        )
                    }
                }

                // FIX62: capture heartbeat into the lag log every
                // 5 s. A translation gap in the log can then be
                // attributed: quiet scene (peak_rms low, fed_s
                // still growing), dead capture (peak_rms 0, fed_s
                // frozen), deaf gate (peak_rms high, sent_real_s
                // frozen) or model stall (speech flowing, in_ago
                // growing). speech_voice_diff_s is cumulative real
                // speech seconds sent minus voice seconds written:
                // a steadily growing diff means the dub is falling
                // behind; in browser mode it also includes the
                // deliberate media delay.
                heartbeatJob?.cancel()
                heartbeatJob = serviceScope.launch {
                    while (isActive) {
                        delay(5000L)
                        val manager = webSocketManager ?: continue
                        LagTracker.setDelays(
                            DubbingSessionRepository.selectedMediaDelayMs.value.toLong(),
                            DubbingSessionRepository.estimatedDubbingDelayMs.value.toLong()
                        )
                        val voiceSec = audioPlayerManager?.cumVoiceWrittenSec() ?: 0.0
                        val diffSec = manager.sentRealSec() - voiceSec
                        LagLog.event(
                            "CAPTURE_HB",
                            "playback=delayed " +
                                "source=$currentCaptureSourceName " +
                                manager.captureHeartbeat() + " " +
                                "voice_written_s=${"%.1f".format(voiceSec)} " +
                                "speech_voice_diff_s=${"%.1f".format(diffSec)} " +
                                "pending_ms=${audioPlayerManager?.getPendingAudioMs() ?: -1} " +
                                "in_ago_ms=${LagTracker.inAgoMs()} " +
                                "out_ago_ms=${LagTracker.outAgoMs()} " +
                                "pending_phrases=${LagTracker.pendingPhrases()} " +
                                (audioPlayerManager?.smoothnessStats() ?: "")
                        )
                    }
                }

                // FIX41: switch on the delayed-background mode mid-session.
                // The WebAudio tap can die AFTER session start (the CORS/
                // DRM fallback fires ~2s after the video starts playing),
                // so FIX37's session-start decision misses it — the
                // original audio would then play live while the picture is
                // delayed. Same end state as FIX37: dub voice on the
                // notification stream (FIX49; was the alarm stream),
                // original audio delayed through the background player,
                // live WebView audio muted. The dub voice keeps
                // playing (its queue survives the track rebuild) and the
                // translation input keeps flowing (stereo capture feeds
                // Gemini the same mono downmix as before).
                fun activateDelayedBackground(projection: MediaProjection) {
                    if (!delayedBackgroundActive.compareAndSet(false, true)) return
                    Log.w(TAG, "WebAudio died mid-session: activating delayed-background mode")
                    // 1. Move the dub voice to the notification stream
                    // first (STREAM_MUSIC is about to be muted; the dub
                    // would go silent otherwise).
                    audioPlayerManager?.switchToAlarmStream()
                    // 2. Start the background player with the current
                    // picture delay (the delay-updater collector keeps it
                    // matched from here on).
                    backgroundAudioPlayer?.stop()
                    backgroundAudioPlayer = BackgroundAudioPlayer(applicationContext)
                    backgroundAudioPlayer?.onRoutingWarning = { warning ->
                        DubbingSessionRepository.setRoutingWarningBackground(warning)
                    }
                    backgroundAudioPlayer?.onPassthroughChanged = { passthrough ->
                        DubbingSessionRepository.setConnectionStatus(
                            if (passthrough) "Phim này tiếng mono — không lọc được giọng gốc, đang phát nguyên tiếng phim"
                            else "Đang lọc giọng gốc — chỉ giữ tiếng nền"
                        )
                    }
                    backgroundAudioPlayer?.start()
                    backgroundAudioPlayer?.setVolume(
                        DubbingSessionRepository.originalVolumeRatio.value,
                        DubbingSessionRepository.isOriginalMuted.value
                    )
                    backgroundAudioPlayer?.setFilterEnabled(false)
                    backgroundAudioPlayer?.setDelayMs(
                        DubbingSessionRepository.selectedMediaDelayMs.value.toLong()
                    )
                    // 3. Stereo capture: mono feeds Gemini (as before),
                    // stereo feeds the background player. Browser mode: the
                    // background player is the only original audio, so keep
                    // feeding it even if the tap comes alive later.
                    audioCaptureManager = newCaptureManager()
                    audioCaptureManager?.startCaptureStereo(
                        projection, applicationInfo.uid,
                        onMonoAudioData = { pcmData ->
                            if (BrowserAudioBridge.isActive) return@startCaptureStereo
                            // FIX53/FIX56: half-duplex echo gate (MIC path
                            // only) — while the dub voice sounds, feed
                            // silence instead of the mic chunk (echo
                            // protection + real-time stream pace).
                            if (holdMicChunkAsSilence(pcmData)) return@startCaptureStereo
                            firstAudioSentAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                            webSocketManager?.sendAudioData(pcmData)
                            val currentAmp = DubbingSessionRepository.audioAmplitude.value
                            DubbingSessionRepository.setAudioAmplitude(
                                AudioUtils.processPcmAmplitude(pcmData, currentAmp)
                            )
                        },
                        onStereoAudioData = { stereoData ->
                            // FIX53: never feed the background player
                            // from the MIC — the mic hears the
                            // speakers, so the delayed background
                            // would be re-captured and echoed back
                            // into Gemini a delay later. The live
                            // original is audible directly (FIX53
                            // STREAM_MUSIC restore), so nothing is
                            // lost by skipping the delayed copy.
                            if (audioCaptureManager?.activeSource?.isMic == true) return@startCaptureStereo
                            backgroundAudioPlayer?.feedPcm(stereoData)
                        }
                    )
                    // FIX52: this message overwrites the capture-source
                    // status set by the onSourceChanged callback above,
                    // so keep the MIC note here when the fallback is on.
                    val micNote = if (audioCaptureManager?.activeSource?.isMic == true) " (đang nghe bằng mic)" else ""
                    DubbingSessionRepository.setConnectionStatus(
                        "Trang web chặn âm thanh — tiếng gốc đang trễ theo hình qua kênh thông báo$micNote"
                    )
                }

                // Prefer the in-WebView WebAudio tap. It splits source PCM before
                // DelayNode playback, so Gemini receives live audio while speakers
                // receive the delayed original mix. System capture remains fallback
                // for pages where WebAudio is unavailable or CORS/DRM returns silence.
                // FIX19: in external-app mode the video plays in another app, so
                // the in-WebView tap is never used — system capture is the only
                // source. Skip the WebAudio listeners entirely.
                BrowserAudioBridge.setListeners(
                    onPcm = { pcmData ->
                        firstAudioSentAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                        webSocketManager?.sendAudioData(pcmData)
                        val currentAmp = DubbingSessionRepository.audioAmplitude.value
                        DubbingSessionRepository.setAudioAmplitude(
                            AudioUtils.processPcmAmplitude(pcmData, currentAmp)
                        )
                    },
                    onStatus = { message -> Log.i(TAG, "Browser audio: $message") },
                    onModeChanged = { webAudioActive ->
                        // FIX62: the WebAudio tap is a capture source
                        // too — log it. Without this, browser-mode
                        // logs showed no CAPTURE_SOURCE at session
                        // start (user phone log 08/12: first source
                        // event 15 min in, when the tap died and
                        // system capture took over), and the capture
                        // heartbeat reported a stale source.
                        if (webAudioActive) {
                            currentCaptureSourceName = "WEBAUDIO"
                            LagLog.event("CAPTURE_SOURCE", "WEBAUDIO")
                        }
                        serviceScope.launch(Dispatchers.IO) {
                            if (webAudioActive) {
                                // Stop system playback capture only after the first
                                // non-silent WebAudio PCM block has reached this service.
                                audioCaptureManager?.stopCapture()
                                audioCaptureManager = null
                                Log.i(TAG, "WebAudio active: system capture stopped to prevent duplicate PCM")
                            } else if (DubbingSessionRepository.isDubbingRunning.value &&
                                audioCaptureManager == null && mediaProjection != null) {
                                val projectionForFallback = mediaProjection
                                // FIX41: in browser mode with a voice dub, the
                                // tap dying mid-session means the original audio
                                // would play live while the picture is delayed
                                // — switch on the delayed-background mode
                                // (FIX37's end state) instead of the plain mono
                                // fallback. External mode / subtitle-only keep
                                // the mono fallback.
                                if (dubbingMode != UserPreferencesRepository.MODE_SUBTITLE_ONLY &&
                                    !delayedBackgroundActive.get()) {
                                    activateDelayedBackground(projectionForFallback!!)
                                } else {
                                    audioCaptureManager = newCaptureManager()
                                    audioCaptureManager?.startCapture(projectionForFallback!!, applicationInfo.uid) { pcmData ->
                                        if (BrowserAudioBridge.isActive) return@startCapture
                                        // FIX53/FIX56: half-duplex echo gate (MIC path
                                        // only) — while the dub voice sounds, feed
                                        // silence instead of the mic chunk (echo
                                        // protection + real-time stream pace).
                                        if (holdMicChunkAsSilence(pcmData)) return@startCapture
                                        firstAudioSentAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                                        webSocketManager?.sendAudioData(pcmData)
                                        val amp = DubbingSessionRepository.audioAmplitude.value
                                        DubbingSessionRepository.setAudioAmplitude(AudioUtils.processPcmAmplitude(pcmData, amp))
                                    }
                                    Log.w(TAG, "WebAudio unavailable: system capture fallback resumed")
                                }
                            }
                        }
                    }
                )

                audioCaptureManager = newCaptureManager()
                val appUid = applicationInfo.uid
                // FIX19: external-app mode always uses system capture (the
                // video is in another app); otherwise keep the old rule.
                // (useSystemCapture was decided once at session start,
                // next to alarmMode, so the mode and the capture agree.)
                if (useSystemCapture) mediaProjection?.let { projection ->
                    if (alarmMode) {
                        // FIX29: stereo capture — the mono downmix feeds
                        // Gemini exactly as before, the stereo feeds the
                        // voice-filtered background player.
                        audioCaptureManager?.startCaptureStereo(
                            projection, appUid,
                            onMonoAudioData = { pcmData ->
                                if (BrowserAudioBridge.isActive) return@startCaptureStereo
                                // FIX53/FIX56: half-duplex echo gate (MIC path
                                // only) — while the dub voice sounds, feed
                                // silence instead of the mic chunk (echo
                                // protection + real-time stream pace).
                                if (holdMicChunkAsSilence(pcmData)) return@startCaptureStereo
                                firstAudioSentAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                                webSocketManager?.sendAudioData(pcmData)
                                val currentAmp = DubbingSessionRepository.audioAmplitude.value
                                DubbingSessionRepository.setAudioAmplitude(
                                    AudioUtils.processPcmAmplitude(pcmData, currentAmp)
                                )
                            },
                            onStereoAudioData = { stereoData ->
                                // FIX37: in browser delayed-background mode
                                // the background player is the only original
                                // audio (the WebView is muted), so keep
                                // feeding it even if the WebAudio tap comes
                                // alive later. External mode keeps the old
                                // guard.
                                // FIX53: never feed the background player
                                // from the MIC (see the other stereo
                                // callback) — the delayed background
                                // would be re-captured and echoed back
                                // into Gemini a delay later.
                                if (audioCaptureManager?.activeSource?.isMic == true) return@startCaptureStereo
                                backgroundAudioPlayer?.feedPcm(stereoData)
                            }
                        )
                    } else {
                        audioCaptureManager?.startCapture(projection, appUid) { pcmData ->
                            // Once a non-silent WebAudio block arrives, stop forwarding
                            // system-captured copies to prevent duplicate Gemini input.
                            if (BrowserAudioBridge.isActive) return@startCapture
                            // FIX53/FIX56: half-duplex echo gate (MIC path
                            // only) — while the dub voice sounds, feed
                            // silence instead of the mic chunk (echo
                            // protection + real-time stream pace).
                            if (holdMicChunkAsSilence(pcmData)) return@startCapture
                            firstAudioSentAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                            webSocketManager?.sendAudioData(pcmData)
                            val currentAmp = DubbingSessionRepository.audioAmplitude.value
                            DubbingSessionRepository.setAudioAmplitude(
                                AudioUtils.processPcmAmplitude(pcmData, currentAmp)
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error during dubbing session startup", e)
                DubbingSessionRepository.setConnectionStatus("Error: ${e.message}")
            }
        }
    }

    private fun stopDubbing() {
        LagLog.sessionEnd()
        BrowserAudioBridge.reset()
        DubbingSessionRepository.resetSession()

        audioCaptureManager?.stopCapture()
        audioCaptureManager = null

        // FIX29: stop the background player BEFORE the dub player restores
        // the system volumes, so no burst plays at the restored alarm level.
        backgroundAudioPlayer?.stop()
        backgroundAudioPlayer = null

        audioPlayerManager?.stop()
        audioPlayerManager = null

        webSocketManager?.disconnect()
        webSocketManager = null

        settingsObservationJob?.cancel()
        settingsObservationJob = null
        keyWatchdogJob?.cancel()
        keyWatchdogJob = null
        levelWatchdogJob?.cancel()
        levelWatchdogJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null

        mediaProjection?.stop()
        mediaProjection = null

        // FIX55: remove the overlay widget this session auto-started,
        // so stopping the session cleans up the bubble + controller
        // pill (before, the pill persisted after the session and had
        // to be stopped by hand). A widget the user started manually
        // from the main screen is not session-owned and stays.
        if (overlayAutoStartedBySession) {
            overlayAutoStartedBySession = false
            try {
                stopService(Intent(this, OverlayWidgetService::class.java))
                Log.i(TAG, "FIX55: overlay widget stopped with session")
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop overlay widget", e)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (DubbingSessionRepository.isDubbingRunning.value) {
            stopDubbing()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Live Dubbing Service"
            val descriptionText = "Capturing and streaming audio for dubbing"
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager: NotificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val intent = Intent(this, com.dublive.live.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = android.app.PendingIntent.getActivity(
            this, 0, intent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, AudioDubbingForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = android.app.PendingIntent.getService(
            this, 1, stopIntent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DubLive Live Dubbing")
            .setContentText("Connected and dubbing...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopPendingIntent)
            .setOngoing(true)
            .build()
        }
}
