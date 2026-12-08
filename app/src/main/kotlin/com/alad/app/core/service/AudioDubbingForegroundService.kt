package com.alad.app.core.service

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
import com.alad.app.core.audio.AudioCaptureManager
import com.alad.app.core.audio.AudioPlayerManager
import com.alad.app.core.audio.AudioUtils
import com.alad.app.core.audio.AudioBurstDetector
import com.alad.app.core.audio.BackgroundAudioPlayer
import com.alad.app.core.audio.BrowserAudioBridge
import com.alad.app.core.audio.LatencyEma
import com.alad.app.core.audio.RotationPolicy
import com.alad.app.core.audio.SpeakerPitchClassifier
import com.alad.app.core.audio.SentenceDurationTracker
import com.alad.app.core.mimvox.MimvoxClient
import com.alad.app.core.mimvox.MimvoxDubEngine
import com.alad.app.core.network.ALADWebSocketManager
import com.alad.app.core.util.UtteranceFilter
import com.alad.app.data.repository.DubbingSessionRepository
import com.alad.app.data.repository.UserPreferencesRepository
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
import java.util.concurrent.atomic.AtomicReference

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
        // FIX39: translation overhead added to a source sentence's
        // duration to estimate the whole-sentence latency (the model
        // needs ~1-2 s after the sentence ends to translate it).
        private const val TRANSLATION_OVERHEAD_MS = 1500L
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
    private var webSocketManager: ALADWebSocketManager? = null
    private var settingsObservationJob: Job? = null
    private var catchUpJob: Job? = null
    private var keyWatchdogJob: Job? = null
    private var levelWatchdogJob: Job? = null
    // FIX58: gender-voice switch loop + manual "Giọng Gemini"
    // request collector for the running session.
    private var voiceSwitchJob: Job? = null
    // FIX59: Mimvox dub engine for the running session (null
    // between sessions). Created per session in startDubbing;
    // started/stopped as the voice mode switches.
    private var mimvoxEngine: MimvoxDubEngine? = null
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
                // in JS (see __aladSeekAt in BrowserActivity).
                audioPlayerManager?.clearPendingAudio()
                // FIX59: Mimvox sentences belong to the old
                // position too — discard the queue + in-flight
                // job so nothing from the old scene is read
                // over the new picture minutes later.
                mimvoxEngine?.clearQueue("video-seek")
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
                // FIX58: gender-matched dub voices. Gemini Live
                // Translate sends no speaker diarization and the
                // preset voice is fixed in the session setup, so
                // the app classifies the original speaker by pitch
                // (SpeakerPitchClassifier) and reconnects with the
                // matching preset voice when the speaker changes:
                // female -> female voice, two different women ->
                // two different female voices, male -> male voice.
                // All preset voices are rendered on the phone by
                // Gemini — nothing depends on a PC. Mirroring
                // (dubVoice == "") still wins over the toggle.
                val genderVoiceEnabled = AtomicBoolean(repository.genderVoiceEnabledFlow.first())
                val femaleVoice1 = AtomicReference(repository.femaleVoice1Flow.first())
                val femaleVoice2 = AtomicReference(repository.femaleVoice2Flow.first())
                val maleVoice = AtomicReference(repository.maleVoiceFlow.first())
                val manualVoiceOverride = AtomicBoolean(false)
                val genderVoiceActive = genderVoiceEnabled.get() && dubVoice.isNotEmpty()
                val activeDubVoice = AtomicReference(
                    if (genderVoiceActive) maleVoice.get() else dubVoice
                )
                val activeSpeakerSlot = AtomicReference(
                    when {
                        genderVoiceActive -> "MALE"
                        dubVoice.isEmpty() -> "MIRROR"
                        else -> "FIXED"
                    }
                )
                val lastClassifiedSlot = AtomicReference("MALE")
                val desiredDubVoice = AtomicReference(activeDubVoice.get())
                val desiredSpeakerSlot = AtomicReference(activeSpeakerSlot.get())
                val desiredVoiceSinceMs = AtomicLong(0L)
                val desiredVoiceImmediate = AtomicBoolean(false)
                val voiceReconnectNeeded = AtomicBoolean(false)
                val lastVoiceSwitchAtMs = AtomicLong(0L)
                val speakerClassifier = SpeakerPitchClassifier()
                DubbingSessionRepository.setActiveDubVoice(activeDubVoice.get(), activeSpeakerSlot.get())
                Log.i(TAG, "FIX58 gender voice: enabled=${genderVoiceEnabled.get()} dubVoice='$dubVoice' active='${activeDubVoice.get()}' slot=${activeSpeakerSlot.get()} female1=${femaleVoice1.get()} female2=${femaleVoice2.get()} male=${maleVoice.get()}")
                fun voiceForSlot(slot: String): String = when (slot) {
                    "FEMALE_1" -> femaleVoice1.get()
                    "FEMALE_2" -> femaleVoice2.get()
                    else -> maleVoice.get()
                }

                // FIX59: Mimvox voice mode. Gemini Live still
                // translates; in Mimvox mode its voice chunks
                // are dropped (see onBinaryMessageReceived) and
                // the Vietnamese outputTranscription is read by
                // Mimvox on the PC through the hub bridge,
                // minutes behind the picture (user accepted the
                // lag on 08/12). Switching modes never
                // reconnects the Gemini session, so translation
                // density (IN fragments) is unaffected; a Mimvox
                // voice change is just a different voice_id on
                // the next hub request.
                val voiceMode = AtomicReference(repository.voiceModeFlow.first())
                val hubBaseUrl = AtomicReference(repository.hubBaseUrlFlow.first())
                val mimvoxGenderEnabled = AtomicBoolean(repository.mimvoxGenderEnabledFlow.first())
                val mimvoxFemaleVoice1 = AtomicReference(repository.mimvoxFemaleVoice1Flow.first())
                val mimvoxFemaleVoice2 = AtomicReference(repository.mimvoxFemaleVoice2Flow.first())
                val mimvoxMaleVoice = AtomicReference(repository.mimvoxMaleVoiceFlow.first())
                val mimvoxFixedVoice = AtomicReference(repository.mimvoxFixedVoiceFlow.first())
                val mimvoxAutoFallback = AtomicBoolean(repository.mimvoxAutoFallbackFlow.first())
                val mimvoxMaxLagMinutes = AtomicInteger(repository.mimvoxMaxLagMinutesFlow.first())
                // Declared here (was next to the audio callback)
                // so applyVoiceMode can suppress the first-audio
                // latency seed after a Mimvox -> Gemini switch:
                // measuring from session start then would seed a
                // bogus 18 s delay.
                val firstTranslatedAudioMeasured = AtomicBoolean(false)
                fun mimvoxVoiceForSlot(slot: String): String = when (slot) {
                    "FEMALE_1" -> mimvoxFemaleVoice1.get()
                    "FEMALE_2" -> mimvoxFemaleVoice2.get()
                    else -> mimvoxMaleVoice.get()
                }
                Log.i(TAG, "FIX60 voice mode=${voiceMode.get()} hub=${hubBaseUrl.get()} mimvoxGender=${mimvoxGenderEnabled.get()} mimvoxF1=${mimvoxFemaleVoice1.get()} mimvoxF2=${mimvoxFemaleVoice2.get()} mimvoxMale=${mimvoxMaleVoice.get()} mimvoxFixed=${mimvoxFixedVoice.get()} autoFallback=${mimvoxAutoFallback.get()} maxLag=${mimvoxMaxLagMinutes.get()}min")

                // Probe the hub so a dead PC / disabled Mimvox
                // API is reported the moment Mimvox mode starts,
                // not only when the first sentence fails.
                fun probeMimvox(reason: String) {
                    serviceScope.launch {
                        val result = MimvoxClient.fetchVoices(hubBaseUrl.get())
                        Log.i(TAG, "FIX59 Mimvox probe ($reason): status=${result.status} voices=${result.voices.size} error='${result.error}'")
                        if (voiceMode.get() != UserPreferencesRepository.VOICE_MODE_MIMVOX) return@launch
                        if (result.status != MimvoxClient.Status.READY) {
                            mimvoxEngine?.reportExternalError(
                                MimvoxClient.statusText(result, hubBaseUrl.get()) +
                                    " — bấm Giọng để chuyển về Gemini"
                            )
                        }
                    }
                }

                fun applyVoiceMode(mode: String, reason: String) {
                    val prev = voiceMode.getAndSet(mode)
                    if (mode == UserPreferencesRepository.VOICE_MODE_MIMVOX) {
                        if (prev == mode && mimvoxEngine?.isRunning() == true) return
                        if (prev != mode) {
                            // Drop queued Gemini voice so the two
                            // voices never overlap.
                            audioPlayerManager?.clearPendingAudio()
                        }
                        // Mimvox audio is already minutes late:
                        // no initial voice hold, and no persona
                        // DSP on top of the Mimvox voice (the
                        // "mimvox" sentinel is a non-empty fixed
                        // voice, which skips the DSP in the
                        // player exactly like a preset voice).
                        audioPlayerManager?.setInitialVoiceDelayMs(0L)
                        audioPlayerManager?.setFixedDubVoice("mimvox")
                        if (audioPlayerManager == null) {
                            Log.w(TAG, "FIX59 Mimvox mode ($reason) but no audio player (subtitle-only mode) — engine not started")
                            DubbingSessionRepository.setMimvoxStatus(
                                "Giọng Mimvox cần chế độ có tiếng — đang ở chế độ chỉ phụ đề"
                            )
                        } else {
                            mimvoxEngine?.start()
                            probeMimvox(reason)
                        }
                    } else {
                        if (prev == mode) return
                        // Discard the Mimvox queue + abort the
                        // in-flight job so no Mimvox audio sounds
                        // over the Gemini voice afterwards.
                        mimvoxEngine?.stop(reason)
                        audioPlayerManager?.setFixedDubVoice(activeDubVoice.get())
                        DubbingSessionRepository.setMimvoxStatus("")
                        if (prev == UserPreferencesRepository.VOICE_MODE_MIMVOX) {
                            firstTranslatedAudioMeasured.set(true)
                        }
                    }
                    Log.i(TAG, "FIX59 voice mode $prev -> $mode ($reason)")
                }

                mimvoxEngine?.stop("new-session")
                mimvoxEngine = MimvoxDubEngine(
                    context = applicationContext,
                    hubUrlProvider = { hubBaseUrl.get() },
                    voiceResolver = {
                        if (mimvoxGenderEnabled.get()) {
                            // Slot at sentence-completion time;
                            // UNCERTAIN utterances never update
                            // lastClassifiedSlot, so an unclear
                            // speaker keeps the previous slot.
                            val slot = lastClassifiedSlot.get()
                            slot to mimvoxVoiceForSlot(slot)
                        } else {
                            "FIXED" to mimvoxFixedVoice.get()
                        }
                    },
                    playerProvider = { audioPlayerManager },
                    onStatus = { status ->
                        DubbingSessionRepository.setMimvoxStatus(status)
                    },
                    onHardFailure = { failure ->
                        // Default OFF: never switch voices on
                        // our own. Only the user's opt-in
                        // auto-fallback lands here.
                        if (mimvoxAutoFallback.get() &&
                            voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX
                        ) {
                            Log.w(TAG, "FIX59 Mimvox hard failure ($failure) — auto-fallback to Gemini voice (user opt-in)")
                            serviceScope.launch {
                                try {
                                    repository.updateVoiceMode(
                                        UserPreferencesRepository.VOICE_MODE_GEMINI
                                    )
                                } catch (_: Exception) {
                                }
                            }
                            applyVoiceMode(
                                UserPreferencesRepository.VOICE_MODE_GEMINI,
                                "auto-fallback:$failure"
                            )
                            DubbingSessionRepository.setConnectionStatus(
                                "Giọng Mimvox lỗi — đã tự chuyển về giọng Gemini"
                            )
                        } else {
                            Log.w(TAG, "FIX59 Mimvox hard failure ($failure) — staying in Mimvox mode (auto-fallback off), user can switch with the Giọng button")
                        }
                    },
                    initialMaxLagMinutes = mimvoxMaxLagMinutes.get()
                )
                val dubbingMode = repository.dubbingModeFlow.first()
                val showDualSubtitles = repository.showDualSubtitlesFlow.first()
                val externalAppMode = repository.externalAppModeFlow.first()
                // FIX29 (cách B): "bỏ âm tiếng gốc, chỉ giữ âm nền". Only in
                // external-app mode with a voice dub (subtitle-only has no
                // voice to dub over the background). Read once at session
                // start — flipping the switch mid-session takes effect on
                // the next dub start, like the external-app switch itself.
                val filterOriginalVoice = repository.filterOriginalVoiceFlow.first()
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
                val useSystemCapture = externalAppMode || !BrowserAudioBridge.isActive
                val browserDelayedBackground = !externalAppMode && useSystemCapture
                val alarmMode = (externalAppMode && filterOriginalVoice || browserDelayedBackground) &&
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
                // FIX19: live mirror of the external-app mode switch, so the
                // voice hold can be dropped even if the user flips the switch
                // mid-session (before the first translated audio arrives).
                // FIX39: moved up here (was below the text callbacks) so the
                // source-text sampler can read the current mode too.
                var activeExternalMode = externalAppMode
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
                fun reconnectNow(reason: String = "reconnect"): Boolean {
                    if (!reconnectInFlight.compareAndSet(false, true)) return false
                    serviceScope.launch {
                        try {
                            if (!DubbingSessionRepository.isDubbingRunning.value) return@launch
                            val lang = repository.targetLangFlow.first()
                            val dialect = repository.targetDialectFlow.first()
                            val voice = repository.voicePersonaFlow.first()
                            // FIX51/FIX58: reconnects open a new
                            // session, so the preset voice must be
                            // re-sent — the ACTIVE voice (gender-
                            // matched or manually picked), not the
                            // stored fixed-voice preference, or a
                            // key rotation would silently revert a
                            // female speaker to the fixed voice.
                            val reconnectDubVoice = activeDubVoice.get()
                            voiceReconnectNeeded.set(false)
                            Log.i(TAG, "FIX58 reconnect ($reason) with voice='$reconnectDubVoice' slot=${activeSpeakerSlot.get()}")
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
                    return true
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


                // FIX58: voice switching. Changing the preset voice
                // means a fresh Live session (the voice is fixed in
                // the setup message; there is no mid-session update),
                // so switches are debounced: a new speaker must be
                // confirmed (two utterances, or one long utterance),
                // at least 7 s must pass between automatic switches,
                // and the switch waits for the current dub phrase to
                // finish (max 2.5 s) so it does not cut a sentence.
                // A manual pick from the "Giọng Gemini" button is
                // immediate. Reconnects keep the VAD gate state
                // (disconnect(resetGate=false)), so the adapted
                // FIX57 threshold survives every voice switch.
                val candidateSlot = AtomicReference("")
                val candidateUtterances = AtomicInteger(0)
                val candidateUtteranceId = AtomicInteger(-1)

                fun requestVoiceSwitch(slot: String, voice: String, reason: String, immediate: Boolean) {
                    if (voice == activeDubVoice.get() && slot == activeSpeakerSlot.get()) return
                    if (voice != desiredDubVoice.get() || slot != desiredSpeakerSlot.get()) {
                        desiredVoiceSinceMs.set(SystemClock.elapsedRealtime())
                    }
                    desiredDubVoice.set(voice)
                    desiredSpeakerSlot.set(slot)
                    desiredVoiceImmediate.set(immediate)
                    Log.i(TAG, "FIX58 voice switch requested: ${activeDubVoice.get()} (${activeSpeakerSlot.get()}) -> $voice ($slot), reason=$reason immediate=$immediate")
                }

                fun handleSpeakerDecision(d: SpeakerPitchClassifier.Decision) {
                    Log.i(TAG, "FIX58 utterance #${d.utteranceId} final=${d.final} f0=${"%.1f".format(d.medianF0Hz)}Hz frames=${d.confidentFrames} voiced=${d.voicedMs}ms slot=${d.slot} clusters=${"%.0f".format(d.femaleCluster1Hz)}/${"%.0f".format(d.femaleCluster2Hz)}Hz activeVoice=${activeDubVoice.get()} activeSlot=${activeSpeakerSlot.get()}")
                    if (d.slot == SpeakerPitchClassifier.Slot.UNCERTAIN) return
                    val slot = d.slot.name
                    // FIX59: always track the classified slot —
                    // Mimvox sentences are assigned by it even
                    // when the Gemini gender switch is off. An
                    // UNCERTAIN utterance returns above, so the
                    // previous slot stands.
                    lastClassifiedSlot.set(slot)
                    if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX) {
                        // No Gemini reconnect for a speaker
                        // change in Mimvox mode: the next
                        // sentence simply carries another
                        // voice_id.
                        Log.i(TAG, "FIX59 Mimvox speaker slot=$slot (next sentences use voice=${if (mimvoxGenderEnabled.get()) mimvoxVoiceForSlot(slot) else mimvoxFixedVoice.get()})")
                        return
                    }
                    if (!genderVoiceEnabled.get() || manualVoiceOverride.get()) return
                    val voice = voiceForSlot(slot)
                    if (voice == activeDubVoice.get()) {
                        candidateSlot.set("")
                        candidateUtterances.set(0)
                        return
                    }
                    if (candidateSlot.get() != slot) {
                        candidateSlot.set(slot)
                        candidateUtterances.set(1)
                        candidateUtteranceId.set(d.utteranceId)
                    } else if (candidateUtteranceId.get() != d.utteranceId) {
                        candidateUtterances.incrementAndGet()
                        candidateUtteranceId.set(d.utteranceId)
                    }
                    val confirmed = candidateUtterances.get() >= 2 || d.voicedMs >= 1800L
                    if (confirmed) {
                        requestVoiceSwitch(
                            slot, voice,
                            "gender f0=${"%.1f".format(d.medianF0Hz)}Hz utterances=${candidateUtterances.get()} voiced=${d.voicedMs}ms",
                            immediate = false
                        )
                    } else {
                        Log.i(TAG, "FIX58 candidate $slot not yet confirmed (utterances=${candidateUtterances.get()} voiced=${d.voicedMs}ms) — keeping ${activeDubVoice.get()}")
                    }
                }

                fun feedSpeakerClassifier(pcmData: ByteArray, held: Boolean = false) {
                    // FIX59: the classifier also feeds Mimvox
                    // slot assignment, so it runs in Mimvox
                    // gender mode even when the Gemini gender
                    // switch / manual override would stop it.
                    val classifierNeeded =
                        (genderVoiceEnabled.get() && !manualVoiceOverride.get()) ||
                            (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX &&
                                mimvoxGenderEnabled.get())
                    if (!classifierNeeded) return
                    try {
                        val decisions = speakerClassifier.feed(
                            pcmData, SystemClock.elapsedRealtime(), held
                        )
                        decisions.forEach { handleSpeakerDecision(it) }
                    } catch (e: Exception) {
                        Log.w(TAG, "FIX58 speaker classifier error", e)
                    }
                }

                voiceSwitchJob?.cancel()
                voiceSwitchJob = serviceScope.launch {
                    // Manual picks from the "Giọng Gemini" button
                    // (main screen + floating pill).
                    launch {
                        DubbingSessionRepository.manualVoiceRequests.collect { req ->
                            if (!DubbingSessionRepository.isDubbingRunning.value) return@collect
                            Log.i(TAG, "FIX58 manual voice request: kind=${req.kind} voice='${req.voiceId}' slot=${req.slot} active='${activeDubVoice.get()}' (${activeSpeakerSlot.get()})")
                            when (req.kind) {
                                "auto" -> {
                                    applyVoiceMode(
                                        UserPreferencesRepository.VOICE_MODE_GEMINI,
                                        "manual-auto"
                                    )
                                    genderVoiceEnabled.set(true)
                                    manualVoiceOverride.set(false)
                                    val slot = lastClassifiedSlot.get()
                                    requestVoiceSwitch(slot, voiceForSlot(slot), "manual-auto", immediate = true)
                                }
                                "fixed" -> {
                                    applyVoiceMode(
                                        UserPreferencesRepository.VOICE_MODE_GEMINI,
                                        "manual-fixed"
                                    )
                                    genderVoiceEnabled.set(false)
                                    manualVoiceOverride.set(true)
                                    requestVoiceSwitch(
                                        if (req.voiceId.isEmpty()) "MIRROR" else "FIXED",
                                        req.voiceId, "manual-fixed", immediate = true
                                    )
                                }
                                "slot" -> {
                                    when (req.slot) {
                                        "FEMALE_1" -> femaleVoice1.set(req.voiceId)
                                        "FEMALE_2" -> femaleVoice2.set(req.voiceId)
                                        "MALE" -> maleVoice.set(req.voiceId)
                                    }
                                    if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_GEMINI &&
                                        genderVoiceEnabled.get() && !manualVoiceOverride.get() &&
                                        activeSpeakerSlot.get() == req.slot
                                    ) {
                                        requestVoiceSwitch(req.slot, req.voiceId, "manual-slot", immediate = true)
                                    }
                                }
                                // FIX59: Mimvox picks. None of
                                // these reconnects Gemini.
                                "mimvox_auto" -> {
                                    mimvoxGenderEnabled.set(true)
                                    applyVoiceMode(
                                        UserPreferencesRepository.VOICE_MODE_MIMVOX,
                                        "manual-mimvox-auto"
                                    )
                                }
                                "mimvox_fixed" -> {
                                    mimvoxFixedVoice.set(req.voiceId)
                                    mimvoxGenderEnabled.set(false)
                                    applyVoiceMode(
                                        UserPreferencesRepository.VOICE_MODE_MIMVOX,
                                        "manual-mimvox-fixed"
                                    )
                                }
                                "mimvox_slot" -> {
                                    when (req.slot) {
                                        "FEMALE_1" -> mimvoxFemaleVoice1.set(req.voiceId)
                                        "FEMALE_2" -> mimvoxFemaleVoice2.set(req.voiceId)
                                        "MALE" -> mimvoxMaleVoice.set(req.voiceId)
                                    }
                                    Log.i(TAG, "FIX59 Mimvox slot ${req.slot} -> ${req.voiceId} (applies from the next sentence)")
                                }
                            }
                        }
                    }
                    while (isActive) {
                        delay(250L)
                        if (!DubbingSessionRepository.isDubbingRunning.value) continue
                        if (voiceReconnectNeeded.get() && !reconnectInFlight.get()) {
                            reconnectNow("voice-switch-retry")
                            continue
                        }
                        // FIX59: no Gemini voice reconnects
                        // while Mimvox is the speaking voice. A
                        // pending desired voice is applied when
                        // the user switches back to Gemini (the
                        // manual pick re-requests it then).
                        if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX) continue
                        val desired = desiredDubVoice.get()
                        if (desired == activeDubVoice.get() &&
                            desiredSpeakerSlot.get() == activeSpeakerSlot.get()
                        ) continue
                        val now = SystemClock.elapsedRealtime()
                        val age = now - desiredVoiceSinceMs.get()
                        if (!desiredVoiceImmediate.get()) {
                            val sinceSwitch = now - lastVoiceSwitchAtMs.get()
                            if (lastVoiceSwitchAtMs.get() > 0L && sinceSwitch < 7000L) continue
                            if (audioPlayerManager?.isDubSounding() == true && age < 2500L) continue
                        }
                        val oldVoice = activeDubVoice.get()
                        val oldSlot = activeSpeakerSlot.get()
                        activeDubVoice.set(desired)
                        activeSpeakerSlot.set(desiredSpeakerSlot.get())
                        lastVoiceSwitchAtMs.set(now)
                        audioPlayerManager?.setFixedDubVoice(desired)
                        DubbingSessionRepository.setActiveDubVoice(desired, activeSpeakerSlot.get())
                        Log.i(TAG, "FIX58 voice switch: $oldVoice ($oldSlot) -> $desired (${activeSpeakerSlot.get()}) after pending ${age}ms — reconnecting")
                        voiceReconnectNeeded.set(true)
                        reconnectNow("voice-switch")
                    }
                }

                // FIX56: if the echo gate holds this mic chunk, feed
                // digital silence of the same size in its place and
                // return true (the caller then skips the real chunk).
                // Returns false when the chunk may flow normally.
                fun holdMicChunkAsSilence(pcmData: ByteArray): Boolean {
                    if (!micInputHeld()) return false
                    // FIX58: held mic audio is our own dub voice
                    // coming back — it must not vote in the speaker
                    // classifier (only its timestamp advances).
                    feedSpeakerClassifier(pcmData, held = true)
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

                webSocketManager = ALADWebSocketManager(okHttpClient)

                // FIX20: auto catch-up speed coordination. The effective
                // playback speed is the faster of the user's chosen speed
                // and the catch-up speed (0 = catch-up off). Both the
                // settings observer (item 3) and the catch-up loop go
                // through this helper so they never fight over the
                // AudioTrack, and the track is only touched when the
                // effective speed actually changes.
                var basePlaybackSpeed = DubbingSessionRepository.dubbingPlaybackSpeed.value
                var catchUpSpeed = 0f
                var lastAppliedSpeed = -1f
                val applyEffectivePlaybackSpeed: () -> Unit = {
                    val effective = maxOf(basePlaybackSpeed, catchUpSpeed).coerceIn(0.75f, 1.35f)
                    if (effective != lastAppliedSpeed) {
                        lastAppliedSpeed = effective
                        audioPlayerManager?.setPlaybackSpeed(effective)
                    }
                }

                // Initialize AudioPlayerManager if not in SUBTITLE_ONLY mode
                if (dubbingMode != UserPreferencesRepository.MODE_SUBTITLE_ONLY) {
                    audioPlayerManager = AudioPlayerManager(applicationContext)
                    // FIX46: surface headphone-routing failures (missing
                    // Bluetooth permission, pin refused) under the status
                    // badge instead of failing silently to the speaker.
                    audioPlayerManager?.onRoutingWarning = { warning ->
                        DubbingSessionRepository.setRoutingWarningDub(warning)
                    }
                    // FIX29: alarm mode mutes the other app (STREAM_MUSIC
                    // -> 0) and moves the dub onto the notification stream
                    // (FIX49; was the alarm stream).
                    audioPlayerManager?.start(useAlarmStream = alarmMode)
                    audioPlayerManager?.setVoicePersona(voicePersona)
                    // FIX51: tell the player which preset voice the
                    // model is speaking with, so it can skip the
                    // persona DSP (set once per session, next to
                    // setVoicePersona — NOT live-collected: the model
                    // voice is fixed at setup).
                    // FIX58: active (gender/manual) voice.
                    // FIX59: in Mimvox mode the "mimvox" sentinel
                    // skips the persona DSP for Mimvox audio.
                    audioPlayerManager?.setFixedDubVoice(
                        if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX) "mimvox"
                        else activeDubVoice.get()
                    )
                    audioPlayerManager?.setDubbingAudio(volumeRatio, isDubbingMuted)
                    audioPlayerManager?.setOriginalMediaAudio(originalVolume, isOriginalMuted)
                    applyEffectivePlaybackSpeed()

                    if (alarmMode) {
                        // FIX29: play the voice-filtered background (music
                        // + effects, dialogue removed) on the notification
                        // stream under the dub (FIX49; was the alarm
                        // stream). The "original media" slider now
                        // drives this background loudness.
                        // FIX37: in browser delayed-background mode the
                        // filter follows the user's switch (off = the full
                        // original audio, dialogue included) and the
                        // background is delayed to match the picture, so
                        // the music and effects stay in sync with it.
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
                        backgroundAudioPlayer?.setVolume(originalVolume, isOriginalMuted)
                        backgroundAudioPlayer?.setFilterEnabled(filterOriginalVoice)
                        if (browserDelayedBackground) {
                            backgroundAudioPlayer?.setDelayMs(
                                DubbingSessionRepository.selectedMediaDelayMs.value.toLong()
                            )
                            DubbingSessionRepository.setConnectionStatus(
                                "Tiếng gốc đang trễ theo hình qua kênh thông báo — nhạc nền vẫn giữ nguyên"
                            )
                        } else {
                            DubbingSessionRepository.setConnectionStatus("Đang lọc giọng gốc — tiếng nền + giọng dịch phát qua kênh thông báo")
                        }
                        Log.i(TAG, "Voice-filter mode on: background player started (notification stream)")
                    }
                }

                // FIX59: session starts in Mimvox mode — start
                // the engine now that the player exists (and
                // probe the hub so a dead PC is reported at
                // once). In Gemini mode this is a no-op.
                if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX) {
                    applyVoiceMode(
                        UserPreferencesRepository.VOICE_MODE_MIMVOX,
                        "session-start"
                    )
                }

                webSocketManager?.onStatusChanged = { status ->
                    // FIX27: a successful Live setup ends the error episode —
                    // a later quota error may flip to the other key again.
                    // FIX28: it also clears the auto-reconnect failure count.
                    if (status == "Gemini Ready") {
                        geminiFailoverTried.set(false)
                        failedReconnects.set(0)
                    }
                    DubbingSessionRepository.setConnectionStatus(status)
                }

                // FIX27: Gemini reported a key/quota error on the Live
                // connection. Switch to the other key and reconnect instead
                // of stopping the dub; if both keys are spent, say so.
                webSocketManager?.onKeyError = { errMsg ->
                    if (switchGeminiKey(errMsg)) {
                        reconnectNow()
                    } else if (!reconnectInFlight.get()) {
                        // FIX28: if a rotation/stall reconnect is already
                        // running, this error belongs to the dying socket —
                        // say nothing, the fresh session is on its way.
                        val both = geminiKeys[0].isNotEmpty() && geminiKeys[1].isNotEmpty()
                        DubbingSessionRepository.setConnectionStatus(
                            if (both) "Cả 2 key Gemini đều hết hạn mức — hạn mức miễn phí hồi lại theo ngày"
                            else "Lỗi key Gemini: $errMsg"
                        )
                    }
                }

                // FIX28: the socket dropped on its own (server closed the
                // session, network hiccup...) — reconnect without making
                // the user stop/start by hand, alternating keys so a dead
                // key is not retried immediately. After 5 straight failures
                // with no successful setup in between, stop trying and say
                // so instead of looping forever on a dead network.
                // NOTE: no `return@onDisconnected` here — a lambda assigned
                // to a property has no implicit label (that broke the first
                // FIX28 build), so this is plain if/else.
                webSocketManager?.onDisconnected = { code, reason ->
                    if (DubbingSessionRepository.isDubbingRunning.value) {
                        if (failedReconnects.get() >= MAX_AUTO_RECONNECTS) {
                            DubbingSessionRepository.setConnectionStatus(
                                "Mất kết nối Gemini — kiểm tra mạng rồi bật lại"
                            )
                        } else {
                            failedReconnects.incrementAndGet()
                            serviceScope.launch {
                                delay(2000)
                                if (DubbingSessionRepository.isDubbingRunning.value) {
                                    // FIX53: Gemini closes an idle
                                    // session with 1008 "Session closed
                                    // due to client inactivity" after
                                    // ~2 min with no audio in. That is
                                    // not a key/quota failure — rotating
                                    // to the other key every 2 minutes
                                    // just burns both keys. Reconnect
                                    // on the SAME key instead.
                                    if (code == 1008 && reason.contains("inactivity", ignoreCase = true)) {
                                        Log.i(TAG, "FIX53: session closed for inactivity — reconnecting on the same key (no failover)")
                                        DubbingSessionRepository.setConnectionStatus("Phiên đóng do không có tiếng vào — đang nối lại bằng key hiện tại")
                                        reconnectNow()
                                    } else {
                                        rotateKeyAndReconnect("disconnect")
                                    }
                                }
                            }
                        }
                    }
                }

                // FIX17: the translate model returns translated AUDIO (the dubbing
                // voice, played through AudioPlayerManager) plus outputTranscription
                // text for subtitles. It never emits [[TVB:...]] speaker markers —
                // formatting requests are unsupported in translation mode — so the
                // old code routed every text delta through a marker parser that
                // dropped it all: no subtitles and no voice. Subtitles now come
                // straight from the transcription delta, and the Android TTS
                // director is no longer used (it would double-speak over Gemini).
                // FIX34: translated text of the CURRENT voice burst, for the
                // FIX30 noise gate. The gate used to judge each chunk by the
                // live subtitle, which accumulates across turns (turnComplete
                // never fires, so it is never cleared) — after a cry scene
                // the stale cry text made the gate drop the first chunks of
                // the next real sentence. Now the text resets at each burst
                // start (see the FIX33 sampler below), so a burst is judged
                // only by its own words. Written from the text callback,
                // read/cleared from the audio callback — both run on the
                // WebSocket reader thread, so no synchronization is needed.
                val burstTranslatedText = StringBuilder()

                // FIX32/FIX33/FIX39: continuous auto-delay adaptation.
                // (Moved up here so the source-text callback below can
                // feed it too; see the FIX39 note there.)
                val latencyEma = LatencyEma()
                // FIX43: 500 ms burst gap (was the 1000 ms default). In phrase
                // mode the latency sampler only runs at burst starts; rapid
                // dialogue (Cantonese film, 24/11) has < 1 s pauses between
                // phrases, so no burst ever started and the auto delay stayed
                // frozen at its 5.238 s seed. 500 ms catches those pauses;
                // the EMA (30%/sample) + 500 ms deadband still smooth out
                // any noisy sample from a mid-phrase pause.
                val burstDetector = AudioBurstDetector(500L)
                val sentenceDurationTracker = SentenceDurationTracker()
                // FIX56: count of auto-delay latency samples taken
                // this session (logged with every sample so a test
                // can count them; FIX55 managed only 2 in 13.75 min
                // because silence padding kept the burst detector
                // from ever seeing a gap).
                var autoDelaySamples = 0

                webSocketManager?.onTextMessageReceived = { textDelta ->
                    // FIX28: translated output proves the key is alive.
                    lastOutputAtMs.set(SystemClock.elapsedRealtime())
                    burstTranslatedText.append(textDelta)
                    DubbingSessionRepository.appendSubtitleText(textDelta)
                    // FIX59: in Mimvox mode the Vietnamese
                    // transcription is also accumulated into
                    // complete sentences for Mimvox to read.
                    // The bubble above stays real-time either way.
                    if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX) {
                        mimvoxEngine?.onTranslatedDelta(textDelta)
                    }
                }

                webSocketManager?.onSourceTextReceived = { sourceChunk ->
                    // FIX56: input transcription is the stall
                    // watchdog's liveness signal (see
                    // IN_STALL_TIMEOUT_MS) — arm it, stamp it, and
                    // clear the stall escalation.
                    lastInputTranscriptionAtMs.set(SystemClock.elapsedRealtime())
                    inputTranscriptionSeen.set(true)
                    consecutiveInStalls.set(0)
                    DubbingSessionRepository.appendSourceSubtitleText(sourceChunk)
                    // FIX39: whole-sentence mode — time source sentences
                    // from the live transcription. Burst sampling fails
                    // here: the model speaks continuously with no >= 1 s
                    // gap, so no burst start ever fires and the delay
                    // freezes at its seed (16.134 s on the user's phone).
                    // A source sentence's duration + the translation
                    // overhead IS the latency in this mode (the model
                    // waits for the full sentence, then translates it).
                    if (wholeSentence && !activeExternalMode) {
                        val nowMs = SystemClock.elapsedRealtime()
                        for (duration in sentenceDurationTracker.onText(sourceChunk, nowMs)) {
                            val current = DubbingSessionRepository.estimatedDubbingDelayMs.value
                            val updated = latencyEma.sample(duration + TRANSLATION_OVERHEAD_MS, current.toLong())
                            autoDelaySamples++
                            if (updated != null) {
                                DubbingSessionRepository.setEstimatedDubbingDelayMs(updated)
                            }
                            Log.i(TAG, "FIX56: auto-delay sample #$autoDelaySamples ${duration + TRANSLATION_OVERHEAD_MS}ms (whole-sentence: source ${duration}ms + overhead, EMA ${latencyEma.ema()}ms, delay $current -> ${updated ?: current}ms)")
                        }
                    }
                }

                // FIX32/FIX33: continuous auto-delay adaptation. Before
                // FIX32 the auto delay was measured exactly once (the first
                // translated audio) and then frozen — and that first
                // latency was clamped at 8 s, so the delay showed exactly
                // 10 s (8 + 2) on every video. FIX32 added per-turn EMA
                // sampling, but armed it on the turn-complete signal — and
                // the translate model does not send turn-complete, so no
                // sample ever ran (the delay stayed at its 12.901 s seed
                // for 24 minutes on the user's phone). FIX33 samples on
                // burst starts instead: a translated-audio chunk arriving
                // after >= 1 s of silence. Same EMA, same guards; only
                // the trigger changed. (latencyEma / burstDetector are
                // defined above the text callbacks so FIX39 can use them.)

                webSocketManager?.onTurnComplete = {
                    // FIX28: a completed turn is translated output too.
                    lastOutputAtMs.set(SystemClock.elapsedRealtime())
                    // FIX59: a completed turn ends the current
                    // Mimvox sentence (the engine's noise filter
                    // still applies before anything is queued).
                    if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX) {
                        mimvoxEngine?.flushBuffer("turn-complete")
                    }
                    // FIX21 safety net: if the whole turn was only non-verbal
                    // noise (a pain cry, a groan, laughter...), drop its
                    // queued audio and clear the subtitle at once instead of
                    // letting it linger. The system instruction is the main
                    // filter; this catches the cases where the model
                    // vocalized a groan anyway. In external-app mode the
                    // audio is usually already played by now, so the
                    // instruction does the work there; in browser mode the
                    // audio is still queued behind the video delay and this
                    // drops it before it is heard.
                    val sourceText = DubbingSessionRepository.liveSourceSubtitleText.value
                    val translatedText = DubbingSessionRepository.liveSubtitleText.value
                    if (UtteranceFilter.isMeaningless(sourceText) || UtteranceFilter.isMeaningless(translatedText)) {
                        audioPlayerManager?.clearPendingAudio()
                        DubbingSessionRepository.clearSubtitle()
                        Log.i(TAG, "Filtered meaningless utterance (source='$sourceText' translated='$translatedText')")
                    } else {
                        DubbingSessionRepository.onTurnComplete()
                    }
                }

                var activeDubbingMode = dubbingMode
                val firstAudioSentAtMs = AtomicLong(0L)
                // firstTranslatedAudioMeasured is declared with
                // the FIX59 Mimvox state above (applyVoiceMode
                // needs it).
                var mimvoxDroppedVoiceChunks = 0

                webSocketManager?.onBinaryMessageReceived = onBinary@{ audioChunk ->
                    // FIX56: the model streams digital-silence padding
                    // chunks while it has nothing to say (98% of
                    // chunks in the FIX53 test). Silence proves
                    // nothing: it must not count as translated
                    // output for the stall/rotation watchdogs, must
                    // not seed the first-latency measurement, and
                    // must not feed the burst detector (with silence
                    // fed in, chunk gaps never reach 500 ms, no burst
                    // ever starts, and the auto delay took only 2
                    // samples in 13.75 minutes in the FIX55 test).
                    val isVoiceChunk = AudioUtils.peakAbs(audioChunk) >= VOICE_CHUNK_PEAK
                    // FIX28: translated audio proves the key is alive.
                    if (isVoiceChunk) {
                        lastOutputAtMs.set(SystemClock.elapsedRealtime())
                    }
                    // FIX59: in Mimvox mode Gemini's own voice
                    // must never sound — Mimvox reads the
                    // transcription instead, and two voices
                    // overlapping would be unintelligible (and
                    // the echo gate would hold the mic for the
                    // wrong voice). Drop every output chunk
                    // here, before the latency/burst/playback
                    // path; liveness above still counts, so the
                    // stall/rotation watchdogs behave exactly
                    // as in Gemini mode.
                    if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX) {
                        if (isVoiceChunk) {
                            mimvoxDroppedVoiceChunks++
                            if (mimvoxDroppedVoiceChunks == 1 ||
                                mimvoxDroppedVoiceChunks % 100 == 0
                            ) {
                                Log.i(TAG, "FIX59 Mimvox mode: dropped $mimvoxDroppedVoiceChunks Gemini voice chunks so far (Mimvox is the speaking voice)")
                            }
                        }
                        return@onBinary
                    }
                    if (isVoiceChunk && !firstTranslatedAudioMeasured.get()) {
                        val sentAt = firstAudioSentAtMs.get()
                        if (sentAt > 0L) {
                            // FIX32: the first-latency clamp was 8 s, so the
                            // delay showed exactly 10 s (8 + 2) whenever the
                            // first translation took 8 s or more — which is
                            // nearly always (cold start + first phrase).
                            // 18 s lets the seed reach the 20 s delay cap.
                            val elapsed = (SystemClock.elapsedRealtime() - sentAt).coerceIn(0L, 18000L)
                            firstTranslatedAudioMeasured.set(true)
                            latencyEma.seed(elapsed)
                            if (activeExternalMode) {
                                // FIX19: the video plays in another app and is
                                // NOT delayed, so there is nothing to align
                                // the voice with — play it the moment it
                                // arrives. Only Gemini's own translation
                                // latency (~1-2 s) remains, and no app can
                                // remove that: the model must hear a phrase
                                // before it can translate it.
                                audioPlayerManager?.setInitialVoiceDelayMs(0L)
                                Log.i(TAG, "External-app mode: first translation latency=${elapsed}ms; no voice hold")
                            } else {
                                // Add a modest playback safety margin; keep the automatic range bounded.
                                // FIX31: adaptive delay cap 10s -> 20s.
                                val adaptiveDelay = (elapsed + 2000L).coerceIn(3000L, 20000L).toInt()
                                DubbingSessionRepository.setEstimatedDubbingDelayMs(adaptiveDelay)
                                val selectedDelay = DubbingSessionRepository.selectedMediaDelayMs.value
                                val remainingVoiceDelay = (selectedDelay - elapsed).coerceAtLeast(0L)
                                audioPlayerManager?.setInitialVoiceDelayMs(remainingVoiceDelay)
                                Log.i(TAG, "First translation latency=${elapsed}ms; source delay=${selectedDelay}ms; translated voice hold=${remainingVoiceDelay}ms")
                            }
                        }
                    }
                    // FIX33: burst-start latency sample for the continuous
                    // auto delay. The detector is fed for every chunk;
                    // only a burst start samples (the first chunk of the
                    // session counts as a burst start, and its sample just
                    // refines the seed). Skipped in external-app mode (no
                    // media delay there) and when no utterance has been
                    // seen yet. A stale utterance start (older than 20 s)
                    // means this burst belongs to an older utterance —
                    // skip the sample instead of feeding a wrong latency
                    // into the EMA.
                    val nowMs = SystemClock.elapsedRealtime()
                    // FIX56: only voice chunks feed the burst
                    // detector — silence padding arrives with
                    // <500 ms gaps forever, so fed with every chunk
                    // the detector never saw a burst start and the
                    // auto delay starved (2 samples in 13.75 min,
                    // FIX55). Voice bursts have real pauses between
                    // phrases, so samples now arrive per phrase.
                    val isBurstStart = isVoiceChunk && burstDetector.onChunk(nowMs)
                    // FIX34: a new burst resets the gate's text, so the
                    // burst is judged only by its own words.
                    if (isBurstStart) burstTranslatedText.clear()
                    if (!activeExternalMode && isBurstStart) {
                        // FIX38: whole-sentence mode translates per
                        // sentence, so its latency is measured from the
                        // sentence start — measuring from the last clause
                        // (a pause over 450 ms opens a new utterance)
                        // understates the latency, leaves the picture
                        // under-delayed, and the voice trails the lips.
                        // Phrase mode keeps the utterance start.
                        val utteranceStart = if (wholeSentence) {
                            webSocketManager?.lastSentenceStartMs() ?: -1L
                        } else {
                            webSocketManager?.lastUtteranceStartMs() ?: -1L
                        }
                        if (utteranceStart > 0L && nowMs - utteranceStart <= 20000L) {
                            val current = DubbingSessionRepository.estimatedDubbingDelayMs.value
                            val sampleMs = nowMs - utteranceStart
                            val updated = latencyEma.sample(sampleMs, current.toLong())
                            autoDelaySamples++
                            if (updated != null) {
                                DubbingSessionRepository.setEstimatedDubbingDelayMs(updated)
                            }
                            // FIX56: log EVERY sample (with its
                            // running count), not only delay changes,
                            // so sampling density is measurable in a
                            // test log.
                            Log.i(TAG, "FIX56: auto-delay sample #$autoDelaySamples ${sampleMs}ms (EMA ${latencyEma.ema()}ms, delay $current -> ${updated ?: current}ms)")
                        }
                    }
                    if (activeDubbingMode != UserPreferencesRepository.MODE_SUBTITLE_ONLY) {
                        // FIX30: progressive noise gate — while the
                        // translated text of this burst SO FAR is only
                        // cries/groans (no real word yet), drop the voice
                        // chunks instead of speaking them. This works in
                        // external-app mode too, where the turn-complete
                        // filter arrives too late because the voice plays
                        // the moment it arrives. Real sentences are never
                        // dropped: the first real word opens the gate, and
                        // empty text (no transcription yet) means "no
                        // evidence", so the chunk plays.
                        // FIX34: the text judged here is the CURRENT BURST's
                        // text (reset at each burst start above), not the
                        // live subtitle — the subtitle accumulates across
                        // turns, so stale cry text used to drop the first
                        // chunks of the next real sentence after a cry scene.
                        val translatedSoFar = burstTranslatedText.toString()
                        if (translatedSoFar.isNotEmpty() && UtteranceFilter.isMeaningless(translatedSoFar)) {
                            Log.d(TAG, "FIX30: dropped voice chunk, burst so far is noise ('$translatedSoFar')")
                        } else {
                            audioPlayerManager?.playAudioData(audioChunk)
                        }
                    }
                }

                webSocketManager?.connect(
                    apiKey = currentGeminiKey(),
                    sourceLang = "",
                    targetLang = targetLang,
                    voicePersona = voicePersona,
                    fixedDubVoice = activeDubVoice.get(), // FIX58
                    dubbingMode = dubbingMode,
                    targetDialect = targetDialect,
                    wholeSentence = wholeSentence,
                    spectralMusicFilter = spectralMusicFilter
                )

                // FIX19: in external-app mode the phone shows another app, so
                // the floating widget is the only place subtitles can appear.
                // Start it automatically when the overlay permission is
                // already granted; otherwise the user turns it on from the
                // widget card on the main screen.
                // FIX55: browser mode too. BrowserActivity has no subtitle
                // UI of its own, so the floating bubble is the subtitle
                // display there as well — but it only auto-started for
                // external-app mode, so in the browser the user saw no
                // subtitles unless they had enabled the widget by hand
                // first (FIX54 test had to start it over adb). Auto-start
                // in both modes when the permission is granted, and
                // remember whether THIS session started it so stopDubbing
                // removes it again; a manually started widget is left
                // alone. Re-starting a running widget is a safe no-op
                // (views attach once in its onCreate).
                if (android.provider.Settings.canDrawOverlays(applicationContext)) {
                    if (DubbingSessionRepository.isDubbingRunning.value) {
                        try {
                            if (!OverlayWidgetService.isWidgetActive.value) {
                                overlayAutoStartedBySession = true
                            }
                            applicationContext.startService(Intent(applicationContext, OverlayWidgetService::class.java))
                            Log.i(TAG, "FIX55: overlay widget auto-started (${if (externalAppMode) "external" else "browser"} mode, session-owned=$overlayAutoStartedBySession)")
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not auto-start overlay widget", e)
                        }
                    }
                } else {
                    Log.i(TAG, "FIX55: overlay permission not granted — bubble not auto-started")
                }

                // Dynamic observation for audio controls and settings
                settingsObservationJob?.cancel()
                settingsObservationJob = serviceScope.launch {
                    // 1. Reactive dubbing volume updates
                    launch {
                        kotlinx.coroutines.flow.combine(
                            DubbingSessionRepository.dubbingVolume,
                            DubbingSessionRepository.isDubbingMuted
                        ) { vol, muted -> Pair(vol, muted) }.collect { (vol, muted) ->
                            audioPlayerManager?.setDubbingAudio(vol, muted)
                        }
                    }

                    // 2. Reactive original media volume & ducking updates
                    // FIX29: in alarm mode the slider drives the filtered
                    // background loudness (STREAM_MUSIC stays 0).
                    // FIX41: also after a mid-session switch to the
                    // delayed-background mode.
                    launch {
                        kotlinx.coroutines.flow.combine(
                            DubbingSessionRepository.originalVolumeRatio,
                            DubbingSessionRepository.isOriginalMuted
                        ) { ratio, muted -> Pair(ratio, muted) }.collect { (ratio, muted) ->
                            if (alarmMode || delayedBackgroundActive.get()) {
                                backgroundAudioPlayer?.setVolume(ratio, muted)
                            } else {
                                audioPlayerManager?.setOriginalMediaAudio(ratio, muted)
                            }
                        }
                    }

                    // FIX37: in browser delayed-background mode, keep the
                    // background delay matched to the picture delay as the
                    // auto delay adapts.
                    // FIX41: the collector runs always now and checks the
                    // live flag, so a mid-session switch gets the delay
                    // updates too (the session-start flag alone would miss
                    // it — the collector was never launched then).
                    launch {
                        DubbingSessionRepository.selectedMediaDelayMs.collect { delayMs ->
                            if (delayedBackgroundActive.get()) {
                                backgroundAudioPlayer?.setDelayMs(delayMs.toLong())
                            }
                        }
                    }

                    // 3. Apply translated voice playback speed immediately when adjusted.
                    // FIX20: this only changes the BASE speed; the catch-up
                    // loop may raise the effective speed above it.
                    launch {
                        DubbingSessionRepository.dubbingPlaybackSpeed.collect { speed ->
                            basePlaybackSpeed = speed
                            applyEffectivePlaybackSpeed()
                        }
                    }

                    // 4. Real-time voice persona timbre shaping without dropping WebSocket
                    launch {
                        repository.voicePersonaFlow.collect { newVoice ->
                            audioPlayerManager?.setVoicePersona(newVoice)
                        }
                    }

                    // 5. Real-time dubbing mode switching without dropping WebSocket
                    launch {
                        repository.dubbingModeFlow.collect { newMode ->
                            activeDubbingMode = newMode
                        }
                    }

                    // 6. Reconnect WebSocket ONLY when target language or dialect genuinely changes
                    launch {
                        var activeLang = targetLang
                        var activeDialect = targetDialect
                        kotlinx.coroutines.flow.combine(
                            repository.targetLangFlow,
                            repository.targetDialectFlow
                        ) { lang, dialect -> Pair(lang, dialect) }.collect { (newLang, newDialect) ->
                            if (newLang != activeLang || newDialect != activeDialect) {
                                activeLang = newLang
                                activeDialect = newDialect
                                val currentVoice = repository.voicePersonaFlow.first()
                                // FIX51/FIX58: re-send the ACTIVE
                                // voice on this reconnect too (new
                                // session = new setup).
                                val currentDubVoice = activeDubVoice.get()
                                val currentMode = repository.dubbingModeFlow.first()
                                val currentWhole = repository.wholeSentenceFlow.first()
                                val currentSpectral = repository.spectralMusicFilterFlow.first()
                                // FIX36: keep the VAD gate state across the
                                // reconnect (same dubbing session).
                                webSocketManager?.disconnect(resetGate = false)
                                webSocketManager?.connect(
                                    apiKey = currentGeminiKey(),
                                    sourceLang = "",
                                    targetLang = newLang,
                                    voicePersona = currentVoice,
                                    fixedDubVoice = currentDubVoice,
                                    dubbingMode = currentMode,
                                    targetDialect = newDialect,
                                    wholeSentence = currentWhole,
                                    spectralMusicFilter = currentSpectral
                                )
                            }
                        }
                    }

                    // 7. FIX19: external-app mode switch. Dropping the voice hold
                    // live only matters before the first translated audio
                    // arrives; after that the hold is already spent.
                    launch {
                        repository.externalAppModeFlow.collect { enabled ->
                            activeExternalMode = enabled
                            if (enabled) audioPlayerManager?.setInitialVoiceDelayMs(0L)
                        }
                    }

                    // 8. FIX59: Mimvox preferences live — hub
                    // address, assignments, auto-fallback, and
                    // the voice mode itself (Settings switch).
                    // Mode changes go through applyVoiceMode,
                    // which is idempotent, so the picker writing
                    // the preference and also sending a manual
                    // request cannot double-apply.
                    launch {
                        repository.hubBaseUrlFlow.collect { url ->
                            if (url != hubBaseUrl.get()) {
                                hubBaseUrl.set(url)
                                Log.i(TAG, "FIX59 hub address changed live: $url")
                                if (voiceMode.get() == UserPreferencesRepository.VOICE_MODE_MIMVOX) {
                                    probeMimvox("hub-address-changed")
                                }
                            }
                        }
                    }
                    launch {
                        repository.mimvoxGenderEnabledFlow.collect { mimvoxGenderEnabled.set(it) }
                    }
                    launch {
                        repository.mimvoxFemaleVoice1Flow.collect { mimvoxFemaleVoice1.set(it) }
                    }
                    launch {
                        repository.mimvoxFemaleVoice2Flow.collect { mimvoxFemaleVoice2.set(it) }
                    }
                    launch {
                        repository.mimvoxMaleVoiceFlow.collect { mimvoxMaleVoice.set(it) }
                    }
                    launch {
                        repository.mimvoxFixedVoiceFlow.collect { mimvoxFixedVoice.set(it) }
                    }
                    launch {
                        repository.mimvoxAutoFallbackFlow.collect { mimvoxAutoFallback.set(it) }
                    }
                    launch {
                        repository.mimvoxMaxLagMinutesFlow.collect { minutes ->
                            if (minutes != mimvoxMaxLagMinutes.get()) {
                                mimvoxMaxLagMinutes.set(minutes)
                                mimvoxEngine?.updateMaxLagMinutes(minutes, "settings")
                            }
                        }
                    }
                    launch {
                        repository.voiceModeFlow.collect { mode ->
                            if (mode != voiceMode.get()) {
                                applyVoiceMode(mode, "settings")
                            }
                        }
                    }
                }

                // FIX20: auto catch-up — only in external-app mode. In browser
                // mode the video is delayed to match the voice, so speeding
                // the voice up would break the sync the delay provides. In
                // external mode the video runs at real time, so when
                // translated audio piles up in the player queue (the voice
                // is falling behind the picture) the player speeds up until
                // it catches up, then returns to the user's chosen speed.
                // Thresholds with a hysteresis band so the speed does not
                // flap: >4 s queued -> 1.35x, >2 s -> 1.20x, <0.8 s -> off.
                catchUpJob?.cancel()
                catchUpJob = serviceScope.launch {
                    while (isActive) {
                        delay(500)
                        val player = audioPlayerManager ?: continue
                        if (!activeExternalMode) {
                            if (catchUpSpeed != 0f) {
                                catchUpSpeed = 0f
                                DubbingSessionRepository.setCatchUpSpeed(0f)
                                applyEffectivePlaybackSpeed()
                            }
                            continue
                        }
                        val pendingMs = player.getPendingAudioMs()
                        val target = when {
                            pendingMs > 4000L -> 1.35f
                            pendingMs > 2000L -> 1.20f
                            pendingMs < 800L -> 0f
                            else -> catchUpSpeed // hysteresis band: hold current speed
                        }
                        if (target != catchUpSpeed) {
                            catchUpSpeed = target
                            DubbingSessionRepository.setCatchUpSpeed(target)
                            applyEffectivePlaybackSpeed()
                            val shown = if (target == 0f) "off" else "${target}x"
                            Log.i(TAG, "Auto catch-up: pending=${pendingMs}ms, speed=$shown")
                        }
                    }
                }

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
                    backgroundAudioPlayer?.setFilterEnabled(filterOriginalVoice)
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
                            feedSpeakerClassifier(pcmData) // FIX58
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
                if (!externalAppMode) BrowserAudioBridge.setListeners(
                    onPcm = { pcmData ->
                        feedSpeakerClassifier(pcmData) // FIX58
                        firstAudioSentAtMs.compareAndSet(0L, SystemClock.elapsedRealtime())
                        webSocketManager?.sendAudioData(pcmData)
                        val currentAmp = DubbingSessionRepository.audioAmplitude.value
                        DubbingSessionRepository.setAudioAmplitude(
                            AudioUtils.processPcmAmplitude(pcmData, currentAmp)
                        )
                    },
                    onStatus = { message -> Log.i(TAG, "Browser audio: $message") },
                    onModeChanged = { webAudioActive ->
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
                                if (!activeExternalMode &&
                                    dubbingMode != UserPreferencesRepository.MODE_SUBTITLE_ONLY &&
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
                                        feedSpeakerClassifier(pcmData) // FIX58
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
                                feedSpeakerClassifier(pcmData) // FIX58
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
                                if (externalAppMode && BrowserAudioBridge.isActive) return@startCaptureStereo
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
                            feedSpeakerClassifier(pcmData) // FIX58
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
        catchUpJob?.cancel()
        catchUpJob = null
        keyWatchdogJob?.cancel()
        keyWatchdogJob = null
        levelWatchdogJob?.cancel()
        levelWatchdogJob = null
        voiceSwitchJob?.cancel()
        voiceSwitchJob = null

        // FIX59: stop the Mimvox engine with the session — no
        // queued sentence may be read after the user stopped.
        mimvoxEngine?.stop("session-stop")
        mimvoxEngine = null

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
        val intent = Intent(this, com.alad.app.MainActivity::class.java).apply {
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
            .setContentTitle("ALAD Live Dubbing")
            .setContentText("Connected and dubbing...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopPendingIntent)
            .setOngoing(true)
            .build()
        }
}
