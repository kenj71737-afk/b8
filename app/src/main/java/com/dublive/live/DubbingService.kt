package com.dublive.live

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Foreground service that owns the whole dub pipeline.
 *
 * AUDIO PATHS (v1.0.11 — the film sound reaches the VAD three ways):
 *  - TAP_WEB (primary for web films/YouTube): the sound comes
 *    straight from the page — MediaElementSource -> DelayNode(D) ->
 *    speakers on USAGE_MEDIA, plus a ScriptProcessor tap that sends
 *    live 16 kHz mono PCM to the VAD. NO system capture runs, so the
 *    dub voice on MEDIA cannot be re-captured (no echo).
 *  - TAP_LOCAL (local files): the ExoPlayer tap processor copies the
 *    normalised 48 kHz stereo PCM into the service; the player itself
 *    is muted (player.volume = 0). No capture runs either.
 *  - CAPTURE (fallback when a page blocks the tap — CORS/DRM, e.g.
 *    NetShort): system audio stereo 48 kHz (AudioPlaybackCapture via
 *    MediaProjection, mic fallback mono 16 kHz) -> DelayedBackground-
 *    Player: the raw stereo replayed D seconds late on the
 *    voice-call stream while STREAM_MUSIC is muted (ALDA FIX37) —
 *    the original audio matches the delayed picture; the VAD/Live
 *    path gets a mono 16 kHz downmix.
 *  - MIC: the room microphone.
 *  All paths feed the same pipeline: VAD (speech >= 150 ms, 500 ms
 *  pre-roll) -> Gemini Live (speech-to-speech) with watchdog + key
 *  rotation -> Groq Whisper fallback when Live is unusable ->
 *  VoicePlayer: the dubbed voice HELD until (utterance start + D)
 *  (ALDA FIX32/FIX33 hold), or Vietnamese TTS with the same hold ->
 *  DubDelayTracker (continuous slice measurement + LatencyEma,
 *  clamp 3..max s).
 *
 * v1.0.9 — ALDA sync, all three pieces: the picture waits D (canvas),
 * the original audio waits D (delayed background player), the dub
 * voice waits until (utterance start + D) (voice hold). Before this
 * version only the picture waited, so the three never matched.
 * The direct audio is muted at the SYSTEM level (STREAM_MUSIC -> 0),
 * never via the video element volume — element volume kills the
 * capture itself (the v1.0.2 lesson), while the system stream volume
 * does not touch the AudioPlaybackCapture tap.
 *
 * LESSONS FROM THE OLD APP, built into this service:
 *  - A Gemini key can die SILENTLY after ~5 minutes (no error, just no
 *    output). Watchdog: if 60 s pass with no translated output after output
 *    had started, reconnect (max 5 times), and rotate to the other key
 *    every 5 minutes. Only translated output counts as "alive".
 *  - WebAudio tapping IS the primary path now (v1.0.11): the film
 *    sound comes straight from the page (MediaElementSource ->
 *    DelayNode -> speakers, ScriptProcessor tap -> Live), so the dub
 *    voice can play on USAGE_MEDIA without being re-captured. The
 *    system capture is only the fallback for pages that block the tap
 *    (CORS/DRM — NetShort). A tainted cross-origin video is skipped
 *    entirely (ALDA FIX42: never attach, or the graph would output
 *    silence forever).
 *  - The dub voice is played with USAGE_VOICE_COMMUNICATION so the
 *    USAGE_MEDIA capture never re-captures it (no echo loop).
 *
 * v1.0.1 crash fixes (target device: iQOO Z9 Turbo, OriginOS 6, Android 16):
 *  Android 16 enforces foreground-service / MediaProjection rules harder
 *  than Android 15, and OriginOS defaults the capture scope to "share a
 *  single app". v1.0.0 died right after the user granted screen capture
 *  (it had never requested RECORD_AUDIO, and startForegroundService() from
 *  the projection callback was unguarded). Every step below is now guarded:
 *  startForeground, getMediaProjection, AudioPlaybackCapture config,
 *  AudioRecord build/start — each in its own try/catch, and any failure
 *  falls back to MIC capture (or stops the service cleanly) instead of
 *  killing the app. The service also checks RECORD_AUDIO itself before
 *  capturing, and ACTION_START_MIC runs the whole pipeline on the mic
 *  with no MediaProjection token at all.
 */
class DubbingService : Service() {

    companion object {
        /** v1.0.45 — true while this service exists (set in
         * onCreate, cleared in onDestroy). MainActivity reads it
         * before sending a mid-session intent (e.g. a new manual
         * subtitle region): its own `dubbing` flag is lost when
         * the activity is recreated, and the receiver only clears
         * it on STOPPED, never sets it on RUNNING — so a pick
         * after a recreation silently did nothing live. The
         * service itself still ignores the intent unless a
         * session is capturing (onOcrManualRect guards on
         * capturing + ocrMode). Same process, so a static is
         * reliable. */
        @Volatile var isRunning = false
        const val ACTION_START = "com.dublive.live.START"
        const val ACTION_START_MIC = "com.dublive.live.START_MIC"
        const val ACTION_STOP = "com.dublive.live.STOP"
        /** v1.0.7 — manual delay nudge from the "Trễ −1s / +1s" buttons. */
        const val ACTION_ADJUST_DELAY = "com.dublive.live.ADJUST_DELAY"
        const val EXTRA_DELAY_DELTA_MS = "delay_delta_ms"
        /** v1.0.9 — enable/disable the video delay from the activity
         * (delay toggle button, site fullscreen enter/exit). When the
         * picture goes live, the delayed original audio and the voice
         * hold must go live too, or the sound would lag a live picture. */
        const val ACTION_SET_DELAY_ENABLED = "com.dublive.live.SET_DELAY_ENABLED"
        const val EXTRA_ENABLED = "enabled"
        /** v1.0.11 — start in WebAudio-tap mode (no projection token). */
        const val ACTION_START_TAP = "com.dublive.live.START_TAP"
        /** v1.0.11 — start in local-file tap mode (no projection token). */
        const val ACTION_START_LOCAL_TAP = "com.dublive.live.START_LOCAL_TAP"
        /** v1.0.11 — the WebAudio tap died (probe) or was blocked (CORS). */
        const val ACTION_TAP_FAILED = "com.dublive.live.TAP_FAILED"
        const val ACTION_TAP_BLOCKED = "com.dublive.live.TAP_BLOCKED"
        /** v1.0.11 — first non-silent PCM arrived through the tap. */
        const val ACTION_TAP_ALIVE = "com.dublive.live.TAP_ALIVE"
        /** v1.0.38 — "Chế độ phụ đề": subtitle cues / lists / video
         * clock from the WebView (SubtitleJs -> MainActivity bridge
         * -> here). Cues are the video's subtitle TEXT; the service
         * merges, translates (no Whisper, no Live) and speaks them. */
        const val ACTION_SUBTITLE_CUE = "com.dublive.live.SUBTITLE_CUE"
        const val ACTION_SUBTITLE_LIST = "com.dublive.live.SUBTITLE_LIST"
        const val ACTION_SUBTITLE_TIME = "com.dublive.live.SUBTITLE_TIME"
        const val EXTRA_SUB_TEXT = "sub_text"
        const val EXTRA_SUB_START = "sub_start_sec"
        const val EXTRA_SUB_END = "sub_end_sec"
        const val EXTRA_SUB_SOURCE = "sub_source"
        const val EXTRA_SUB_JSON = "sub_json"
        const val EXTRA_SUB_TIME_SEC = "sub_time_sec"
        const val EXTRA_SUB_PAUSED = "sub_paused"
        const val EXTRA_SUB_URL = "sub_url"
        const val EXTRA_SUB_HAS_TRACK = "sub_has_track"
        /** v1.0.11 — the local player started / paused (tap liveness). */
        const val ACTION_LOCAL_PLAYING = "com.dublive.live.LOCAL_PLAYING"
        const val EXTRA_PLAYING = "playing"
        /** v1.0.11 — give up on the projection fallback, use the mic. */
        const val ACTION_FALLBACK_MIC = "com.dublive.live.FALLBACK_MIC"
        /** v1.0.11 — apply the dub-volume slider to the current stream. */
        const val ACTION_APPLY_DUB_VOLUME = "com.dublive.live.APPLY_DUB_VOLUME"
        const val EXTRA_VOLUME_PCT = "volume_pct"
        /** v1.0.11 — which source the session dubs ("web" | "local"). */
        const val EXTRA_SOURCE = "source"
        const val SOURCE_WEB = "web"
        const val SOURCE_LOCAL = "local"
        /** v1.0.11 — this ACTION_START is a tap->capture fallback. */
        const val EXTRA_FALLBACK = "fallback"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        /** v1.0.39 — OCR mode: the WebView rect as fractions of the
         * screen (left, top, right, bottom, 0..1), so OcrCapture can
         * crop the subtitle band out of the screen frame. */
        const val EXTRA_OCR_RECT = "ocr_rect"
        /** v1.0.43 — the <video> element's rect (fractions of the
         * screen), reported by TapJs once it finds the main video:
         * replaces EXTRA_OCR_RECT as the OCR frame, because the
         * burned-in subtitle lives inside the video. */
        const val ACTION_VIDEO_RECT = "com.dublive.live.VIDEO_RECT"
        const val EXTRA_VIDEO_RECT = "video_rect"
        /** v1.0.44 — MainActivity sends the hand-picked subtitle
         * region (screen fractions, floatArrayExtra
         * [EXTRA_OCR_MANUAL_RECT]) mid-session; no extra (or an
         * invalid one) means "clear the manual region, back to the
         * automatic band + lock". */
        const val ACTION_OCR_MANUAL_RECT = "com.dublive.live.OCR_MANUAL_RECT"
        const val EXTRA_OCR_MANUAL_RECT = "ocr_manual_rect"
        /** v1.0.51 — auto-detect the subtitle region ("🔍 Tự tìm phụ đề"):
         * MainActivity sends ACTION_OCR_AUTO_DETECT (with
         * EXTRA_OCR_MANUAL_FS = whether the tap happened in app
         * fullscreen, so the saved region is tagged with the mode it
         * was found in — same as a hand-pick); the service runs
         * OcrCapture.detectSubtitleRegion on the current frame and
         * answers with a TYPE_OCR_REGION_FOUND broadcast (message +
         * rect when found; message only when not found — the old
         * region is then left untouched). */
        const val EXTRA_OCR_MANUAL_FS = "ocr_manual_fs"
        const val ACTION_OCR_AUTO_DETECT = "com.dublive.live.OCR_AUTO_DETECT"
        const val TYPE_OCR_REGION_FOUND = "ocr_region_found"
        /** v1.0.49 — apply a mid-session mode change: Settings saved
         * a different OCR checkbox while a session runs. The service
         * restarts the session in place with the new mode (no extra);
         * the video keeps playing, the user never stops/starts. */
        const val ACTION_APPLY_MODE = "com.dublive.live.APPLY_MODE"
        /** v1.0.49 — re-arm the page-side WebAudio tap after an
         * in-place session restart (the activity only resumes it on
         * RUNNING when pendingTapStart is set, which a service-side
         * restart never sets). Broadcast type, no extras. */
        const val TYPE_TAP_RESUME = "tap_resume"
        const val ACTION_DUB_EVENT = "com.dublive.live.DUB_EVENT"
        const val EXTRA_TYPE = "type"
        const val EXTRA_TEXT = "text"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_STATE = "state"
        const val EXTRA_MESSAGE = "message"
        const val TYPE_SUBTITLE = "subtitle"
        const val TYPE_HUD = "hud"
        const val TYPE_STATE = "state"
        const val TYPE_ERROR = "error"
        const val TYPE_FALLBACK = "fallback"
        const val TYPE_DUCK = "duck"
        /** Persistent status line for the main screen (never Toast-only). */
        const val TYPE_STATUS = "status"
        /** Live input level, 0..1000, sent every 500 ms while capturing. */
        const val TYPE_LEVEL = "level"
        const val EXTRA_LEVEL = "level"
        /** Raw RMS of the last audio frame (Double), sent with TYPE_LEVEL. */
        const val EXTRA_RMS = "rms"
        /** Full Live error history (last 8), as one multi-line text. */
        const val TYPE_LIVE_ERRORS = "live_errors"
        /**
         * v1.0.10 — delay diagnostics line (one line, refreshed every
         * second): current D, last sample + age, samples/60 s, queued
         * slices, voice hold, VAD state. Shown under the HUD delay
         * number and in the "Xem lỗi Live" dialog.
         */
        const val TYPE_DIAG = "diag"
        /**
         * v1.0.17 — frame check (report-only): the service asks the
         * activity for the main video's currentTime at a marker wall
         * or a burst play wall (TYPE_VIDEO_TIME_REQUEST, broadcast),
         * and the activity answers with ACTION_VIDEO_TIME (an
         * intent, not a DUB_EVENT broadcast). EXTRA_EVENT_WALL_MS
         * is the wall time of the marker / burst play the video
         * time belongs to; the service corrects the JS round trip
         * back to that wall before handing it to the tracker.
         */
        const val TYPE_VIDEO_TIME_REQUEST = "video_time_request"
        const val ACTION_VIDEO_TIME = "com.dublive.live.VIDEO_TIME"
        const val EXTRA_VIDEO_TIME_SEC = "video_time_sec"
        const val EXTRA_VIDEO_PAUSED = "video_paused"
        const val EXTRA_VIDEO_PURPOSE = "video_purpose"
        const val EXTRA_VIDEO_SEQ = "video_seq"
        const val EXTRA_EVENT_WALL_MS = "event_wall_ms"
        /**
         * v1.0.11 — audio route broadcast: which stream the dub voice
         * (and the delayed original audio) is currently on.
         * EXTRA_AUDIO_MODE is "media" | "call" | "mic"; EXTRA_MESSAGE
         * carries the Vietnamese label for the status line
         * ("Âm thanh: phương tiện" / "Âm thanh: cuộc gọi (trang
         * chặn lấy tiếng)" / "Âm thanh: micro"). The activities show
         * it next to the status so the user always knows which path
         * is in use.
         */
        const val TYPE_AUDIO_ROUTE = "audio_route"
        const val EXTRA_AUDIO_MODE = "audio_mode"
        const val AUDIO_MODE_MEDIA = "media"
        const val AUDIO_MODE_CALL = "call"
        const val AUDIO_MODE_MIC = "mic"
        /**
         * v1.0.11 — the WebAudio tap died (CORS/DRM probe or blocked
         * video) or the local tap produced no PCM while playing: the
         * foreground activity must launch the screen-capture dialog so
         * the service can fall back to system capture. EXTRA_MESSAGE
         * carries the reason.
         */
        const val TYPE_NEED_PROJECTION = "need_projection"
        const val STATE_RUNNING = "running"
        const val STATE_STOPPED = "stopped"

        private const val TAG = "DubLive-Service"
        private const val CHANNEL_ID = "dublive"
        private const val NOTIF_ID = 1
        private const val SAMPLE_RATE = 16000
        /** v1.0.9 — system capture runs at stereo 48 kHz so the
         * delayed original audio keeps full quality; the VAD/Live
         * path gets a mono 16 kHz downmix of the same stream. */
        private const val STEREO_RATE = 48000
        private const val KEY_ROTATE_MS = 5 * 60 * 1000L
        private const val SILENCE_LIMIT_MS = 60_000L
        /** No translated output at all this long after (re)connect -> retry.
         * v1.0.34 — 15 s (was 25 s, fix #5): a healthy first combo
         * answers in 3–8 s (cold start), so 15 s still leaves margin
         * while the user waits 10 s less per silent combo before the
         * next combination is tried (the watchdog ticks every 10 s,
         * so the first advance lands at ~20 s instead of ~30 s). */
        private const val NO_OUTPUT_LIMIT_MS = 15_000L
        /**
         * v1.0.4: total reconnect budget = 6 (model, key) combinations x 2
         * attempts each. The decision to advance is driven by the
         * PER-COMBINATION failure counts (comboFailures), never by this
         * shared counter alone — v1.0.3 burned all 6 combos in seconds
         * because one stale-socket race fed every failure into the same
         * counter. This is only a safety cap against looping forever.
         */
        // v1.0.56 — ALAD MAX_AUTO_RECONNECTS = 5 (was 12 = 6 combos x 2;
        // now one model x 2 keys, failover is bounded like ALAD).
        private const val MAX_RECONNECTS = 5
        // v1.0.56 — ALAD FIX56 input-transcription stall watchdog.
        private const val IN_STALL_TIMEOUT_MS = 40_000L
        private const val IN_STALL_SPEECH_RECENT_MS = 15_000L
        private const val IN_STALL_MIN_SESSION_AGE_MS = 45_000L
        private const val IN_STALL_COOLDOWN_MS = 45_000L
        // v1.0.56 — ALAD voice-chunk peak: below this a chunk is
        // digital-silence padding, not voice (FIX56).
        private const val VOICE_CHUNK_PEAK = 16
        /** Pre-connect audio buffer cap: ~6 s of 16 kHz 16-bit mono
         * (ALDA FIX36: the send queue holds ~6 s, no more). */
        private const val PRECONNECT_MAX_BYTES = 192_000
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    /** v1.0.41 — WHY the last MediaProjection setup failed (for the
     * OCR status line, so a screenshot shows the failing step
     * instead of a generic "không lấy được hình"). Null = no
     * failure recorded (setup worked, or none was attempted). */
    private var lastProjectionError: String? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    @Volatile private var capturing = false
    @Volatile private var stopped = false
    private var micOnly = false
    private var captureThread: Thread? = null

    private var liveClient: GeminiLiveClient? = null
    private var groq: GroqFallback? = null
    private var voicePlayer: VoicePlayer? = null
    private var tracker: DubDelayTracker? = null
    private var vad: VadDetector? = null
    /**
     * v1.0.9 — delayed original audio (ALDA FIX37): the captured
     * system audio replayed D seconds late on the voice-call stream
     * (v1.0.10: was the alarm stream, removed at the user's request)
     * while STREAM_MUSIC is muted. Only active when the system capture is
     * stereo 48 kHz; mic mode and the mono-capture fallback keep the
     * old direct-audio behaviour.
     */
    private var backgroundPlayer: DelayedBackgroundPlayer? = null
    @Volatile private var delayedBackgroundActive = false
    /**
     * v1.0.11 — which audio path this session uses. TAP_WEB: the film
     * sound comes from the page's WebAudio tap (no capture at all);
     * TAP_LOCAL: it comes from the ExoPlayer tap processor (no
     * capture); CAPTURE: system capture (the v1.0.10 path); MIC: the
     * microphone. The dub voice + delayed original play on MEDIA in
     * the tap modes and on the call stream in CAPTURE/MIC.
     */
    private enum class AudioMode { TAP_WEB, TAP_LOCAL, CAPTURE, MIC }
    @Volatile private var audioMode = AudioMode.CAPTURE
    /** "web" | "local" — which source the session dubs. */
    @Volatile private var source = SOURCE_WEB
    /** v1.0.49 — last startDub arguments, for an in-place restart
     * when the user changes the OCR mode mid-session (Settings
     * save -> ACTION_APPLY_MODE -> restartForModeChange). The
     * result intent is the MediaProjection token the session
     * started with (null for a plain tap start). */
    private var lastResultCode = 0
    private var lastResultData: Intent? = null
    private var lastMicOnly = false
    private var lastSource = SOURCE_WEB
    private var lastTapMode = false
    private var lastOcrRectF: FloatArray? = null
    /** v1.0.11 — the tap died and the fallback is in progress. */
    @Volatile private var tapDead = false
    /** v1.0.11 — the 90 s mic-fallback timer is armed. */
    @Volatile private var fallbackMicArmed = false
    /** v1.0.11 — tap feeder thread (drains TapAudioQueue into VAD). */
    private var tapFeederThread: Thread? = null
    @Volatile private var tapFeederRunning = false
    /** v1.0.11 — last tap PCM chunk arrival (liveness watchdog). */
    @Volatile private var lastTapChunkAtMs = 0L
    /** v1.0.11 — the local player is currently playing (activity). */
    @Volatile private var localPlaying = false
    /** v1.0.9 — false while the user turned the video delay off
     * (delay toggle / site fullscreen): the picture is live, so the
     * background delay and the voice hold must both be 0. */
    @Volatile private var delayEnabled = true
    /** v1.0.34 — the voice hold after D (fix #1) applies ONLY where
     * DubLive delays the picture itself (TAP_WEB / TAP_LOCAL). In
     * CAPTURE / MIC the picture lives in another app and nothing is
     * delayed there, so the voice plays the moment it arrives, like
     * ALDA's external-app mode (setInitialVoiceDelayMs(0L)).
     * Holding after D there added ~0.8 s when healthy and 2–5 s when
     * D was seed-poisoned (audit cause #3). Used by the Live audio
     * hold and both TTS waits (Live text-only + Groq/accurate). */
    private fun holdApplies(): Boolean =
        delayEnabled && audioMode != AudioMode.CAPTURE && audioMode != AudioMode.MIC
    /** System volume saved when the delayed mode mutes STREAM_MUSIC
     * (restored on stop). -1 = not saved. */
    private var initialMusicVolume = -1
    /** True while the capture thread is reading stereo 48 kHz. */
    @Volatile private var captureIsStereo48k = false
    /**
     * v1.0.9 — source-utterance start (VAD onSpeechStart) for the
     * latency sample: sample = dub burst start − utterance start.
     * [lastUtteranceStartMs] is never cleared (the TTS hold target
     * needs it after onSpeechEnd); [currentUtteranceStartMs] is
     * cleared at onSpeechEnd so a burst arriving after the utterance
     * ended cannot sample against a stale start.
     * v1.0.29 — [lastUtteranceEndMs]: the matching utterance END
     * wall (set at onSpeechEnd, same moment as noteTxSource's
     * end), so a TTS read can report its END lateness
     * (cuối-burst) against (utterance end + D).
     */
    @Volatile private var currentUtteranceStartMs = 0L
    @Volatile private var lastUtteranceStartMs = 0L
    @Volatile private var lastUtteranceEndMs = 0L
    /** When the first source audio of the session was sent to Live
     * (ALDA FIX32 first-audio seed). 0 = none yet. */
    @Volatile private var firstAudioSentAtMs = 0L
    /** v1.0.17 — last burst seq noted to the VoicePlayer (the
     * player measures that burst's real play start). */
    private var lastNotedBurstSeq = 0L
    /** v1.0.21 (21b) — true once any output-transcription fragment
     * has ever arrived. While false, the model-turn text groups
     * are used as the tx-out signal instead (the fallback when
     * the server never sends output transcription). */
    @Volatile private var txOutSeen = false

    private var keyIndex = 0
    private var modelIndex = 0
    private var rotateAtMs = 0L
    // v1.0.56 — ALAD lag measurement + rotation discipline state.
    private val aladEma = AladLatencyEma()
    private val aladBurstDetector = AudioBurstDetector(500L)
    private val rotationPolicy = RotationPolicy()
    @Volatile private var aladSeeded = false
    @Volatile private var aladFirstVoiceSeen = false
    @Volatile private var liveConnectAtMs = 0L
    @Volatile private var lastInTxAtMs = 0L
    @Volatile private var lastStallReconnectAtMs = 0L
    @Volatile private var inStallAttempts = 0
    @Volatile private var aladAutoDelaySamples = 0
    private var lastOutputAtMs = 0L
    /** v1.0.27 — last TEXT-translation outcome, for the "Dịch: …"
     * diag line. User's 18:23 photo: VAD hears speech (23 s/60 s)
     * but tx ok 0 and the Live-errors dialog is empty — nothing
     * told the user whether translation failed or reading failed.
     * Groq errors were only a transient Toast + a status line
     * that the next utterance's "Đang dịch bằng Groq…" overwrote,
     * and they never reach liveErrorHistory (Live errors only).
     * These fields make the last outcome STICKY in diagnostics
     * (refreshed every second): last translated sentence + when,
     * when it was last read aloud, and the last translation error
     * + how many times it happened. Cleared on the next success. */
    @Volatile private var lastTranslatedText: String? = null
    @Volatile private var lastTranslatedAtMs: Long = 0L
    @Volatile private var lastReadAtMs: Long = 0L
    @Volatile private var lastTranslateError: String? = null
    @Volatile private var lastTranslateErrorAtMs: Long = 0L
    @Volatile private var translateErrorCount: Int = 0
    /**
     * v1.0.35 — fix #2: which engine produced the last text
     * translation ("Gemini" / "Groq"), and the STICKY note kept when
     * Gemini failed and Groq rescued the sentence (fix #5: the note
     * carries the HTTP codes, e.g. "Gemini lỗi (lite 429 key 1,
     * flash 429 key 1), đã dùng Groq"). A fresh Gemini success
     * clears the note; a Groq rescue must NOT (the 05/12 complaint:
     * the success wiped the trace and the status kept claiming
     * Gemini, so the user could never tell Groq had translated).
     */
    @Volatile private var lastTranslateEngine: String? = null
    @Volatile private var lastGeminiFallbackNote: String? = null
    @Volatile private var lastGeminiFallbackAtMs: Long = 0L
    /**
     * v1.0.35 — fix #3b (user 10:50): PER-SEGMENT dubbing, in order.
     * Every VAD turn submitted for translation is one SEGMENT with
     * a monotonically increasing sequence number (assigned at submit
     * time, i.e. in turn order — a natural end or a 25 s cap cut).
     * Translations finish OUT of order: a 25 s cap-cut segment takes
     * ~5–10 s through Whisper + Gemini (both keys, then Groq) while
     * the next short segment takes ~1–2 s, and the old code spoke
     * each translation the moment it landed — so in capture mode
     * (waitMs = 0) the later segment was read BEFORE the earlier one
     * whenever the earlier one was slow, and in WebView mode the
     * per-segment postDelayed(waitMs) could do the same. The queue
     * below holds translated segments and speaks them strictly in
     * segment order: a segment speaks only when every earlier
     * segment has been spoken or has failed. A failed segment is
     * SKIPPED (never blocks the queue); segments are never merged —
     * one segment = one translate call = one speakText call, each
     * spoken as soon as its turn comes, never held for a later
     * segment. The hold (WebView: voice at utterance start + D;
     * capture: on arrival, holdApplies) is computed at SPEAK time,
     * not at translation-arrival time, so a segment that waited for
     * a slow predecessor does not wait twice. [speakQueueGen] is
     * bumped on every fresh session so a stale translation from a
     * previous session can neither speak nor block the new one.
     */
    private val speakQueueLock = Any()
    private var nextSegmentSeq = 0L
    private var nextSpeakSeq = 0L
    private var speakQueueGen = 0L
    private val speakQueue = ArrayDeque<QueuedSegment>()
    private val skippedSegments = mutableSetOf<Long>()

    private data class QueuedSegment(
        val seq: Long,
        val gen: Long,
        val text: String,
        val uttStart: Long,
        val uttEnd: Long,
        val arrivalLatencyMs: Long,
        /** v1.0.52 — Hub PC voice (raw 24 kHz mono PCM from the
         * PC's Edge TTS), or null: no hub audio (device TTS reads
         * the text instead, or the segment came from another
         * pipeline). */
        val hubPcm24k: ByteArray? = null
    )
    private var startedAtMs = 0L
    private var lastLiveAttemptAtMs = 0L
    /** v1.0.31 — confirm-before-reconnect (stutter cause #5):
     * [lastSpeechSentAtMs] is the last time a speech frame was
     * handed to the Live socket (onSpeechChunk, or the
     * pre-connect buffer flushed onto the new socket). The
     * watchdog only tears a session down on
     * speech-sent-with-no-answer — or a socket that is actually
     * disconnected. Silence alone, with nothing sent, is a
     * quiet scene (music / no dialogue), not a dead socket.
     * [belowEndSentFrames] counts frames sent to Live below the
     * VAD END threshold (cause #3: the send is now continuous
     * inside a turn). [lastSilenceAliveLogAtMs] throttles the
     * "still alive, waiting" log. */
    private var lastSpeechSentAtMs = 0L
    private var lastSilenceAliveLogAtMs = 0L
    private var belowEndSentFrames = 0
    private var reconnects = 0
    private var useGroqOnly = false
    /** v1.0.33 — "Chế độ dịch chuẩn" (Settings, default OFF): the
     * session runs on the same text pipeline as forced Groq
     * (useGroqOnly=true, no Live socket), but Gemini translates
     * FIRST (GroqFallback geminiFirst=true) and Groq chat is only
     * the fallback. Wins over force Groq when both are on. Read
     * once at session start, like forceGroq. */
    private var accurateMode = false
    /** v1.0.52 — "Hub PC (máy tính dịch)" state. Read once at
     * session start, like accurateMode. The phone only captures
     * audio (MediaProjection, like accurate mode — no WebView
     * needed, works with another app open) and sends each
     * finished VAD turn to the home PC (Whisper -> translate ->
     * Edge TTS on the PC); the PC returns the Vietnamese text +
     * the spoken voice. Hub PC wins over OCR / subtitle /
     * accurate / force-Groq (the arming below enforces it, and
     * the Settings UI too). useGroqOnly=true in a Hub PC session
     * (no Live socket) — the GroqFallback object is reused only
     * as the HTTP client holder (transcribeViaHubPc), no Groq
     * key is needed. */
    private var hubPcMode = false
    /** v1.0.52 — max bytes per Hub PC segment: ~12 s of 16 kHz
     * mono PCM (12*16000*2). A longer monologue is force-cut in
     * onSpeechChunk so the hub never waits for a 25 s turn. */
    private val hubPcMaxBytes = 12 * 16000 * 2
    /** v1.0.38 — "Chế độ phụ đề" state. subtitleMode is armed at
     * session start (WebView tap + Prefs on); subtitleActive means
     * cues are flowing (the audio path is gated — see onSpeechEnd);
     * subtitleFallback means we fell back to the audio path (no
     * cues for a while) and switch back as soon as a cue arrives.
     * subtitleSource is the cue source for the status/diag line
     * ("track" / "YouTube" / "Bilibili"). subtitlePageSource is
     * the page type from the video clock ("" / "YouTube" /
     * "Bilibili") — a fetchable page gets the full 30 s no-cue
     * grace, a page with neither a track nor a fetchable source
     * gets a fast 10 s fallback. The fetched cue list
     * (YouTube/Bilibili) is scheduled by the video clock
     * (subtitleVideoTimeSec) and pre-translated a few cues ahead,
     * so the voice is ready when the subtitle appears. */
    private var subtitleMode = false
    @Volatile private var subtitleActive = false
    @Volatile private var subtitleFallback = false
    private var subtitleSource = ""
    private var subtitlePageSource = ""
    private var subtitleHasTrack = false
    @Volatile private var subtitleEverCued = false
    @Volatile private var lastSubtitleCueAtMs = 0L
    @Volatile private var subtitleCueCount = 0
    @Volatile private var subtitleTranslatedCount = 0
    private var subtitleVideoTimeSec = -1.0
    private var subtitleVideoPaused = false
    /** Wall time of the last video-clock report (onSubtitleTime):
     * converts a cue's video startTime into the wall time it
     * appeared, so the segment hold (uttStart + D) lands on the
     * delayed picture. */
    private var lastSubtitleTimeWallMs = 0L
    private val subtitleFetchedCues = ArrayList<SubtitleCue>()
    private var subtitleFetchedIdx = 0
    private var subtitleFetchedSource = ""
    private val subtitlePreTranslated = HashMap<Int, String>()
    private val subtitlePending = ArrayList<SubtitleCue>()
    private var subtitleFlushRunnable: Runnable? = null
    private data class SubtitleCue(val text: String, val startSec: Double, val endSec: Double, val source: String, val arrivalWallMs: Long = 0L)

    /** v1.0.38 — no-cue watchdog (every 5 s): if subtitle mode
     * is on and cues have stopped, fall back to the audio path
     * so dubbing keeps working (e.g. Hồng Quả, whose subtitles
     * are burned into the picture). Switches back automatically
     * when a cue arrives (see onSubtitleCue). */
    private val subtitleWatchdog = object : Runnable {
        override fun run() {
            if (!capturing || !subtitleMode) return
            if (subtitleActive && !subtitleFallback) {
                val now = System.currentTimeMillis()
                val sinceCue = now - lastSubtitleCueAtMs
                // Fast fallback (10 s) when the page has no track
                // and no fetchable source and never had a cue;
                // otherwise the full 30 s (a quiet scene in a
                // subtitled video must not trigger a fallback).
                val threshold = if (!subtitleEverCued && !subtitleHasTrack &&
                    subtitlePageSource != "YouTube" && subtitlePageSource != "Bilibili"
                ) 10_000L else 30_000L
                if (sinceCue > threshold) {
                    subtitleActive = false
                    subtitleFallback = true
                    setStatus("Không tìm thấy phụ đề — đang nghe tiếng")
                    Log.i(TAG, "subtitle: no cues for ${sinceCue / 1000}s (threshold ${threshold / 1000}s), falling back to audio mode")
                }
            }
            mainHandler.postDelayed(this, 5_000L)
        }
    }
    /** v1.0.39 — "Chế độ đọc chữ từ hình (OCR)" state. ocrMode is
     * armed at session start (WebView tap + Prefs on, and a
     * screen-capture token for the frame feed); ocrActive means
     * the OCR frame feed is running (the audio path is gated —
     * see onSpeechEnd). OCR wins over subtitle mode (a hardsub
     * video has no track cues, so subtitle mode would fall back
     * to audio while OCR reads the burned-in text). ocrCapture
     * owns the VirtualDisplay + ImageReader + ML Kit recognizer;
     * it must be closed BEFORE mediaProjection.stop() (see
     * stopDub). ocrWebRectF is the OCR frame (fractions of
     * the screen) for the subtitle-band crop: the WebView rect
     * at session start, replaced by the <video> element's rect
     * once TapJs reports it (v1.0.43).
     * v1.0.40 — OCR is EXCLUSIVE: there is NO fallback to the
     * audio path any more (the old ocrFallback flag is gone).
     * When OCR is on, OCR is the ONLY translation source — the
     * audio turns are always dropped (onSpeechEnd gates on
     * ocrMode alone), Live never connects, and the status never
     * shows a Groq/Live/audio line. If no text is read, the
     * session just waits ("OCR: đang chờ chữ…") and translates
     * nothing. */
    private var ocrMode = false
    @Volatile private var ocrActive = false
    @Volatile private var ocrEverSeen = false
    @Volatile private var lastOcrTextAtMs = 0L
    @Volatile private var ocrTextCount = 0
    @Volatile private var ocrTranslatedCount = 0
    @Volatile private var lastOcrText: String? = null
    /** v1.0.39 — last OCR line actually submitted for translation
     * (near-duplicate guard in onOcrText: OCR noise must not make
     * the same line speak twice). */
    @Volatile private var lastOcrSubmittedText: String? = null
    /** v1.0.46 — OCR diagnosis (what the recognizer actually reads,
     * shown on the status line so a screenshot says WHERE the
     * pipeline breaks instead of just "no subtitles"). The last
     * poll's raw/emitted line counts (from OcrCapture's per-poll
     * report), plus 60 s rolling windows of raw lines seen and
     * sentences translated. All touched only on the service main
     * thread (onOcrPollResult hops there from the OCR thread). */
    private var ocrDiagLastRaw = 0
    private var ocrDiagLastEmitted = 0
    private var ocrDiagLastPollAtMs = 0L
    private val ocrDiagSeen60 = ArrayDeque<Long>()
    private val ocrDiagTranslated60 = ArrayDeque<Long>()
    private var ocrCapture: OcrCapture? = null
    private var ocrWebRectF: FloatArray? = null
    /** v1.0.44 — the HAND-PICKED subtitle region (screen fractions)
     * for THIS session, or null for the automatic band + adaptive
     * lock. Read from Prefs at session start (when the user has a
     * saved region and manual use is on); the activity can replace
     * or clear it mid-session via [ACTION_OCR_MANUAL_RECT]. */
    private var ocrManualRectF: FloatArray? = null
    /** v1.0.41 — the OCR frame feed is up but no frame has arrived
     * for a while (VirtualDisplay alive, ImageReader empty): the
     * stall reason is shown on the status line instead of the
     * generic waiting line, until the first frame arrives (then
     * onFirstFrame clears it). Never stops the feed — frames may
     * still come (video was paused, display was off). */
    @Volatile private var ocrStalled = false
    @Volatile private var ocrStallMsg: String? = null
    /** v1.0.39 — no-OCR-text watchdog (every 5 s).
     * v1.0.40 — OCR is EXCLUSIVE, so there is NO fallback to the
     * audio path any more: when the scene has no subtitle for a
     * while, the status just goes back to "OCR: đang chờ chữ…"
     * and the session keeps waiting for the next OCR line
     * (translating nothing). The audio gate (onSpeechEnd) stays
     * closed the whole session (it gates on ocrMode alone). */
    private val ocrWatchdog = object : Runnable {
        override fun run() {
            if (!capturing || !ocrMode) return
            if (ocrActive) {
                // v1.0.41 — while the feed is stalled (no frame at
                // all), keep the stall reason visible instead of
                // overwriting it with the generic waiting line; the
                // first frame clears the stall (onFirstFrame).
                if (ocrStalled) {
                    ocrStallMsg?.let { setStatus(it) }
                } else {
                    val sinceText = System.currentTimeMillis() - lastOcrTextAtMs
                    if (sinceText > 10_000L) {
                        // v1.0.46 — the generic "waiting" line hides
                        // WHERE the pipeline breaks: a screenshot
                        // cannot tell "reads nothing" (empty crop /
                        // dead recognizer) from "reads but filters
                        // everything" from "reads but translation
                        // fails". The diagnostic status names the
                        // last poll's raw/emitted counts + the crop
                        // region + the 60 s seen/translated counts,
                        // so the next screenshot answers it.
                        setStatus(ocrDiagStatusText())
                        Log.i(TAG, "ocr: no text for ${sinceText / 1000}s, still waiting (no audio fallback)")
                    }
                }
            }
            mainHandler.postDelayed(this, 5_000L)
        }
    }
    /** v1.0.33 — status label for the text pipeline: "Dịch chuẩn"
     * in accurate mode, "Groq" otherwise (forced Groq / Live
     * fallback). Keeps the status/error lines honest about which
     * translator is actually running. */
    private fun textPipelineLabel(): String = if (accurateMode) "Dịch chuẩn" else "Groq"

    /**
     * v1.0.35 — fix #3b: assign the next segment number at submit
     * time (turn order). Call ONLY when a translation is actually
     * submitted — the empty/blip/no-client early returns in
     * onSpeechEnd must NOT consume a number, or the queue would
     * wait forever for a segment that never arrives.
     */
    private fun takeSegmentSeq(): Pair<Long, Long> = synchronized(speakQueueLock) {
        val seq = nextSegmentSeq
        nextSegmentSeq++
        seq to speakQueueGen
    }

    /** v1.0.35 — fix #3b: a translated segment arrived — queue it
     * and speak everything whose turn has come, in order. A stale
     * segment from a previous session (other generation) is dropped
     * instead of speaking or blocking the new session. */
    private fun enqueueSegment(segment: QueuedSegment) {
        synchronized(speakQueueLock) {
            if (segment.gen != speakQueueGen) {
                Log.i(TAG, "segment #${segment.seq} dropped: stale session")
                return
            }
            speakQueue.addLast(segment)
            drainSpeakQueueLocked()
        }
    }

    /** v1.0.35 — fix #3b: a segment will never translate (onError
     * or the submit itself threw) — skip it so later segments are
     * not blocked behind it, then speak what is ready. */
    private fun skipSegment(seq: Long, gen: Long) {
        synchronized(speakQueueLock) {
            if (gen != speakQueueGen) return
            skippedSegments.add(seq)
            drainSpeakQueueLocked()
        }
    }

    /** Must be called holding [speakQueueLock]. Speaks queued
     * segments strictly in sequence order; stops at the first
     * segment whose predecessor has neither arrived nor failed. */
    private fun drainSpeakQueueLocked() {
        while (true) {
            if (skippedSegments.remove(nextSpeakSeq)) {
                nextSpeakSeq++
                continue
            }
            val idx = speakQueue.indexOfFirst { it.seq == nextSpeakSeq }
            if (idx < 0) return
            val seg = speakQueue.removeAt(idx)
            nextSpeakSeq++
            if (!capturing) {
                // Session stopped while this segment waited: drop
                // it (a fresh session starts with a cleared queue).
                Log.i(TAG, "segment #${seg.seq} dropped: session stopped")
                continue
            }
            speakSegmentNow(seg)
        }
    }

    /** v1.0.35 — fix #3b: speak ONE segment (subtitle + voice),
     * with the hold computed NOW (at speak time). In WebView the
     * voice still waits until (utterance start + D) so it lands on
     * the picture; in capture/MIC it plays at once (holdApplies,
     * v1.0.34 fix #1). Called only from the drain, so segments
     * always go out in segment order. One segment = one speakText
     * call: segments are never concatenated into one long read. */
    private fun speakSegmentNow(seg: QueuedSegment) {
        // v1.0.53 — the whole speak path must never kill the app
        // or the calling thread: it runs on the drain (fed by
        // OkHttp callbacks in Hub PC mode) and the voice Runnable
        // runs on the main thread. An Error (OOM, …) in either
        // used to escape as an uncaught exception — the main
        // thread dies (the app closes by itself) or the OkHttp
        // dispatcher thread dies (later Hub PC turns silently
        // never arrive). Catch Throwable, log it loudly, drop
        // this segment: the session survives to the next sentence.
        try {
            val targetMs = seg.uttStart + (tracker?.currentDelayMs ?: 0L)
            val nowMs = System.currentTimeMillis()
            val waitMs = if (holdApplies()) {
                (targetMs - nowMs).coerceAtLeast(0L)
            } else {
                0L
            }
            val lagMs = (nowMs - targetMs).coerceAtLeast(0L)
            showSubtitle(seg.text, waitMs)
            val run = Runnable {
                try {
                    if (seg.hubPcm24k != null) {
                        // v1.0.52 — Hub PC: the PC already read the
                        // sentence (Edge TTS, 24 kHz PCM). Play it
                        // directly instead of the device TTS. The
                        // holdQueue's currentHoldMs is 0 in a Hub PC
                        // session (setVoiceHoldMs(0) at start), so
                        // playAudio sounds at once here — after this
                        // Runnable's own postDelayed(waitMs) hold in
                        // tap mode, never twice. Feed the tracker the
                        // same arrival sample the TTS path feeds
                        // (noteTtsReadStart) so D adapts to the hub
                        // latency (~10 s); the Done sample uses the
                        // PCM's own duration as the estimated read end
                        // (it only feeds the end-lateness diagnostics).
                        val playWall = System.currentTimeMillis()
                        try { tracker?.noteTtsReadStart(seg.uttStart, seg.arrivalLatencyMs, playWall) } catch (e: Exception) {
                            Log.w(TAG, "tracker hub read start failed", e)
                        }
                        val durMs = (seg.hubPcm24k.size / 48L).coerceAtLeast(0L)
                        try { tracker?.noteTtsReadDone(seg.uttStart, seg.uttEnd, playWall + durMs) } catch (e: Exception) {
                            Log.w(TAG, "tracker hub read done failed", e)
                        }
                        voicePlayer?.playAudio(seg.hubPcm24k)
                        lastReadAtMs = System.currentTimeMillis()
                    } else {
                        voicePlayer?.speakText(
                            seg.text, lagMs, seg.uttStart, seg.uttEnd, seg.arrivalLatencyMs
                        )
                        lastReadAtMs = System.currentTimeMillis()
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "speakSegmentNow: voice failed for segment #${seg.seq}", t)
                }
            }
            if (waitMs > 0L) mainHandler.postDelayed(run, waitMs)
            else mainHandler.post(run)
        } catch (t: Throwable) {
            Log.e(TAG, "speakSegmentNow failed for segment #${seg.seq}", t)
        }
    }
    private var liveConnected = false
    private var reconnectPending = false
    /**
     * v1.0.5 — rhythmic ducking. The old applyDuckOnce() dropped the
     * original audio to the user's level the moment the first dubbed
     * speech played and NEVER restored it, so the user could only hear
     * the dub voice and never the original sound. Now the duck ticker
     * (every 500 ms) ducks ONLY while VoicePlayer.isSpeaking() is true
     * and restores the original to 100% as soon as the dub voice has
     * been silent for 1.5 s. `ducked` is the current duck state.
     */
    private var ducked = false
    /** v1.0.5 — VAD RMS threshold for this session (Prefs, default 600). */
    private var vadThreshold = 600.0
    /** v1.0.8 — hysteresis END threshold = 40% of [vadThreshold].
     * The VAD send-gate in onSpeechChunk uses this, not the start
     * threshold, so syllable dips inside a sentence still go to Live. */
    private var vadEndThreshold = 240.0
    /** v1.0.5 — subtitle auto-hide generation: bumped on every new
     * subtitle so a stale 6 s timer cannot hide a newer one. */
    private var subtitleGen = 0
    private var lastStatus = ""
    private var lastHeardAtMs = 0L
    /** v1.0.10 — last diagnostics broadcast (throttled to 1 s). */
    private var lastDiagAtMs = 0L
    /**
     * v1.0.20 — VAD/feed diagnostics samples (1/s, last 60 s):
     * VAD turns started, tracker-fed speech ms, spectral-gate
     * rejected frames. Differenced over the window they give the
     * /60 s rates appended to the diagnostics HUD, so a
     * screenshot can tell "quiet content" (few VAD turns, little
     * fed speech, few gate rejects) apart from "the app is
     * starved" (VAD turns flowing but no fed speech / samples).
     */
    private data class VadDiagSample(
        val nowMs: Long, val turns: Int, val fedMs: Long, val gateRejects: Int,
        /** v1.0.31 — frames sent to Live below the END threshold
         * (the send is now continuous inside a turn, cause #3). */
        val belowEnd: Int
    )
    private val vadDiagSamples = ArrayDeque<VadDiagSample>()

    /**
     * v1.0.4 — generation guard (with GeminiLiveClient's own socket
     * identity check). Every connectLive() bumps this counter and captures
     * its value in the listener closures; any callback whose generation
     * is not the current one belongs to a socket that has already been
     * replaced and is dropped silently. This replaces the old
     * closingForReconnect flag, which was racy by design: close() is
     * async, so the old socket's onClosed could arrive AFTER the flag
     * had been reset to false, and was then mistaken for a server drop —
     * advancing the model/key and closing the brand-new socket, whose
     * own onClosed fired the same chain again. That loop is what burned
     * all 6 combos in seconds on v1.0.3 ("Lỗi Live [2.5-native]: Gemini
     * Live tự ngắt kết nối").
     */
    private val liveGeneration = AtomicInteger(0)

    /** v1.0.4 — last 8 Live errors, full message (never truncated), for
     * the "Xem lỗi Live" dialog. The status line only ever showed the
     * LAST error, so the first failure (translate-preview key 1) was
     * invisible and the cause could not be diagnosed. */
    private val liveErrorHistory = ArrayDeque<LiveErrorEntry>()

    /**
     * v1.0.4 — consecutive failures per (model, key) combination,
     * keyed "modelIndex:keyIndex". A combination is retried once before
     * advancing to the next one: a one-off server hiccup must not burn
     * a model/key. Cleared for a combination when it connects.
     */
    private val comboFailures = HashMap<String, Int>()

    private data class LiveErrorEntry(
        val timeMs: Long,
        val model: String,
        val keyNo: Int,
        val message: String
    )

    private val utteranceBytes = ByteArrayOutputStream()
    private val pendingText = StringBuilder()
    private var audioPlayedThisTurn = false

    /** Audio spoken before Live is connected: kept (max ~10 s) and flushed
     * the moment onConnected arrives, instead of being thrown away. */
    private val pendingChunks = ArrayDeque<ByteArray>()
    private var pendingBytes = 0

    private val levelTicker = object : Runnable {
        override fun run() {
            if (!capturing) return
            val rms = try { vad?.lastRms ?: 0.0 } catch (_: Exception) { 0.0 }
            if (rms > 50.0) lastHeardAtMs = System.currentTimeMillis()
            // v1.0.4 — LOG scale. The old linear scale (rms/2000*1000)
            // saturated at 1000 for any loud sound (the v1.0.3 screenshot
            // showed a flat 1000), hiding how loud it really was, and
            // background music kept the VAD thinking speech was constant.
            // Log scale: rms 8000 -> 1000, rms 2000 -> ~846, rms 600
            // (VAD threshold, v1.0.5 default) -> ~623, rms 50 -> ~396.
            val level = (ln(1.0 + rms) / ln(1.0 + 8000.0) * 1000.0)
                .toInt().coerceIn(0, 1000)
            broadcast(TYPE_LEVEL, level = level, rms = rms)
            // v1.0.10 — delay diagnostics, throttled to 1 s: the HUD
            // line under the delay number (and the "Xem lỗi Live"
            // dialog) shows D, the last sample + its age, samples in
            // the last 60 s, queued slices, voice hold and VAD state
            // — so a frozen delay is diagnosable from a screenshot.
            val now = System.currentTimeMillis()
            if (now - lastDiagAtMs >= 1000L) {
                lastDiagAtMs = now
                try {
                    tracker?.let { tr ->
                        broadcast(TYPE_DIAG, message = tr.diagnostics(now, accurateMode) + vadDiagPart(now) + dropDiagPart(now) + voiceDiagPart() + translateDiagPart())
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "diagnostics broadcast failed", e)
                }
                // v1.0.19 — push the tracker's time-stretch target
                // to the player (also pushed at every burst play):
                // 1.0x when caught up, up to 1.35x when the dub is
                // falling behind the picture (v1.0.24: trần 1,35×,
                // was 1,5× — user 12:11 "Giọng bị méo khi bắt kịp").
                try {
                    voicePlayer?.setPlaybackSpeed(tracker?.currentStretchSpeed ?: 1.0)
                } catch (e: Exception) {
                    Log.w(TAG, "setPlaybackSpeed failed", e)
                }
                // v1.0.24 — thiết bị đo tốc độ áp dụng THẬT: đẩy
                // readback + tốc độ đo bằng độ dốc playhead + cờ
                // hỗ trợ stretch vào tracker mỗi giây để HUD hiện
                // "tốc độ <target>× (thật <đo>×)" thay vì chỉ in
                // target như trước.
                try {
                    val vp = voicePlayer
                    if (vp != null) {
                        tracker?.noteAppliedSpeed(
                            vp.appliedSpeed,
                            vp.measuredSpeed ?: 0.0,
                            vp.isStretchSupported
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "noteAppliedSpeed failed", e)
                }
            }
            // Silence diagnosis: capturing but nothing heard for a while.
            // v1.0.40 — OCR is exclusive: the dub does not depend on
            // audio, so an audio-silence diagnosis must never
            // overwrite the OCR status. (The audio path still needs
            // this diagnosis when OCR is off.)
            if (!ocrMode && lastOutputAtMs == 0L && lastHeardAtMs > 0L &&
                now - lastHeardAtMs > 15_000L
            ) {
                setStatus("Không nghe thấy tiếng — kiểm tra video có phát tiếng không")
            }
            // v1.0.34 — drain the pre-connect backlog on this 500 ms
            // timer (fix #4): the backlog used to drain only when NEW
            // speech arrived (sendAudio ticks), so a first sentence
            // that ended before the socket was ready sat queued until
            // the next sentence started. ALDA drains on every feed,
            // including silent blocks. 50 blocks/tick = 50 × 20 ms =
            // 1 s of audio per 500 ms wall = the same 2× realtime
            // pacing as the sendAudio ticks; drainPending() is a
            // no-op while the session is not set up yet, and stops
            // on a congested socket (unsent blocks stay queued).
            if (!useGroqOnly) {
                try { liveClient?.drainPending(50) } catch (e: Exception) {
                    Log.w(TAG, "pending drain failed", e)
                }
            }
            mainHandler.postDelayed(this, 500L)
        }
    }

    /**
     * v1.0.5 — duck ticker: every 500 ms, compare the dub voice state
     * with the current duck state and only duck when it CHANGES, so
     * the original volume is not hammered every tick. Speaking ->
     * original drops to the user's level (default 80% in v1.0.6,
     * 0..1 float from Prefs.originalVolume). Silent -> original back
     * to 100% so the user can hear the film's own sound between
     * dubbed lines.
     *
     * v1.0.9 — WHERE the duck lands depends on the mode. In delayed
     * mode the original audio comes from DelayedBackgroundPlayer, so
     * the duck is applied THERE (its volume is post-delay: ducking
     * the video element would duck the CAPTURE, and the duck would
     * then play D seconds late, out of step with the voice). In mic
     * mode / mono fallback the old TYPE_DUCK broadcast still ducks
     * the WebView/ExoPlayer volume directly.
     */
    private val duckTicker = object : Runnable {
        override fun run() {
            if (!capturing) return
            try {
                val speaking = try { voicePlayer?.isSpeaking() == true } catch (_: Exception) { false }
                if (speaking && !ducked) {
                    ducked = true
                    applyDuck(true)
                } else if (!speaking && ducked) {
                    ducked = false
                    applyDuck(false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "duckTicker failed", e)
            }
            mainHandler.postDelayed(this, 500L)
        }
    }

    /** Apply the duck state to the right place (see duckTicker). */
    private fun applyDuck(duck: Boolean) {
        val level = if (duck) Prefs.originalVolume(this@DubbingService) else 1.0f
        if (delayedBackgroundActive) {
            try {
                backgroundPlayer?.setVolume(level, false)
            } catch (e: Exception) {
                Log.w(TAG, "bg duck failed", e)
            }
        } else {
            broadcast(TYPE_DUCK, message = level.toString())
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!capturing) return
            val now = System.currentTimeMillis()
            // v1.0.8 — live-update VAD thresholds: the user may drag the
            // "Độ nhạy nghe tiếng" slider or toggle the spectral gate in
            // Settings mid-session; re-read every 10 s and push new
            // values into the running VAD, so no restart is needed.
            // (Prefs.vadThreshold already clamps to 250–900.)
            try {
                val t = Prefs.vadThreshold(this@DubbingService).toDouble()
                if (t != vadThreshold) {
                    vadThreshold = t
                    vadEndThreshold = t * 0.4
                    vad?.updateThreshold(t)
                }
                vad?.updateSpectralGate(Prefs.spectralGateEnabled(this@DubbingService))
            } catch (e: Exception) {
                Log.w(TAG, "VAD threshold refresh failed", e)
            }
            // v1.0.11 — local tap liveness: the player is playing but
            // no PCM arrived for 10 s -> the tap processor is dead
            // (exotic codec / a renderer without our processor). Fall
            // back to system capture like the web tap.
            if (audioMode == AudioMode.TAP_LOCAL && localPlaying && !tapDead) {
                val last = lastTapChunkAtMs
                val sinceStart = now - startedAtMs
                if ((last == 0L && sinceStart > 10_000L) ||
                    (last > 0L && now - last > 10_000L)
                ) {
                    Log.w(TAG, "Local tap produced no PCM while playing, falling back")
                    onTapDead("Không lấy được tiếng file local")
                }
            }
            if (!useGroqOnly) {
                // v1.0.34 — "connected but silent" status (fix #5):
                // the socket is up and speech was sent, but the model
                // has answered nothing yet. This is the state the user
                // stared at in the "rất lâu" report with no way to tell
                // it apart from a dead network (the old status just said
                // "Đang dịch…" forever). Shown only while still waiting
                // for the very first output, with a 5 s grace per
                // attempt so a healthy fast connect never flashes it;
                // once output arrives the 60 s-silence branch below
                // takes over. (setStatus only broadcasts on change.)
                if (lastOutputAtMs == 0L && liveConnected &&
                    lastSpeechSentAtMs > lastLiveAttemptAtMs &&
                    now - lastLiveAttemptAtMs > 5_000L
                ) {
                    setStatus("Live đã nối nhưng model chưa trả lời…")
                }
                if (lastOutputAtMs > 0 && now - lastOutputAtMs > SILENCE_LIMIT_MS) {
                    // v1.0.31 — CONFIRM the socket is really dead
                    // before tearing it down (stutter cause #5):
                    // silence alone is a quiet scene (music / no
                    // dialogue), not a dead socket. Reconnect only
                    // when the socket is actually disconnected
                    // (OkHttp's 15 s ping/pong would have failed it
                    // within ~30 s if the peer were gone), or when
                    // speech was sent after the last output and
                    // nothing came back for 60 s. Otherwise the
                    // session is fine — wait (log throttled to
                    // once a minute).
                    val socketDead = liveClient?.connected != true
                    val speechUnanswered = lastSpeechSentAtMs > lastOutputAtMs
                    if (!reconnectPending && (socketDead || speechUnanswered)) {
                        if (reconnects < MAX_RECONNECTS) {
                            reconnects++
                            recordLiveError("Im lặng 60s sau khi đã có output — nối lại Live")
                            Log.w(TAG, "Silent for 60s, reconnecting ($reconnects/$MAX_RECONNECTS)")
                            reconnectLive()
                        } else {
                            Log.w(TAG, "Live silent after $MAX_RECONNECTS reconnects, Groq fallback")
                            recordLiveError("Im lặng 60s, đã hết $MAX_RECONNECTS lần nối lại — chuyển Groq")
                            switchToGroq("Gemini Live im lặng quá lâu, chuyển sang dự phòng Groq")
                        }
                    } else if (!reconnectPending && now - lastSilenceAliveLogAtMs > 60_000L) {
                        lastSilenceAliveLogAtMs = now
                        Log.i(TAG, "Live silent 60s but socket alive, no unanswered speech — waiting (not a dead socket)")
                    }
                } else if (lastOutputAtMs == 0L &&
                    now - lastLiveAttemptAtMs > NO_OUTPUT_LIMIT_MS
                ) {
                    // v1.0.2: the old watchdog only ran after output had
                    // started (lastOutputAtMs > 0), so a session that NEVER
                    // connected — dead model, bad key — sat silent forever.
                    // v1.0.3: advance through the (model, key) order; when
                    // every combination is exhausted, fall back to Groq.
                    // v1.0.27 — the `!liveConnected` guard that used to
                    // sit in this condition is GONE on purpose: it left
                    // a hole exactly the size of the user's 18:23 photo
                    // (VAD hears speech, tx ok 0, NO Live errors, D
                    // frozen at the 5.0 s seed). A Live socket can
                    // CONNECT fine (liveConnected=true, so branch 1
                    // needs lastOutputAtMs > 0 and branch 2 needed
                    // !liveConnected — neither fires) while the model
                    // never outputs anything: no reconnect, no Groq
                    // fallback, no recorded error, forever. A healthy
                    // connected Live can never trip this branch — any
                    // real output sets lastOutputAtMs > 0 — so the
                    // only new behaviour is for the connected-but-
                    // silent state, which now advances/reconnects
                    // after 15 s (v1.0.34, was 25 s) and falls back
                    // to Groq when the combinations run out, exactly
                    // like the never-connected case.
                    // v1.0.31 — same confirmation for the
                    // never-had-output branch: a socket in a quiet
                    // scene (nothing sent yet) is NOT a failure.
                    // The v1.0.27 hole was a socket that RECEIVED
                    // speech and answered nothing (VAD heard 23 s,
                    // tx ok 0) — so only speech-sent-with-no-answer
                    // reconnects here. No speech sent yet: re-arm
                    // the 15 s window and keep waiting.
                    if (lastSpeechSentAtMs <= lastLiveAttemptAtMs) {
                        Log.i(TAG, "Live no output in 15s but no speech sent yet — quiet scene, re-arming")
                        lastLiveAttemptAtMs = now
                    } else if (!reconnectPending && reconnects < MAX_RECONNECTS && advanceAttempt()) {
                        reconnects++
                        Log.w(TAG, "Live never connected/output in 15s, retrying ($reconnects/$MAX_RECONNECTS) with ${GeminiLiveClient.shortModelName(currentLiveModel())} key ${keyIndex + 1}")
                        reconnectLive()
                    } else if (!reconnectPending) {
                        Log.w(TAG, "Live never produced output, Groq fallback")
                        recordLiveError("Không có output nào sau 15s, đã thử hết các tổ hợp — chuyển Groq")
                        switchToGroq("Gemini Live không nối được, chuyển sang dự phòng Groq")
                    }
                } else if (lastInTxAtMs > 0L &&
                    lastSpeechSentAtMs > 0L &&
                    now - lastSpeechSentAtMs <= IN_STALL_SPEECH_RECENT_MS &&
                    now - lastInTxAtMs > IN_STALL_TIMEOUT_MS &&
                    liveConnectAtMs > 0L &&
                    now - liveConnectAtMs > IN_STALL_MIN_SESSION_AGE_MS &&
                    now - lastStallReconnectAtMs > IN_STALL_COOLDOWN_MS
                ) {
                    // v1.0.56 — ALAD FIX56: speech flowing but no input
                    // transcription for 40 s = wedged session. First
                    // reconnect fresh on the same key, then rotate key.
                    inStallAttempts++
                    lastStallReconnectAtMs = now
                    LagLog.event("DISCONNECT", "reason=in_stall attempt=$inStallAttempts")
                    if (inStallAttempts <= 1) {
                        Log.w(TAG, "IN stall watchdog: no input transcription for ${(now - lastInTxAtMs) / 1000}s — reconnecting same key")
                        reconnectLive()
                    } else {
                        Log.w(TAG, "IN stall watchdog: still no input transcription — rotating key")
                        rotateKey()
                    }
                } else if (liveConnectAtMs > 0L &&
                    rotationPolicy.shouldRotate(now, liveConnectAtMs, lastOutputAtMs, lastSpeechSentAtMs)
                ) {
                    // v1.0.56 — ALAD FIX34 RotationPolicy: rotate at
                    // 5 min only in a quiet moment (no output and no
                    // speech for 3 s), forced at 6 min. Was: rotate
                    // the moment the 5-minute timer fired, mid-sentence.
                    Log.i(TAG, "Key watchdog: 5-minute rotation (quiet moment or forced)")
                    LagLog.event("KEY_ROTATE", "reason=timer")
                    rotateKey()
                }
            }
            mainHandler.postDelayed(this, 10_000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_START_TAP -> {
                    // v1.0.39 — OCR mode: the tap session may carry a
                    // MediaProjection token (MainActivity requested the
                    // screen-capture dialog first) + the WebView rect,
                    // so the service can feed video frames to OCR.
                    // A plain tap start has neither (code 0, null).
                    val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                    val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                    }
                    val rect = intent.getFloatArrayExtra(EXTRA_OCR_RECT)
                    startDub(code, data, micOnly = false, source = SOURCE_WEB, tapMode = true, ocrRectF = rect)
                    return START_STICKY
                }
                ACTION_START_LOCAL_TAP -> {
                    startDub(0, null, micOnly = false, source = SOURCE_LOCAL, tapMode = true)
                    return START_STICKY
                }
                ACTION_TAP_FAILED, ACTION_TAP_BLOCKED -> {
                    onTapDead(intent?.getStringExtra(EXTRA_MESSAGE).orEmpty())
                    return START_NOT_STICKY
                }
                ACTION_TAP_ALIVE -> {
                    onTapAlive()
                    return START_NOT_STICKY
                }
                // v1.0.43 — the <video> element's rect from the page
                // (TapJs -> MainActivity bridge -> here). Replaces
                // the WebView rect as the OCR frame mid-session.
                ACTION_VIDEO_RECT -> {
                    val rect = intent?.getFloatArrayExtra(EXTRA_VIDEO_RECT)
                    if (rect != null && rect.size == 4 && rect[2] > rect[0] && rect[3] > rect[1]) {
                        onVideoRect(rect)
                    }
                    return START_NOT_STICKY
                }
                // v1.0.44 — the hand-picked subtitle region from
                // MainActivity ("Chọn vùng phụ đề" -> "Xong", or a
                // clear from Settings). No extra = clear the manual
                // region (back to the automatic band + lock).
                ACTION_OCR_MANUAL_RECT -> {
                    onOcrManualRect(intent?.getFloatArrayExtra(EXTRA_OCR_MANUAL_RECT))
                    return START_NOT_STICKY
                }
                // v1.0.51 — "🔍 Tự tìm phụ đề": find the subtitle band
                // on the current frame and save it as the manual
                // region (see onOcrAutoDetect). No-op when nothing
                // runs or the mode is not OCR.
                ACTION_OCR_AUTO_DETECT -> {
                    onOcrAutoDetect(intent?.getBooleanExtra(EXTRA_OCR_MANUAL_FS, false) ?: false)
                    return START_NOT_STICKY
                }
                // v1.0.49 — the user changed the OCR checkbox in
                // Settings while a session runs: restart the session
                // in place with the new mode (see
                // restartForModeChange). No-op when nothing runs or
                // the mode did not change.
                ACTION_APPLY_MODE -> {
                    restartForModeChange()
                    return START_NOT_STICKY
                }
                // v1.0.38 — subtitle mode: a cue / a cue list / the
                // video clock from the WebView (SubtitleJs). These
                // arrive as plain intents (the bridge forwards them),
                // so they must not restart the service — they are
                // ignored unless a subtitle-mode session is running.
                ACTION_SUBTITLE_CUE -> {
                    val text = intent?.getStringExtra(EXTRA_SUB_TEXT).orEmpty()
                    val start = intent?.getDoubleExtra(EXTRA_SUB_START, 0.0) ?: 0.0
                    val end = intent?.getDoubleExtra(EXTRA_SUB_END, 0.0) ?: 0.0
                    val src = intent?.getStringExtra(EXTRA_SUB_SOURCE).orEmpty()
                    if (text.isNotBlank()) onSubtitleCue(text, start, end, src)
                    return START_NOT_STICKY
                }
                ACTION_SUBTITLE_LIST -> {
                    val src = intent?.getStringExtra(EXTRA_SUB_SOURCE).orEmpty()
                    val json = intent?.getStringExtra(EXTRA_SUB_JSON).orEmpty()
                    if (json.isNotBlank()) onSubtitleList(src, json)
                    return START_NOT_STICKY
                }
                ACTION_SUBTITLE_TIME -> {
                    val t = intent?.getDoubleExtra(EXTRA_SUB_TIME_SEC, -1.0) ?: -1.0
                    val paused = intent?.getBooleanExtra(EXTRA_SUB_PAUSED, false) ?: false
                    val hasTrack = intent?.getBooleanExtra(EXTRA_SUB_HAS_TRACK, false) ?: false
                    val src = intent?.getStringExtra(EXTRA_SUB_SOURCE).orEmpty()
                    onSubtitleTime(t, paused, hasTrack, src)
                    return START_NOT_STICKY
                }
                ACTION_LOCAL_PLAYING -> {
                    localPlaying = intent?.getBooleanExtra(EXTRA_PLAYING, false) == true
                    return START_NOT_STICKY
                }
                ACTION_FALLBACK_MIC -> {
                    fallbackToMic()
                    return START_NOT_STICKY
                }
                ACTION_APPLY_DUB_VOLUME -> {
                    val pct = intent?.getIntExtra(EXTRA_VOLUME_PCT, Prefs.dubVolumePct(this))
                        ?: Prefs.dubVolumePct(this)
                    applyDubStreamVolume(pct)
                    return START_NOT_STICKY
                }
                ACTION_VIDEO_TIME -> {
                    // v1.0.17 — frame check reply from the activity:
                    // the main video's currentTime at JS-run time.
                    // Correct it back to the EVENT wall (the video
                    // advanced during the JS round trip, unless it
                    // was paused) and hand it to the tracker. A
                    // negative time means "no video found".
                    val timeSec = intent?.getDoubleExtra(EXTRA_VIDEO_TIME_SEC, -1.0) ?: -1.0
                    val paused = intent?.getBooleanExtra(EXTRA_VIDEO_PAUSED, false) ?: false
                    val purpose = intent?.getStringExtra(EXTRA_VIDEO_PURPOSE).orEmpty()
                    val seq = intent?.getLongExtra(EXTRA_VIDEO_SEQ, 0L) ?: 0L
                    val eventWall = intent?.getLongExtra(EXTRA_EVENT_WALL_MS, 0L) ?: 0L
                    if (timeSec >= 0.0 && eventWall > 0L) {
                        val replyWall = System.currentTimeMillis()
                        // v1.0.20 — GARBAGE GUARD (Error 1): the
                        // round trip (reply − event) is the video
                        // advance the correction subtracts. A
                        // negative or >60 s round trip means the
                        // event wall came from a poisoned clock (the
                        // v1.0.19 readPlayhead bug: -37.5 h) — drop
                        // the reply and log the raw values instead
                        // of feeding a garbage frame residual.
                        val roundTripMs = replyWall - eventWall
                        if (roundTripMs < 0L || roundTripMs > 60_000L) {
                            Log.w(TAG, "video time reply dropped: roundTrip=%d ms (eventWall=%d replyWall=%d timeSec=%.3f purpose=%s seq=%d)"
                                .format(roundTripMs, eventWall, replyWall, timeSec, purpose, seq))
                        } else {
                            val eventVideoSec = if (paused) {
                                timeSec
                            } else {
                                timeSec - roundTripMs / 1000.0
                            }
                            try {
                                when (purpose) {
                                    // v1.0.22 — pass the event wall
                                    // so the tracker's frame check can
                                    // tell a real residual from a video
                                    // that seeked / changed episode
                                    // between the marker and the burst.
                                    "marker" -> tracker?.setMarkerVideoTime(seq, eventVideoSec, eventWall)
                                    "burst" -> tracker?.onBurstVideoTime(seq, eventVideoSec, eventWall)
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "tracker video time failed", e)
                            }
                        }
                    }
                    return START_NOT_STICKY
                }
                ACTION_ADJUST_DELAY -> {
                    // v1.0.7 — manual "Trễ −1s / +1s" nudge: shift the
                    // tracker's EMA at once (it broadcasts TYPE_HUD, so
                    // the HUD and the WebView canvas follow immediately).
                    // No-op when not dubbing (tracker is null then).
                    try {
                        tracker?.adjustManual(
                            intent.getLongExtra(EXTRA_DELAY_DELTA_MS, 0L)
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "adjustManual failed", e)
                    }
                    return START_NOT_STICKY
                }
                ACTION_SET_DELAY_ENABLED -> {
                    // v1.0.9 — the activity turned the video delay off
                    // (delay toggle / site fullscreen) or back on: the
                    // delayed original audio and the voice hold follow
                    // at once, or the sound would lag a live picture.
                    delayEnabled = intent.getBooleanExtra(EXTRA_ENABLED, true)
                    try {
                        if (delayedBackgroundActive) {
                            backgroundPlayer?.setDelayMs(
                                if (delayEnabled) {
                                    tracker?.currentDelayMs ?: Prefs.baseDelayMs(this)
                                } else {
                                    0L
                                }
                            )
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "setDelayEnabled failed", e)
                    }
                    return START_NOT_STICKY
                }
                ACTION_STOP -> {
                    stopDub()
                    return START_NOT_STICKY
                }
                ACTION_START_MIC -> {
                    startDub(0, null, micOnly = true)
                    return START_NOT_STICKY
                }
                ACTION_START -> {
                    val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                    val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                    }
                    val isFallback = intent.getBooleanExtra(EXTRA_FALLBACK, false)
                    val src = intent.getStringExtra(EXTRA_SOURCE) ?: SOURCE_WEB
                    if (isFallback && capturing) {
                        // Tap -> capture fallback (or mic -> capture):
                        // switch in place, keep the Live connection and D.
                        transitionToCapture(code, data, src)
                    } else {
                        startDub(code, data, micOnly = false, source = src, tapMode = false)
                    }
                    return START_STICKY
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "onStartCommand failed", e)
            try { broadcast(TYPE_ERROR, message = "Không mở được lồng tiếng: ${e.message}") } catch (_: Exception) { }
            try { stopSelf() } catch (_: Exception) { }
        }
        return START_NOT_STICKY
    }

    /**
     * v1.0.12 — pick the foreground-service type for the CURRENT
     * audioMode. From Android 14 (targetSDK 34) an FGS started with
     * the mediaProjection type is rejected unless the app currently
     * holds a MediaProjection token (android:project_media), which
     * only exists after the user grants the screen-capture dialog.
     * v1.0.11 passed MEDIA_PROJECTION unconditionally for every mode,
     * so tap (no dialog by design) and mic (no dialog by design)
     * crashed at once with "Starting FGS with type mediaProjection
     * ... requires permissions: ... [FOREGROUND_SERVICE_MEDIA_PROJECTION]
     * ... [CAPTURE_VIDEO_OUTPUT, android:project_media]".
     * Only CAPTURE — started from the dialog result, token in hand —
     * may use MEDIA_PROJECTION|MICROPHONE, and it must still
     * startForeground BEFORE getMediaProjection(), as before.
     * Tap/mic modes run MICROPHONE-only (RECORD_AUDIO is requested
     * by the activity first; the manifest declares the microphone
     * FGS type). Never pass MEDIA_PROJECTION without a token.
     * `hasProjectionToken` is false when the CAPTURE start carries no
     * dialog result (defensive): the service then starts
     * MICROPHONE-only and the capture start fails cleanly with an
     * error broadcast instead of a SecurityException.
     */
    private fun foregroundTypeForMode(hasProjectionToken: Boolean): Int {
        // v1.0.41 — an OCR tap session ALSO carries a MediaProjection
        // token (dialog result): from Android 14 getMediaProjection()
        // throws SecurityException unless the service is foreground
        // with the mediaProjection type — exactly like CAPTURE. The
        // old code only allowed the type for CAPTURE, so every OCR
        // tap started MICROPHONE-only and getMediaProjection()
        // failed silently; mediaProjection stayed null and OCR
        // reported "không lấy được hình" even though the user had
        // allowed screen recording. (v1.0.39 had the same bug,
        // hidden by the audio fallback; v1.0.40 removed the
        // fallback, so it surfaced.) A plain tap never carries a
        // token (resultData == null), so it still starts
        // MICROPHONE-only as before.
        return if (hasProjectionToken && (audioMode == AudioMode.CAPTURE || audioMode == AudioMode.TAP_WEB)) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
    }

    private fun enterForeground(notif: Notification, hasProjectionToken: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, foregroundTypeForMode(hasProjectionToken))
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    /**
     * v1.0.12 — tap -> capture fallback: the service is already
     * foreground with MICROPHONE only. Re-calling startForeground
     * upgrades its type, which MUST happen BEFORE getMediaProjection()
     * is called with the fresh token. Returns false when the upgrade
     * itself is rejected — the caller then falls back to the mic
     * instead of dying.
     */
    private fun upgradeForegroundToProjection(): Boolean {
        return try {
            createChannel()
            val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("DubLive")
                .setContentText(getString(R.string.dub_running))
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "upgradeForegroundToProjection failed", e)
            false
        }
    }

    private fun startDub(
        resultCode: Int,
        resultData: Intent?,
        micOnly: Boolean,
        source: String = SOURCE_WEB,
        tapMode: Boolean = false,
        /** v1.0.39 — WebView rect (fractions of the screen) for the
         * OCR subtitle-band crop; null when this start carries no
         * OCR request (plain tap / capture / mic). */
        ocrRectF: FloatArray? = null
    ) {
        if (capturing) return
        // v1.0.49 — remember the start arguments: a mid-session
        // mode change restarts the session in place with them
        // (restartForModeChange).
        lastResultCode = resultCode
        lastResultData = resultData
        lastMicOnly = micOnly
        lastSource = source
        lastTapMode = tapMode
        lastOcrRectF = ocrRectF
        this.micOnly = micOnly
        // v1.0.11 — audio path for this session (see AudioMode).
        this.source = source
        audioMode = when {
            micOnly -> AudioMode.MIC
            tapMode && source == SOURCE_LOCAL -> AudioMode.TAP_LOCAL
            tapMode -> AudioMode.TAP_WEB
            else -> AudioMode.CAPTURE
        }
        tapDead = false
        fallbackMicArmed = false
        localPlaying = false
        lastTapChunkAtMs = 0L
        stopped = false
        try { createChannel() } catch (e: Exception) { Log.w(TAG, "createChannel failed", e) }
        val notif = try {
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("DubLive")
                .setContentText(getString(R.string.dub_running))
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "Notification build failed", e)
            stopSelf()
            return
        }
        // v1.0.12 — Android 14 rule: startForeground (with the
        // mediaProjection type) MUST happen before getMediaProjection()
        // is called — but ONLY when we actually hold a token. Tap and
        // mic modes never open the capture dialog, so they start
        // MICROPHONE-only (see foregroundTypeForMode); passing
        // MEDIA_PROJECTION without a token throws SecurityException
        // and kills the service at once (the v1.0.11 crash).
        // If this throws (e.g. started from background), there is no
        // capture path at all — report it and stop cleanly instead
        // of crashing.
        // v1.0.49 — a restart reusing a kept projection (no fresh
        // result intent) still holds a token, so the foreground
        // type must keep mediaProjection.
        try {
            enterForeground(notif, hasProjectionToken = resultData != null || mediaProjection != null)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            broadcast(TYPE_ERROR, message = "Không mở được dịch vụ nền: ${e.message}")
            broadcast(TYPE_STATE, state = STATE_STOPPED)
            try { stopSelf() } catch (_: Exception) { }
            return
        }

        // v1.0.26 — in forced-Groq mode the session runs on Groq alone,
        // so a Gemini key is NOT required to start. v1.0.27 — reading
        // is the device voice now, so the Gemini key is not needed
        // for reading either; it only matters for Gemini Live (toggle
        // off) and for the Gemini-text translation fallback inside
        // GroqFallback. Without this gate, forcing Groq with no Gemini
        // key would stop the service here with "need_key_first".
        // v1.0.33 — accurate mode is the same: Gemini is the primary
        // translator but Groq chat backs it up, so a missing Gemini
        // key must not stop the session either (GroqFallback falls
        // through to Groq and says so on the status line).
        val forceGroq = Prefs.forceGroqEnabled(this)
        accurateMode = Prefs.accurateModeEnabled(this)
        // v1.0.52 — "Hub PC (máy tính dịch)": read once at session
        // start, like accurateMode. Hub PC replaces the whole
        // audio pipeline, so OCR / subtitle must NOT arm when it
        // is on (same exclusivity as the Settings UI); accurate /
        // force-Groq are simply never reached (the Hub PC branch
        // in onSpeechEnd runs first, and the start branch below
        // puts Hub PC before them).
        hubPcMode = Prefs.hubPcModeEnabled(this)
        // v1.0.39 — "Chế độ đọc chữ từ hình (OCR)": armed only for
        // a WebView tap session (tapMode + SOURCE_WEB — the frame
        // feed is the phone screen, and the video is in the
        // WebView). OCR wins over subtitle mode: a hardsub video
        // has no track cues, so subtitle mode would fall back to
        // audio while OCR reads the burned-in text — arming both
        // would fight over the text pipeline. Reset all OCR state
        // for a fresh session.
        ocrMode = Prefs.ocrModeEnabled(this) && tapMode && source == SOURCE_WEB && !hubPcMode
        ocrActive = false
        ocrStalled = false
        ocrStallMsg = null
        ocrEverSeen = false
        lastOcrTextAtMs = 0L
        ocrTextCount = 0
        ocrTranslatedCount = 0
        lastOcrText = null
        // v1.0.46 — fresh diagnosis windows for the new session.
        ocrDiagLastRaw = 0
        ocrDiagLastEmitted = 0
        ocrDiagLastPollAtMs = 0L
        ocrDiagSeen60.clear()
        ocrDiagTranslated60.clear()
        ocrCapture = null
        ocrWebRectF = ocrRectF
        // v1.0.44 — the hand-picked subtitle region, when the user
        // saved one AND wants it used: OCR crops exactly that
        // rectangle for the whole session (band + adaptive lock are
        // bypassed). Prefs.ocrManualRectUse already returns false
        // when no region was saved, so this is null in auto mode.
        ocrManualRectF = if (ocrMode && Prefs.ocrManualRectUse(this)) Prefs.ocrManualRect(this) else null
        // v1.0.38 — "Chế độ phụ đề": armed only for a WebView tap
        // session (tapMode + SOURCE_WEB — the subtitle reader lives
        // in the WebView). Local-file / mic / capture sessions have
        // no WebView subtitle track, so they run the audio path.
        // Reset all subtitle state for a fresh session. OCR wins,
        // so subtitle mode is NOT armed when OCR is on.
        subtitleMode = Prefs.subtitleModeEnabled(this) && tapMode && source == SOURCE_WEB && !ocrMode && !hubPcMode
        subtitleActive = false
        subtitleFallback = false
        subtitleSource = ""
        subtitlePageSource = ""
        subtitleHasTrack = false
        subtitleEverCued = false
        lastSubtitleCueAtMs = 0L
        subtitleCueCount = 0
        subtitleTranslatedCount = 0
        subtitleVideoTimeSec = -1.0
        subtitleVideoPaused = false
        subtitleFetchedCues.clear()
        subtitleFetchedIdx = 0
        subtitleFetchedSource = ""
        subtitlePreTranslated.clear()
        synchronized(subtitlePending) { subtitlePending.clear() }
        subtitleFlushRunnable?.let { mainHandler.removeCallbacks(it) }
        subtitleFlushRunnable = null
        val keys = Prefs.geminiKeys(this)
        // v1.0.52 — Hub PC needs NO key on the phone (the keys
        // live on the PC), so a session must start with zero keys.
        if (keys.isEmpty() && !forceGroq && !accurateMode && !subtitleMode && !hubPcMode) {
            broadcast(TYPE_ERROR, message = getString(R.string.need_key_first))
            broadcast(TYPE_STATE, state = STATE_STOPPED)
            stopForegroundSafely()
            try { stopSelf() } catch (_: Exception) { }
            return
        }
        // v1.0.38 — subtitle mode needs at least one translation
        // key (Gemini first, Groq as backup). Fail fast here
        // instead of starting a session that can never translate.
        if (subtitleMode && keys.isEmpty() && Prefs.groqKey(this).isEmpty()) {
            broadcast(TYPE_ERROR, message = "Chế độ phụ đề cần key Gemini (dịch) hoặc key Groq (dự phòng) — nhập key trong Cài đặt rồi bắt đầu lại.")
            broadcast(TYPE_STATE, state = STATE_STOPPED)
            stopForegroundSafely()
            try { stopSelf() } catch (_: Exception) { }
            return
        }
        // v1.0.39 — OCR mode needs the same translation keys (the
        // OCR text goes through the same translateText path).
        if (ocrMode && keys.isEmpty() && Prefs.groqKey(this).isEmpty()) {
            broadcast(TYPE_ERROR, message = "Chế độ đọc chữ từ hình cần key Gemini (dịch) hoặc key Groq (dự phòng) — nhập key trong Cài đặt rồi bắt đầu lại.")
            broadcast(TYPE_STATE, state = STATE_STOPPED)
            stopForegroundSafely()
            try { stopSelf() } catch (_: Exception) { }
            return
        }
        // Both capture paths need RECORD_AUDIO on Android 16 (system audio
        // via AudioPlaybackCapture AND the mic). The activity asks first,
        // but re-check here: a denied permission must stop the service
        // cleanly, never crash it.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            broadcast(TYPE_ERROR, message = getString(R.string.mic_no_permission))
            broadcast(TYPE_STATE, state = STATE_STOPPED)
            stopForegroundSafely()
            try { stopSelf() } catch (_: Exception) { }
            return
        }
        try {
            voicePlayer = VoicePlayer(
                this,
                // v1.0.9 — the tracker no longer pairs on voice-play
                // starts (it samples at burst-start ARRIVAL in
                // onAudioChunk, and the hold is applied by the voice
                // queue itself). onSpeechStarted stays unused.
                onSpeechStarted = {},
                // v1.0.29 — TTS read markers finally feed the
                // tracker (before this they were a no-op `{}`, so
                // Groq mode showed 0 delay samples and D froze at
                // its seed even while sentences were being read).
                // onStart = this turn's burst play start,
                // onDone = its end; the tracker turns them into
                // the play-anchored sync samples (lệch / lát-phát
                // / cuối-burst) and the arrival latency into the
                // EMA sample that moves D.
                onTtsReadStart = { uttStart, _, playWall, arrivalLatency ->
                    try {
                        tracker?.noteTtsReadStart(uttStart, arrivalLatency, playWall)
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker ttsReadStart failed", e)
                    }
                },
                onTtsReadDone = { uttStart, uttEnd, endWall ->
                    try {
                        tracker?.noteTtsReadDone(uttStart, uttEnd, endWall)
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker ttsReadDone failed", e)
                    }
                },
                // v1.0.27 — khi TTS init xong mà không có giọng
                // tiếng Việt thì báo rõ trên dòng trạng thái (không
                // im lặng đọc sai tiếng như trước); khi có giọng
                // thì chỉ log — dòng "Giọng máy: …" vẫn hiện mỗi
                // giây trong diagnostics (voiceDiagPart).
                onTtsVoiceReady = { ready, status ->
                    Log.i(TAG, "Giọng máy: $status")
                    if (!ready) {
                        setStatus("Giọng máy: $status")
                    }
                },
                // v1.0.11 — MEDIA in the tap modes (no capture runs,
                // so it cannot echo), call stream in capture/mic.
                initialUsage = if (tapMode) {
                    AudioAttributes.USAGE_MEDIA
                } else {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                },
                // v1.0.17 — per-burst play reports (VoicePlayer
                // thread): the tracker measures the playback
                // pipeline + the closed-loop sync error from the
                // real sound, and the frame check asks the activity
                // for the video's currentTime at this play start.
                // v1.0.18 — fifth value: the backlog ahead of the
                // burst's first frame at write time.
                // v1.0.24 — sixth value: the MEASURED applied
                // stretch speed (playhead slope, 0.0 = unmeasured)
                // — the tracker divides the in-burst dub offset by
                // this, not by the target.
                onBurstPlayed = { seq, playWallMs, pipelineMs, estimated, backlogMs, trueSpeed ->
                    try {
                        tracker?.onBurstPlayed(seq, playWallMs, pipelineMs, estimated, backlogMs, trueSpeed)
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker burstPlayed failed", e)
                    }
                    // v1.0.56 — ALAD VOICE_SEG: audible start = real
                    // play wall; pending = backlog ahead of the burst.
                    try {
                        LagTracker.setDelays(
                            tracker?.currentDelayMs ?: -1L,
                            tracker?.currentDelayMs ?: -1L
                        )
                        LagTracker.onVoiceSegmentStart(
                            playWallMs - pipelineMs, playWallMs, backlogMs
                        )
                    } catch (_: Exception) { }
                    // v1.0.19 — push the tracker's stretch target
                    // to the player at every burst play (it also
                    // runs in the level ticker, 1 s).
                    try {
                        voicePlayer?.setPlaybackSpeed(tracker?.currentStretchSpeed ?: 1.0)
                    } catch (e: Exception) {
                        Log.w(TAG, "setPlaybackSpeed failed", e)
                    }
                    requestVideoTime("burst", seq, playWallMs)
                },
                // v1.0.19 — time-stretch catch-up (VoicePlayer
                // thread). The mid-burst pipeline sample feeds the
                // tracker's EMA with the TYPICAL pipeline (the
                // burst-first one under-measures it ~10x); the
                // write lateness raises the stretch to 1.35x when
                // the player loop is >200 ms behind (v1.0.24: trần
                // 1,35×, was 1,5×); the track level raises it when
                // the buffer is filling.
                onPipelineSample = { pipelineMs, backlogMs ->
                    try {
                        tracker?.onPipelineSample(pipelineMs, backlogMs)
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker pipelineSample failed", e)
                    }
                },
                onWriteLate = { lateMs ->
                    try {
                        tracker?.noteLateness(lateMs, System.currentTimeMillis())
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker noteLateness failed", e)
                    }
                },
                onTrackLevel = { levelMs, capMs ->
                    try {
                        tracker?.noteLevel(levelMs, capMs, System.currentTimeMillis())
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker noteLevel failed", e)
                    }
                },
                // v1.0.31 — user-settable stretch ceiling (Settings,
                // default 1.35x, may be lowered to 1.20x).
                stretchCap = Prefs.stretchCap(this)
            ).also {
                it.start()
                // v1.0.6 — track/TTS at max (1.0f); the Settings slider
                // now drives the SYSTEM volume of the stream the voice
                // is on (media in tap modes, call stream otherwise).
                // Apply the saved slider value when dubbing starts so
                // it takes effect at once.
                try { it.setDubVolume(1.0f) } catch (_: Exception) { }
                try { applyDubStreamVolume() } catch (_: Exception) { }
            }
        } catch (e: Exception) {
            Log.e(TAG, "VoicePlayer failed", e)
            voicePlayer = null
            broadcast(TYPE_ERROR, message = "Không mở được loa đọc giọng: ${e.message}")
        }
        try {
            tracker = DubDelayTracker(
                Prefs.maxDelayMs(this),
                // v1.0.7 — seed from Settings "Trễ hình cơ bản"
                // (default 5 s); the ALDA first-audio seed takes over
                // from the first translation, so the delay keeps moving
                // as long as dialogue keeps coming instead of freezing
                // after one sample (the v1.0.6 bug).
                Prefs.baseDelayMs(this),
                // v1.0.31 — user-settable stretch ceiling (Settings,
                // default 1.35x, may be lowered to 1.20x).
                stretchCap = Prefs.stretchCap(this),
                // v1.0.31 — onDelayChanged is passed as a named
                // argument, NOT a trailing lambda: the trailing
                // lambda only binds to the LAST parameter, and
                // since stretchCap was added after onDelayChanged
                // the trailing form no longer compiles ("too many
                // arguments" — this exact mistake failed build
                // attempt 2).
                onDelayChanged = { delayMs ->
                    // v1.0.9 — D moves: the delayed original audio follows
                    // at once (its queue reads the live delay every poll),
                    // and the canvas follows via the TYPE_HUD broadcast.
                    try {
                        if (delayedBackgroundActive && delayEnabled) {
                            backgroundPlayer?.setDelayMs(delayMs)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "bg setDelay failed", e)
                    }
                    broadcast(TYPE_HUD, delayMs = delayMs)
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "DubDelayTracker failed", e)
            tracker = null
        }
        try {
            // v1.0.26 — in forced-Groq mode there may be no Gemini
            // key at all (keys[0] would crash); GroqFallback already
            // treats an empty Gemini key as "no Gemini text
            // fallback", and VoicePlayer falls back to Android TTS.
            // v1.0.35 — fix #4: pass BOTH Gemini keys (was
            // keys.firstOrNull() — the text path never tried key 2).
            // v1.0.50 — pass the DeepSeek key too (the deepseek-chat
            // fallback tier after Gemini 429).
            groq = GroqFallback(Prefs.groqKey(this), keys, Prefs.sourceLang(this), Prefs.deepseekKey(this))
        } catch (e: Exception) {
            Log.e(TAG, "GroqFallback failed", e)
            groq = null
        }
        useGroqOnly = false
        reconnects = 0
        modelIndex = 0
        reconnectPending = false
        currentUtteranceStartMs = 0L
        lastUtteranceStartMs = 0L
        lastUtteranceEndMs = 0L
        firstAudioSentAtMs = 0L
        // v1.0.18 — a stale true flag would let the new session's
        // first turnComplete through with no audio at all (the
        // reset-cleanliness check from the 27/11 2-session
        // correction: audioPlayedThisTurn was never reset in the
        // start block).
        audioPlayedThisTurn = false
        lastNotedBurstSeq = 0L
        // v1.0.21 (21b) — a fresh session has seen no output
        // transcription yet, so the model-turn text fallback is
        // armed until the first real one arrives.
        txOutSeen = false
        delayEnabled = true
        captureIsStereo48k = false
        comboFailures.clear()
        // v1.0.56 — ALAD lag log/tracker session reset.
        try {
            LagLog.init(applicationContext)
            LagTracker.resetSession()
            LagLog.sessionStart("mode=live wholeSentence=${Prefs.wholeSentence(this)}")
        } catch (_: Exception) { }
        aladSeeded = false
        aladFirstVoiceSeen = false
        aladAutoDelaySamples = 0
        aladBurstDetector.reset()
        lastInTxAtMs = 0L
        lastStallReconnectAtMs = 0L
        inStallAttempts = 0
        liveErrorHistory.clear()
        broadcastLiveErrors()
        ducked = false
        subtitleGen = 0
        // v1.0.5 — VAD threshold for this session (Settings, default 600).
        // v1.0.8 — hysteresis: the low (end) threshold is 40% of the
        // start threshold; the watchdog re-reads both every 10 s.
        vadThreshold = try { Prefs.vadThreshold(this).toDouble() } catch (_: Exception) { 600.0 }
        vadEndThreshold = vadThreshold * 0.4
        rotateAtMs = System.currentTimeMillis() + KEY_ROTATE_MS
        lastOutputAtMs = 0L
        startedAtMs = System.currentTimeMillis()
        lastLiveAttemptAtMs = 0L
        lastHeardAtMs = 0L
        lastStatus = ""
        synchronized(pendingChunks) { pendingChunks.clear() }
        pendingBytes = 0
        // v1.0.40 — OCR is exclusive: never flash a Live status in
        // an OCR session (the mode branch below sets "OCR: đang
        // chờ chữ…" instead). The other modes keep the old line.
        if (!ocrMode) {
            setStatus("Đang nối Gemini Live…")
        }

        // v1.0.39 — OCR mode (tap) also needs the projection token,
        // for the frame feed (OcrCapture's VirtualDisplay). A plain
        // tap session carries no token, so nothing changes there.
        // v1.0.41 — record WHY there is no token: setupMediaProjection
        // is skipped entirely when resultData == null, so it cannot
        // record it — startOcrCapture needs the reason for the
        // status line.
        lastProjectionError = null
        if (ocrMode && resultData == null) {
            lastProjectionError = "chưa có quyền ghi màn hình (hộp thoại bị từ chối)"
        }
        if (!micOnly && resultData != null && (!tapMode || ocrMode)) {
            if (!setupMediaProjection(resultCode, resultData)) {
                mediaProjection = null
            }
        }
        // v1.0.35 — fix #3b: fresh segment queue per session (and a
        // new generation, so a stale translation from the previous
        // session can neither speak nor block the new one).
        synchronized(speakQueueLock) {
            speakQueue.clear()
            skippedSegments.clear()
            nextSegmentSeq = 0L
            nextSpeakSeq = 0L
            speakQueueGen++
        }
        capturing = true
        if (tapMode) {
            // v1.0.11 — no system capture at all in tap mode: the film
            // sound arrives through TapAudioQueue (WebAudio tap / local
            // tap processor). The local tap also starts the delayed
            // original audio (MEDIA, no stream mute: the player itself
            // is muted with player.volume = 0).
            if (source == SOURCE_LOCAL) {
                try { startDelayedBackgroundLocal() } catch (e: Exception) {
                    Log.w(TAG, "local delayed background failed", e)
                }
            }
            // v1.0.49 — OCR is exclusive: the frame feed is the
            // ONLY input, so the audio tap feeder is never started
            // (a feeder would die on a blocking page and drag the
            // session onto the call path via onTapDead, although
            // OCR never uses its audio — the exact jump the user
            // reported on 06/12).
            if (!ocrMode) {
                try {
                    startTapFeeder()
                } catch (e: Exception) {
                    Log.e(TAG, "startTapFeeder failed", e)
                    broadcast(TYPE_ERROR, message = "Không thu được tiếng: ${e.message}")
                }
            }
            if (source == SOURCE_LOCAL) {
                broadcastAudioRoute(AUDIO_MODE_MEDIA, "Âm thanh: phương tiện")
                setStatus("Đang lồng tiếng file local qua âm thanh phương tiện")
            } else if (!ocrMode) {
                // v1.0.40 — OCR is exclusive: do not flash an audio
                // status in an OCR session (the mode branch below
                // sets "OCR: đang chờ chữ…" instead).
                setStatus("Đang thử lấy tiếng trong trang…")
            }
        } else {
            try {
                startCapture()
            } catch (e: Exception) {
                Log.e(TAG, "startCapture failed", e)
                broadcast(TYPE_ERROR, message = "Không thu được tiếng: ${e.message}")
            }
        }
        // v1.0.26 — forced Groq: skip Gemini Live entirely and go
        // straight to the Groq pipeline. switchToGroq sets useGroqOnly,
        // and every path back to Live (watchdog silence/no-output/key
        // rotation, handleLiveError, reconnectLive, scheduleReconnect)
        // is already guarded by useGroqOnly, so Live can never come
        // back mid-session. When the toggle is off, behaviour is
        // exactly v1.0.25: Gemini Live first, Groq as fallback.
        // v1.0.33 — accurate mode wins over force Groq: same text
        // pipeline (useGroqOnly, no Live socket), but Gemini
        // translates first — see GroqFallback geminiFirst. When
        // both toggles are off, behaviour is exactly v1.0.32.
        // v1.0.38 — subtitle mode wins over both: no Live socket
        // (like accurate mode); translation comes from the subtitle
        // text path (geminiFirst). The Groq text pipeline stays
        // armed as the fallback when no subtitle cues arrive.
        // useGroqOnly is set directly (NOT switchToGroq — that
        // errors when the Groq key is missing, but subtitle mode
        // only needs a Gemini key; the Groq key is only for the
        // Whisper fallback). The watchdog's Live branches are all
        // guarded by useGroqOnly, so Live can never come back
        // mid-session.
        // v1.0.39 — OCR mode wins over subtitle mode, accurate
        // mode and forced Groq: no Live socket (like subtitle
        // mode); translation comes from the OCR text path
        // (geminiFirst). useGroqOnly is set directly (NOT
        // switchToGroq — that errors when the Groq key is
        // missing, but OCR only needs a Gemini key; the Groq key
        // is only for the Whisper fallback). The watchdog's Live
        // branches are all guarded by useGroqOnly, so Live can
        // never come back mid-session.
        // v1.0.40 — OCR is EXCLUSIVE: there is NO audio fallback
        // any more. If the frame feed cannot start (no usable
        // token), the session still starts but OCR waits and the
        // audio gate stays closed (startOcrCapture says so on the
        // status line) — the VAD/Whisper pipeline never takes
        // over. If no text is read, the OCR watchdog only puts
        // the status back to "OCR: đang chờ chữ…".
        // v1.0.52 — Hub PC wins over OCR / subtitle / accurate /
        // force-Groq: no Live socket (like subtitle mode); the
        // translation comes from the PC hub (Whisper -> translate
        // -> Edge TTS). useGroqOnly is set directly (NOT
        // switchToGroq — that errors when the Groq key is missing,
        // but Hub PC needs no key at all). The watchdog's Live
        // branches are all guarded by useGroqOnly, so Live can
        // never come back mid-session. setVoiceHoldMs(0): the hub
        // voice must play the moment its segment's turn comes
        // (after speakSegmentNow's own postDelayed hold in tap
        // mode) — the Live-path hold must never delay it twice.
        if (hubPcMode) {
            useGroqOnly = true
            try { voicePlayer?.setVoiceHoldMs(0L) } catch (e: Exception) {
                Log.w(TAG, "setVoiceHoldMs(0) failed", e)
            }
            setStatus("Hub PC: đang nghe… (${Prefs.hubPcUrl(this)})")
        } else if (ocrMode) {
            useGroqOnly = true
            ocrActive = true
            lastOcrTextAtMs = System.currentTimeMillis()
            setStatus("OCR: đang chờ chữ…")
            startOcrCapture()
            mainHandler.postDelayed(ocrWatchdog, 5_000L)
        } else if (subtitleMode) {
            useGroqOnly = true
            subtitleActive = true
            subtitleFallback = false
            lastSubtitleCueAtMs = System.currentTimeMillis()
            setStatus("Phụ đề: đang chờ phụ đề…")
            mainHandler.postDelayed(subtitleWatchdog, 5_000L)
        } else if (accurateMode) {
            switchToGroq("Chế độ dịch chuẩn theo Cài đặt")
            // switchToGroq already set the "Dịch chuẩn" status (or
            // the error status when the Groq key is missing) — do
            // not overwrite it here.
        } else if (forceGroq) {
            switchToGroq("Ép dùng Groq theo Cài đặt")
            if (Prefs.groqKey(this).isNotEmpty()) {
                // switchToGroq already set the error status when the
                // Groq key is missing — do not overwrite it here.
                // v1.0.27 — reading is the device voice in every
                // mode now, so there is no "no Gemini key, voice
                // falls back" branch any more.
                setStatus("Đang dùng Groq (ép theo Cài đặt)")
            }
        } else {
            try {
                connectLive()
            } catch (e: Exception) {
                Log.e(TAG, "connectLive failed", e)
                switchToGroq("Gemini Live lỗi kết nối (${e.message}), chuyển sang dự phòng Groq")
            }
        }
        broadcast(TYPE_STATE, state = STATE_RUNNING)
        // v1.0.5: do NOT duck the original audio here, and do NOT duck
        // it once forever either (the old applyDuckOnce). The duck ticker
        // ducks only while the dubbed voice is really speaking and
        // restores 100% when it goes silent, so the original sound stays
        // audible between dubbed lines. AudioPlaybackCapture records the
        // sound after ducking, so ducking at start would also have
        // starved the VAD (the v1.0.2 lesson).
        mainHandler.postDelayed(watchdog, 10_000L)
        mainHandler.postDelayed(levelTicker, 500L)
        mainHandler.postDelayed(duckTicker, 500L)
    }

    /** Stop the old (projection) capture thread, then restart it on the mic. */
    private fun switchCaptureToMic() {
        if (stopped) return
        // v1.0.49 — OCR is exclusive: never stop the projection
        // feeding OCR to restart capture on the mic. A dead feed
        // is reported by OcrCapture (stall/error status), never
        // silently converted into an audio session.
        if (ocrMode) return
        // v1.0.9 — the mic hears the room, not the film: the delayed
        // background player has no clean source any more. Stop it and
        // bring the direct audio (STREAM_MUSIC) back first, or the user
        // hears nothing at all after the switch.
        try { stopDelayedBackground() } catch (e: Exception) {
            Log.w(TAG, "stopDelayedBackground failed", e)
        }
        captureIsStereo48k = false
        try { mediaProjection?.stop() } catch (_: Exception) { }
        mediaProjection = null
        val oldThread = captureThread
        capturing = false
        Thread({
            try { oldThread?.join(1500) } catch (_: Exception) { }
            if (stopped) return@Thread
            capturing = true
            mainHandler.post {
                if (!stopped) {
                    try { startCapture() } catch (e: Exception) {
                        Log.e(TAG, "mic restart failed", e)
                        broadcast(TYPE_ERROR, message = "Không thu được tiếng: ${e.message}")
                    }
                }
            }
        }, "DubLive-SwitchMic").start()
    }

    private fun connectLive() {
        // v1.0.26 — belt and braces: forced-Groq mode must never open a
        // Live socket, even if a future caller reaches here (the start
        // branch already skips connectLive, and reconnectLive /
        // handleLiveError / watchdog are all guarded by useGroqOnly).
        // v1.0.33 — same for accurate mode: it runs on the text
        // pipeline only, Live must never come back mid-session.
        // v1.0.40 — same for OCR mode: OCR is the ONLY translation
        // source, Live must never open (useGroqOnly is already true
        // in an OCR session, but this stops a direct call too).
        // v1.0.52 — same for Hub PC mode: the PC hub is the ONLY
        // translation source.
        if (Prefs.forceGroqEnabled(this) || Prefs.accurateModeEnabled(this) || Prefs.ocrModeEnabled(this) || Prefs.hubPcModeEnabled(this)) {
            Log.w(TAG, "connectLive blocked: force Groq / accurate / OCR / Hub PC mode is ON")
            return
        }
        val keys = Prefs.geminiKeys(this)
        if (keys.isEmpty()) return
        val key = keys[keyIndex % keys.size]
        val model = GeminiLiveClient.LIVE_MODELS[modelIndex % GeminiLiveClient.LIVE_MODELS.size]
        try { liveClient?.close() } catch (_: Exception) { }
        liveConnected = false
        reconnectPending = false
        lastLiveAttemptAtMs = System.currentTimeMillis()
        liveConnectAtMs = lastLiveAttemptAtMs
        // v1.0.56 — Live path: D is steered by the ALAD segment-lag
        // EMA only (tracker still measures for the HUD).
        try { tracker?.aladSteering = true } catch (_: Exception) { }
        setStatus("Đang nối Gemini Live… ($model)")
        Log.i(TAG, "Connecting Live: model=$model key=${keyIndex % keys.size + 1}")
        // v1.0.4 generation: this attempt's id. Every callback below
        // returns immediately when its generation is no longer current —
        // a stale socket's late onClosed/onError/onMessage must never
        // touch the live state or kill the new socket. (Together with the
        // client's own socket-identity check this is the ALDA guard
        // DubLive was missing; the old closingForReconnect flag is gone.)
        val gen = liveGeneration.incrementAndGet()
        val isCurrent: () -> Boolean = { gen == liveGeneration.get() }
        val client = try {
            GeminiLiveClient(
                apiKey = key,
                voiceName = Prefs.voiceName(this),
                sourceLang = Prefs.sourceLang(this),
                wholeSentence = Prefs.wholeSentence(this),
                // v1.0.31 — dub sentence length vs the original
                // (Settings, default ~0.85x); fed into the Live
                // setup prompt (GeminiLiveClient).
                dubLengthRatio = Prefs.dubLengthRatio(this),
                listener = object : GeminiLiveClient.Listener {
                    override fun onConnected() {
                        if (!isCurrent()) return
                        liveConnected = true
                        reconnects = 0
                        reconnectPending = false
                        // This combination works: its failure count resets.
                        comboFailures.remove(comboKey())
                        Log.i(TAG, "Gemini Live connected (key ${keyIndex % keys.size + 1}, model=$model)")
                        setStatus("Đã nối, đang nghe…")
                        // v1.0.9 — fresh burst pairing after (re)connect:
                        // the detector restarts (the next chunk is a
                        // burst start and samples at once); the EMA and
                        // D are kept, so the delay does not jump.
                        try { tracker?.resetForReconnect() } catch (_: Exception) { }
                        flushPendingAudio()
                    }

                    override fun onAudioChunk(pcm24k: ByteArray) {
                        if (!isCurrent()) return
                        lastOutputAtMs = System.currentTimeMillis()
                        audioPlayedThisTurn = true
                        // v1.0.14 — continuous slice measurement +
                        // ALDA voice hold (FIX32/FIX33). The hold
                        // still comes from the burst start (hold = D −
                        // latency of that burst), but the MEASUREMENT
                        // is now anchored on turn boundaries: every
                        // 500 ms of arriving dub (24 kHz PCM: ms =
                        // bytes / 48) pairs against the speech slice
                        // at (anchor + paired dub × ratio) — the dub
                        // is ~1.3x the source, so positional FIFO
                        // pairing pinned every sample at the floor
                        // (the 05:08 report: D frozen at 3.4 s, 1421
                        // deferrals) — and every 4 s the window
                        // median feeds the EMA, so D moves even when
                        // neither the speech nor the dub ever pauses.
                        // turnComplete / burst re-anchor exactly
                        // (see DubDelayTracker). While the video delay
                        // is off (site fullscreen / delay toggle) the
                        // hold is 0: the picture is live, so the voice
                        // plays at once.
                        val nowMs = System.currentTimeMillis()
                        val rawHold = try {
                            tracker?.onDubAudioArrival(
                                nowMs,
                                (pcm24k.size / 48).toLong(),
                                firstAudioSentAtMs
                            ) ?: 0L
                        } catch (e: Exception) {
                            Log.w(TAG, "voice hold failed", e)
                            0L
                        }
                        // v1.0.22 (V-c) — the tail valve's drop
                        // signal: rawHold < 0 means "discard this
                        // chunk" (the sim drops whole chunks after
                        // on_dub ran, so it still counted in
                        // cumDubMs/pairing). The signal must survive
                        // the delayEnabled mapping (a drop is a drop
                        // even with the video delay off), so it is
                        // tested BEFORE the maxOf(…, 0).
                        val dropChunk = rawHold < 0L
                        // v1.0.56 — ALAD lag steering + one-time hold.
                        // Voice chunks only (peak >= 16; silence padding
                        // proves nothing). Burst start (500 ms gap) ->
                        // segment-lag sample -> EMA -> D (step <= 750 ms,
                        // deadband 250 ms). First voice chunk seeds
                        // (cap 3 s, step capped) and is held once by
                        // (D - first latency); every later chunk plays
                        // on arrival — the picture carries the delay.
                        var aladHoldMs: Long? = null
                        try {
                            var peak = 0
                            var bi = 0
                            while (bi + 1 < pcm24k.size) {
                                val smp = ((pcm24k[bi + 1].toInt() shl 8) or
                                    (pcm24k[bi].toInt() and 0xFF)).toShort().toInt()
                                val a = if (smp < 0) -smp else smp
                                if (a > peak) peak = a
                                bi += 2
                            }
                            if (peak >= VOICE_CHUNK_PEAK) {
                                val isBurstStart = aladBurstDetector.onChunk(nowMs)
                                val burstLatency =
                                    if (isBurstStart) LagTracker.burstOnsetAgeMs(nowMs) else -1L
                                if (isBurstStart) {
                                    LagLog.countBurst(burstLatency)
                                    LagLog.event(
                                        "VOICE_BURST",
                                        "utterance_start_age_ms=$burstLatency"
                                    )
                                }
                                if (!aladSeeded && firstAudioSentAtMs > 0L) {
                                    aladSeeded = true
                                    val elapsed = (nowMs - firstAudioSentAtMs)
                                        .coerceIn(0L, 18000L)
                                    val seedSample = elapsed.coerceAtMost(AladLatencyEma.MAX_SEED_MS)
                                    aladEma.seed(seedSample)
                                    val currentDelay = tracker?.currentDelayMs ?: 5000L
                                    val adaptiveDelay = (seedSample + 1000L)
                                        .coerceIn(1500L, 20000L)
                                        .coerceIn(
                                            currentDelay - AladLatencyEma.MAX_STEP_MS,
                                            currentDelay + AladLatencyEma.MAX_STEP_MS
                                        )
                                    LagLog.event(
                                        "DELAY_CHANGE",
                                        "old_ms=$currentDelay new_ms=$adaptiveDelay sample_ms=$elapsed seed_capped_ms=$seedSample seed=1"
                                    )
                                    tracker?.applyAladDelay(adaptiveDelay)
                                }
                                if (isBurstStart && burstLatency in 0L..20000L) {
                                    val current = tracker?.currentDelayMs ?: 5000L
                                    val updated = aladEma.sample(burstLatency, current)
                                    aladAutoDelaySamples++
                                    if (updated != null) {
                                        tracker?.applyAladDelay(updated.toLong())
                                        LagLog.event(
                                            "DELAY_CHANGE",
                                            "old_ms=$current new_ms=$updated sample_ms=$burstLatency ema_ms=${aladEma.ema()} src=segment"
                                        )
                                    }
                                    LagLog.countAutoDelay(burstLatency)
                                    LagLog.event(
                                        "AUTO_DELAY",
                                        "sample_ms=$burstLatency src=segment ema_ms=${aladEma.ema()} delay_ms=${updated ?: current}"
                                    )
                                }
                                aladHoldMs = if (!aladFirstVoiceSeen) {
                                    aladFirstVoiceSeen = true
                                    val elapsed = if (firstAudioSentAtMs > 0L)
                                        (nowMs - firstAudioSentAtMs).coerceAtLeast(0L) else 0L
                                    ((tracker?.currentDelayMs ?: 0L) - elapsed)
                                        .coerceAtLeast(0L)
                                } else {
                                    0L
                                }
                                tracker?.setExternalHold(aladHoldMs ?: 0L)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "ALAD lag steering failed", e)
                            aladHoldMs = null
                        }
                        // v1.0.34 — fix #1: no hold in CAPTURE / MIC
                        // (see holdApplies): the picture is live in
                        // another app, so the voice plays on arrival.
                        val holdMs = if (holdApplies()) {
                            aladHoldMs ?: maxOf(rawHold, 0L)
                        } else 0L
                        if (!dropChunk) {
                            try { voicePlayer?.setVoiceHoldMs(holdMs) } catch (e: Exception) {
                                Log.w(TAG, "setVoiceHoldMs failed", e)
                            }
                        }
                        // v1.0.17 — a new burst started (the tracker
                        // bumped its seq): note it to the VoicePlayer
                        // BEFORE this first chunk is enqueued, so the
                        // player thread measures this burst's real
                        // play start (pipeline + closed-loop sync).
                        // v1.0.22 (V-c) — on a DROP the note is
                        // SKIPPED, not noted with hold 0: the
                        // player's pipeline is play − (arrival +
                        // hold), so a note with the dropped chunk's
                        // arrival and hold 0 would overstate the
                        // pipeline by the whole hold (~1 s) and
                        // poison the pipeline EMA -> D. The
                        // seq != lastNotedBurstSeq guard below
                        // notes the burst on the first RENDERED
                        // chunk instead, with that chunk's own
                        // arrival/hold — the true due wall of the
                        // first rendered frame.
                        if (!dropChunk) {
                            try {
                                val seq = tracker?.lastBurstSeq ?: 0L
                                if (seq != 0L && seq != lastNotedBurstSeq) {
                                    lastNotedBurstSeq = seq
                                    voicePlayer?.noteBurstStart(seq, nowMs, holdMs)
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "noteBurstStart failed", e)
                            }
                            try { voicePlayer?.playAudio(pcm24k) } catch (e: Exception) {
                                Log.w(TAG, "playAudio failed", e)
                            }
                        }
                    }

                    override fun onTranslatedText(text: String, isFinal: Boolean) {
                        if (!isCurrent()) return
                        lastOutputAtMs = System.currentTimeMillis()
                        try {
                            LagLog.countOut()
                            LagTracker.onOut(lastOutputAtMs)
                            LagLog.event("OUT", text)
                        } catch (_: Exception) { }
                        pendingText.append(text)
                        showSubtitle(pendingText.toString())
                        // v1.0.21 (21b) — FALLBACK tx-out: when the
                        // server never sends output transcription,
                        // the model-turn text groups stand in for
                        // it (the tx anchor fires on the first text
                        // fragment of a burst; the tracker guards
                        // against applying twice to one burst).
                        // Once real output transcription has been
                        // seen, this path stays off so a burst is
                        // never anchored twice from two sources.
                        if (!txOutSeen) {
                            try {
                                val seq = tracker?.lastBurstSeq ?: 0L
                                if (seq != 0L) {
                                    val nowMs = System.currentTimeMillis()
                                    tracker?.noteTxOutFragment(seq, nowMs)
                                    tracker?.applyTxAnchor(nowMs, seq)
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "tx anchor (text fallback) failed", e)
                            }
                        }
                    }

                    override fun onOutputTranscription(text: String) {
                        if (!isCurrent()) return
                        try {
                            LagLog.countOut()
                            LagTracker.onOut(System.currentTimeMillis())
                            LagLog.event("OUT", text)
                        } catch (_: Exception) { }
                        // v1.0.21 (21b) — a translated sentence for
                        // the current burst: the tx anchor applies
                        // post-hoc (the burst is confirmed to be a
                        // real translation). The tracker dedups
                        // (one application per burst).
                        txOutSeen = true
                        try {
                            val seq = tracker?.lastBurstSeq ?: 0L
                            if (seq != 0L) {
                                val nowMs = System.currentTimeMillis()
                                tracker?.noteTxOutFragment(seq, nowMs)
                                tracker?.applyTxAnchor(nowMs, seq)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "tx anchor failed", e)
                        }
                    }

                    override fun onTurnComplete() {
                        if (!isCurrent()) return
                        // v1.0.14 — the server finished a turn: the
                        // tracker pairs it against the VAD turn
                        // markers, feeds the boundary sample and
                        // re-anchors exactly. audioPlayedThisTurn
                        // gates it: a noise-only turn with no dub
                        // must not re-anchor (its dub position never
                        // advanced for this turn). Read before the
                        // reset at the end of this method.
                        try {
                            tracker?.onDubTurnComplete(
                                System.currentTimeMillis(),
                                audioPlayedThisTurn
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "tracker turnComplete failed", e)
                        }
                        val text = pendingText.toString().trim()
                        pendingText.clear()
                        if (!SpeechFilter.isMeaningful(text)) {
                            // Noise-only turn: hide the subtitle at once
                            // and cancel its 6 s auto-hide timer.
                            subtitleGen++
                            broadcast(TYPE_SUBTITLE, text = "")
                        } else if (!audioPlayedThisTurn) {
                            // Model returned text but no audio: read it with TTS.
                            // v1.0.9 — same hold as the Live voice: the
                            // sentence speaks at (utterance start + D),
                            // or at once when that moment already passed
                            // (lagMs feeds the TTS catch-up speed).
                            // The subtitle already streamed with its own
                            // hold, so only the speech is scheduled here.
                            val targetMs = lastUtteranceStartMs +
                                (tracker?.currentDelayMs ?: 0L)
                            val nowMs = System.currentTimeMillis()
                            val waitMs = if (holdApplies()) {
                                // v1.0.34 — fix #1: no wait in CAPTURE /
                                // MIC (see holdApplies) — the TTS read
                                // speaks on arrival like the Live voice.
                                (targetMs - nowMs).coerceAtLeast(0L)
                            } else {
                                0L
                            }
                            val lagMs = (nowMs - targetMs).coerceAtLeast(0L)
                            // v1.0.29 — same turn context as the Groq
                            // path: the text arrived now, so the
                            // arrival latency is (now − utterance
                            // start); the read reports its start/end
                            // lateness against (utterance start/end
                            // + D) at onStart/onDone.
                            val liveArrivalLatencyMs =
                                (nowMs - lastUtteranceStartMs).coerceAtLeast(0L)
                            val liveUttStart = lastUtteranceStartMs
                            val liveUttEnd = lastUtteranceEndMs
                            // v1.0.27 — record the translation outcome
                            // for the "Dịch: …" diag line; a success
                            // clears the sticky error.
                            lastTranslatedText = text
                            lastTranslatedAtMs = System.currentTimeMillis()
                            lastTranslateError = null
                            val run = Runnable {
                                try {
                                    voicePlayer?.speakText(
                                        text, lagMs, liveUttStart, liveUttEnd,
                                        liveArrivalLatencyMs
                                    )
                                    lastReadAtMs = System.currentTimeMillis()
                                } catch (e: Exception) {
                                    Log.w(TAG, "speakText failed", e)
                                }
                            }
                            if (waitMs > 0L) mainHandler.postDelayed(run, waitMs)
                            else mainHandler.post(run)
                        }
                        audioPlayedThisTurn = false
                        try { voicePlayer?.resetTurnFlag() } catch (_: Exception) { }
                    }

                    override fun onInputText(text: String) {
                        if (!isCurrent()) return
                        // v1.0.56 — ALAD IN anchor + in-stall liveness.
                        lastInTxAtMs = System.currentTimeMillis()
                        inStallAttempts = 0
                        try {
                            LagLog.countIn()
                            LagTracker.onIn(lastInTxAtMs)
                            LagLog.event("IN", text)
                        } catch (_: Exception) { }
                        Log.i(TAG, "Heard (source): $text")
                        // v1.0.21 (21b) — an input-transcription
                        // fragment arrived during a line: the
                        // tracker groups it into a tx sentence
                        // (for the tx anchor's line-start estimate)
                        // and calibrates the asrLag from it.
                        try {
                            tracker?.noteTxInFragment(System.currentTimeMillis())
                        } catch (e: Exception) {
                            Log.w(TAG, "tx in-fragment failed", e)
                        }
                    }

                    override fun onError(message: String) {
                        if (!isCurrent()) return
                        Log.w(TAG, "Live error: $message")
                        if (capturing && !useGroqOnly) handleLiveError(message)
                    }

                    override fun onClosed(code: Int, reason: String) {
                        if (!isCurrent()) return
                        liveConnected = false
                        // v1.0.4: a close of the CURRENT socket is a real
                        // failure — but carry the code + reason so the
                        // history can tell 1000/1006/1011 apart. (A close
                        // of an OLD socket never reaches here: the
                        // generation guard above drops it, and the client
                        // drops it by socket identity too.)
                        if (capturing && !useGroqOnly && !reconnectPending) {
                            handleLiveError(
                                "Live tự ngắt (mã $code: ${reason.ifBlank { "không rõ lý do" }})"
                            )
                        }
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "GeminiLiveClient creation failed", e)
            handleLiveError("Gemini Live lỗi (${e.message})")
            return
        }
        liveClient = client
        try {
            client.connect(model)
        } catch (e: Exception) {
            Log.e(TAG, "GeminiLiveClient.connect failed", e)
            handleLiveError("Gemini Live lỗi kết nối (${e.message})")
        }
    }

    /**
     * v1.0.4 — per-combination retry + error history.
     *
     * Retry policy: a (model, key) combination is retried ONCE on the
     * same combination before advancing — a one-off server hiccup must
     * not burn a model/key. Only after 2 consecutive failures on the
     * same combination does the order advance (same model, next key
     * first, then next model, key 1 — a key/quota error is the common
     * case for a model known to work). The decision is driven by the
     * per-combination counts in [comboFailures]; the shared [reconnects]
     * counter is only a safety cap (6 combos x 2 attempts).
     *
     * Every failure is also recorded FULL (never truncated to 90 chars)
     * in [liveErrorHistory] with time, model and key number, and pushed
     * to the UI — v1.0.3 only ever showed the LAST error on the status
     * line, so the first failure (translate-preview key 1) was invisible
     * and the cause could not be diagnosed.
     *
     * v1.0.31 — reconnect backoff (stutter cause #5): the wait is
     * 2 s → 4 s → 8 s (capped) instead of a fixed 2 s, so a
     * flapping socket does not hammer the server, and the HUD
     * shows "Đang nối lại Live (lần n) sau Xs". The retry
     * decision itself moved to [proceedLiveReconnect].
     *
     * NOTE on "don't tear the session down on a passing error":
     * every source that reaches here is already terminal for the
     * session — onFailure/onClosed (the socket is dead) or an
     * in-band server error (the session was rejected for this
     * model/key) — so no wait-for-recovery applies here. The
     * confirm-before-reconnect lives in the WATCHDOG instead:
     * it is the only place that tore a session down on
     * suspicion (silence), and it now only reconnects on
     * speech-sent-with-no-answer or a socket that is actually
     * disconnected. The partial dub audio already generated
     * survives every reconnect: VoicePlayer and its hold queue
     * are never stopped, and the pre-connect audio buffer
     * drains paced (2 blocks/tick) onto the new socket.
     */
    private fun handleLiveError(message: String) {
        if (!capturing || useGroqOnly || reconnectPending) return
        reconnectPending = true
        val failedModel = GeminiLiveClient.shortModelName(currentLiveModel())
        recordLiveError(message)
        val keyNote =
            if (GeminiLiveClient.isKeyError(message)) " (lỗi key/hạn mức?)" else ""
        setStatus("Lỗi Live [$failedModel]: ${shortError(message)}")
        Log.w(TAG, "Live error on $failedModel key ${keyIndex + 1}$keyNote: $message")
        val combo = comboKey()
        val fails = (comboFailures[combo] ?: 0) + 1
        comboFailures[combo] = fails
        proceedLiveReconnect(failedModel, message)
    }

    /** v1.0.31 — the retry decision of [handleLiveError]: retry
     * the same (model, key) once, then advance, then fall to
     * Groq. The reconnect wait backs off 2 s → 4 s → 8 s
     * (capped) — [reconnects] was already incremented when the
     * backoff is computed. */
    private fun proceedLiveReconnect(failedModel: String, message: String) {
        val fails = comboFailures[comboKey()] ?: 1
        if (fails < 2 && reconnects < MAX_RECONNECTS) {
            reconnects++
            Log.w(TAG, "Live error, retrying SAME combo ($reconnects/$MAX_RECONNECTS): $failedModel key ${keyIndex + 1} (failure $fails/2)")
            scheduleReconnect(reconnectBackoffMs())
        } else if (reconnects < MAX_RECONNECTS && advanceAttempt()) {
            reconnects++
            val nextModel = GeminiLiveClient.shortModelName(currentLiveModel())
            Log.w(TAG, "Live error, advancing ($reconnects/$MAX_RECONNECTS) to $nextModel key ${keyIndex + 1}")
            scheduleReconnect(reconnectBackoffMs())
        } else {
            reconnectPending = false
            switchToGroq("Gemini Live lỗi ($message), chuyển sang dự phòng Groq")
        }
    }

    /** v1.0.31 — reconnect backoff (stutter cause #5): 2 s, then
     * 4 s, then 8 s (capped). */
    private fun reconnectBackoffMs(): Long =
        minOf(2000L shl (reconnects - 1).coerceAtLeast(0), 8000L)

    /** "modelIndex:keyIndex" — key for [comboFailures]. */
    private fun comboKey(): String = "$modelIndex:$keyIndex"

    /** Record one Live failure (full message) into the 8-entry history
     * and push the whole history to the UI for the "Xem lỗi Live" dialog. */
    private fun recordLiveError(message: String) {
        val entry = LiveErrorEntry(
            System.currentTimeMillis(),
            currentLiveModel(),
            keyIndex + 1,
            message
        )
        liveErrorHistory.addLast(entry)
        while (liveErrorHistory.size > 8) liveErrorHistory.removeFirst()
        broadcastLiveErrors()
    }

    private fun broadcastLiveErrors() {
        broadcast(TYPE_LIVE_ERRORS, message = liveErrorHistoryText())
    }

    private fun liveErrorHistoryText(): String {
        if (liveErrorHistory.isEmpty()) return ""
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return liveErrorHistory.joinToString("\n") { e ->
            "${fmt.format(java.util.Date(e.timeMs))} · [${GeminiLiveClient.shortModelName(e.model)}] key ${e.keyNo} · ${e.message}"
        }
    }

    /** Model the current connection attempt uses. */
    private fun currentLiveModel(): String =
        GeminiLiveClient.LIVE_MODELS[modelIndex % GeminiLiveClient.LIVE_MODELS.size]

    /**
     * Move to the next (model, key) combination in the fixed attempt
     * order: same model with the next key first, then the next model
     * with the first key. Returns false when every combination has
     * already been tried.
     */
    private fun advanceAttempt(): Boolean {
        val keyCount = Prefs.geminiKeys(this).size.coerceAtLeast(1)
        return if (keyIndex + 1 < keyCount) {
            keyIndex++
            true
        } else if (modelIndex + 1 < GeminiLiveClient.LIVE_MODELS.size) {
            keyIndex = 0
            modelIndex++
            true
        } else {
            false
        }
    }

    /** v1.0.31 — the HUD shows the reconnect countdown
     * ("Đang nối lại Live (lần n/12) sau Xs…") so a reconnect
     * wait is visible instead of a stale error line. */
    private fun scheduleReconnect(delayMs: Long) {
        setStatus("Đang nối lại Live (lần $reconnects/$MAX_RECONNECTS) sau ${delayMs / 1000} giây…")
        mainHandler.postDelayed({
            reconnectPending = false
            if (capturing && !useGroqOnly && !stopped) reconnectLive()
        }, delayMs)
    }

    private fun shortError(message: String): String {
        val m = message.trim()
        return if (m.length > 90) m.substring(0, 90) + "…" else m
    }

    /** Keep the last status line and push it to the UI (persistent). */
    private fun setStatus(text: String) {
        if (text == lastStatus) return
        lastStatus = text
        broadcast(TYPE_STATUS, message = text)
    }

    /**
     * v1.0.5 — subtitle trim + auto-hide. The translate-preview model
     * streams continuously and rarely sends turnComplete, so the old
     * code appended every fragment into pendingText and broadcast the
     * WHOLE text: it grew without bound and the user screenshot showed
     * one giant block covering the whole video. Now only the last 1–2
     * sentences are shown (max ~120 chars; if the text is over 200
     * chars only the last 120 are kept), and the subtitle hides itself
     * 6 s after the last fragment so it never lingers. A new subtitle
     * bumps [subtitleGen], so a stale timer cannot hide a newer one.
     */
    /**
     * v1.0.9 — subtitle hold (ALDA rule: the subtitle shows when the
     * voice STARTS PLAYING, not when the text arrives). The display
     * is delayed by [holdMs] — the current burst hold by default, or
     * an explicit wait (Groq path: the same wait the TTS speech is
     * scheduled with, so subtitle and voice start together).
     * Each fragment posts its OWN runnable (no cancellation): during
     * continuous speech a newer fragment must not keep pushing the
     * display back forever. Each runnable shows the text as of ITS
     * fragment; the 6 s auto-hide timer starts at display time and
     * only the latest generation may hide it.
     */
    private fun showSubtitle(fullText: String, holdMs: Long? = null) {
        val shown = trimSubtitle(fullText)
        subtitleGen++
        val gen = subtitleGen
        val hold = holdMs ?: try { tracker?.currentHoldMs ?: 0L } catch (_: Exception) { 0L }
        val r = Runnable {
            broadcast(TYPE_SUBTITLE, text = shown)
            mainHandler.postDelayed({
                if (gen == subtitleGen && capturing) {
                    broadcast(TYPE_SUBTITLE, text = "")
                }
            }, 6000L)
        }
        if (hold > 0L) mainHandler.postDelayed(r, hold) else mainHandler.post(r)
    }

    private fun trimSubtitle(full: String): String {
        val t = full.trim()
        if (t.length <= 120) return t
        // Split into sentences, keeping the terminator with its sentence.
        val sentences = t.split(Regex("(?<=[.?!…。！？])\\s*|\\n+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val tail = if (sentences.size >= 2) {
            sentences.takeLast(2).joinToString(" ")
        } else {
            t
        }
        if (tail.length <= 120) return tail
        // Still too long: keep the last 120 chars, dropping a cut word.
        val cut = tail.takeLast(120).trimStart()
        val firstSpace = cut.indexOf(' ')
        return if (firstSpace in 1..20) cut.substring(firstSpace + 1) else cut
    }

    /** Queue audio spoken while Live is still connecting (max ~6 s,
     * ALDA FIX36). Flushed paced (2 blocks/tick) on setupComplete. */
    private fun bufferAudio(bytes: ByteArray) {
        synchronized(pendingChunks) {
            pendingChunks.addLast(bytes)
            pendingBytes += bytes.size
            while (pendingBytes > PRECONNECT_MAX_BYTES && pendingChunks.isNotEmpty()) {
                pendingBytes -= pendingChunks.removeFirst().size
            }
        }
    }

    /** Queue buffered pre-connect audio now that Live is connected.
     * v1.0.4 — ALDA FIX36: the backlog is ENQUEUED into the client's
     * send queue and drains 2 blocks per tick (2x real-time); it is
     * NEVER blasted onto the socket in one loop. v1.0.3 sent the whole
     * ~10 s buffer at once on setupComplete, flooding the socket queue
     * past the 64 KB congestion drop — a plausible trigger for the server
     * closing the session right after connect. The remaining backlog
     * drains through the normal sendAudio ticks as speech continues. */
    private fun flushPendingAudio() {
        val chunks: List<ByteArray>
        synchronized(pendingChunks) {
            chunks = pendingChunks.toList()
            pendingChunks.clear()
            pendingBytes = 0
        }
        if (chunks.isEmpty()) return
        Log.i(TAG, "Queueing ${chunks.size} buffered audio chunks to Live (paced drain)")
        val client = liveClient ?: return
        try {
            for (bytes in chunks) client.queueAudio(bytes)
            client.drainPending(2)
            // v1.0.31 — this buffered speech WAS handed to the new
            // socket: it counts as "speech sent" for the
            // watchdog's confirm-before-reconnect.
            lastSpeechSentAtMs = System.currentTimeMillis()
        } catch (e: Exception) {
            Log.w(TAG, "flush queueAudio failed", e)
        }
    }

    private fun rotateKey() {
        val keys = Prefs.geminiKeys(this)
        if (keys.size < 2) {
            // v1.0.56 — one key: still reconnect a fresh session
            // (ALAD rotation; a free key session dies silently after
            // ~5 min). Was: re-arm the timer and keep the dead
            // session — a "rất lâu mới vô dịch" cause.
            rotateAtMs = System.currentTimeMillis() + KEY_ROTATE_MS
            Log.i(TAG, "Rotating: single key, fresh Live session")
            reconnectLive()
            return
        }
        keyIndex = (keyIndex + 1) % keys.size
        rotateAtMs = System.currentTimeMillis() + KEY_ROTATE_MS
        Log.i(TAG, "Rotating to Gemini key ${keyIndex + 1}")
        reconnectLive()
    }

    private fun reconnectLive() {
        if (!capturing || useGroqOnly) return
        // v1.0.4: no closingForReconnect flag — close() is async and the
        // flag was racy (see liveGeneration). The old socket's late
        // onClosed is dropped by the generation guard in connectLive().
        try { liveClient?.close() } catch (_: Exception) { }
        try { connectLive() } catch (e: Exception) {
            Log.e(TAG, "reconnectLive failed", e)
        }
    }

    private fun switchToGroq(reason: String) {
        if (useGroqOnly) return
        useGroqOnly = true
        // v1.0.56 — text pipeline: tracker steering resumes.
        try { tracker?.aladSteering = false } catch (_: Exception) { }
        LagLog.event("DISCONNECT", "reason=switch_to_groq")
        try { liveClient?.close() } catch (_: Exception) { }
        // v1.0.3: the Groq pipeline object was built once in startDub with
        // the key as it was then. If the user typed the Groq key while the
        // service was already running, the old object still holds an empty
        // key and every utterance fails with "chưa có key Groq" even though
        // Settings already has the key. Rebuild it here with the CURRENT
        // key (and Gemini key) so the fallback works right away.
        try {
            // v1.0.35 — fix #4: pass both Gemini keys (was
            // firstOrNull() — key 2 was never tried by the text path).
            // v1.0.50 — pass the DeepSeek key too (deepseek-chat
            // fallback tier after Gemini 429).
            groq = GroqFallback(
                Prefs.groqKey(this),
                Prefs.geminiKeys(this),
                Prefs.sourceLang(this),
                Prefs.deepseekKey(this)
            )
        } catch (e: Exception) {
            Log.w(TAG, "GroqFallback rebuild failed", e)
        }
        broadcast(TYPE_FALLBACK, message = reason)
        if (Prefs.groqKey(this).isEmpty()) {
            setStatus("Lỗi: $reason — chưa có key Groq. Nhập key Groq trong Cài đặt, Dừng lồng tiếng hẳn rồi Bắt đầu lại.")
            broadcast(TYPE_ERROR, message = "Chưa có key Groq dự phòng — nhập key trong Cài đặt rồi Dừng lồng tiếng hẳn và Bắt đầu lại")
        } else {
            // v1.0.33 — the steady-state status names the mode that is
            // actually running, so the user can tell Dịch chuẩn apart
            // from forced Groq / Live fallback at a glance.
            setStatus(if (accurateMode) "Đang dùng Dịch chuẩn (Whisper → Gemini dịch → giọng máy)" else "Đang dùng dự phòng Groq")
        }
    }

    // ================================================================
    // v1.0.38 — "Chế độ phụ đề" (subtitle mode) pipeline.
    // Input: subtitle TEXT from the WebView (SubtitleJs), three
    // sources — textTracks cues (onSubtitleCue), a whole cue list
    // fetched in-page (onSubtitleList: YouTube timedtext /
    // Bilibili subtitle JSON), and the video clock
    // (onSubtitleTime). Translation reuses the existing text path
    // (GroqFallback.translateText, geminiFirst=true — no Whisper,
    // no Live) and speaking reuses the segment queue + VoicePlayer
    // (phone Google TTS), so D is measured through the same
    // noteTtsReadStart/Done path as accurate mode. The D cap (20 s),
    // stretch cap and picture-delay canvas are NOT touched.
    // ================================================================

    /** Display label for a subtitle source ("track" / "YouTube" /
     * "Bilibili" / a track language like "zh"). */
    private fun subtitleSourceLabel(source: String): String = when {
        source.isBlank() -> "phụ đề"
        source.equals("track", ignoreCase = true) -> "track"
        source.equals("YouTube", ignoreCase = true) -> "YouTube"
        source.equals("Bilibili", ignoreCase = true) -> "Bilibili"
        else -> source
    }

    /** v1.0.38 — one cue arrived from the video's textTracks. */
    private fun onSubtitleCue(text: String, startSec: Double, endSec: Double, source: String) {
        if (!capturing || !subtitleMode) return
        subtitleEverCued = true
        lastSubtitleCueAtMs = System.currentTimeMillis()
        subtitleCueCount++
        // Switch back from the audio fallback as soon as cues flow again.
        if (subtitleFallback) {
            subtitleFallback = false
            subtitleActive = true
            subtitleSource = source
            setStatus("Phụ đề: ${subtitleSourceLabel(source)}")
            Log.i(TAG, "subtitle: cues resumed, back to subtitle mode (source=$source)")
        }
        if (!subtitleActive) return
        subtitleSource = source
        synchronized(subtitlePending) {
            subtitlePending.add(
                SubtitleCue(text, startSec, endSec, source, System.currentTimeMillis())
            )
        }
        scheduleSubtitleFlush()
    }

    /** v1.0.38 — a whole cue list fetched in-page (YouTube timedtext
     * / Bilibili subtitle JSON). Merged up front into translatable
     * sentences, then scheduled by the video clock. Replaces any
     * previous list (a re-send after a seek-back re-derives the
     * release index from the current video time). */
    private fun onSubtitleList(source: String, json: String) {
        if (!capturing || !subtitleMode) return
        subtitleEverCued = true
        lastSubtitleCueAtMs = System.currentTimeMillis()
        subtitleSource = source
        if (subtitleFallback) {
            subtitleFallback = false
            subtitleActive = true
            setStatus("Phụ đề: ${subtitleSourceLabel(source)}")
            Log.i(TAG, "subtitle: list arrived, back to subtitle mode (source=$source)")
        }
        try {
            val raw = parseSubtitleListJson(json, source)
            if (raw.isEmpty()) return
            val merged = mergeSubtitleCues(raw)
            subtitleFetchedCues.clear()
            subtitleFetchedCues.addAll(merged)
            subtitleFetchedSource = source
            subtitlePreTranslated.clear()
            // Release from the first cue at/after the current video
            // time (a fresh list mid-video must not replay old cues).
            val vt = subtitleVideoTimeSec
            subtitleFetchedIdx = if (vt >= 0.0) {
                val i = subtitleFetchedCues.indexOfFirst { it.startSec >= vt - 0.5 }
                if (i < 0) subtitleFetchedCues.size else i
            } else 0
            subtitleCueCount += merged.size
            Log.i(TAG, "subtitle: list $source, ${raw.size} cues -> ${merged.size} sentences, resume at idx $subtitleFetchedIdx (video $vt)")
            if (subtitleActive) {
                releaseFetchedCues()
                preTranslateFetchedCues()
            }
        } catch (e: Exception) {
            Log.w(TAG, "subtitle: list parse failed ($source)", e)
        }
    }

    /** v1.0.38 — the video clock (every ~0.5 s while it moves) +
     * page info. Drives the fetched-list scheduler and the
     * fallback timing (hasTrack / page source). */
    private fun onSubtitleTime(timeSec: Double, paused: Boolean, hasTrack: Boolean, source: String) {
        if (!capturing || !subtitleMode) return
        subtitleVideoTimeSec = timeSec
        subtitleVideoPaused = paused
        subtitleHasTrack = hasTrack
        lastSubtitleTimeWallMs = System.currentTimeMillis()
        if (source.isNotBlank()) subtitlePageSource = source
        if (subtitleActive && !subtitleFallback && !paused) {
            releaseFetchedCues()
            preTranslateFetchedCues()
        }
    }

    /** Parse a fetched cue list (JSON array of {text, start, end}). */
    private fun parseSubtitleListJson(json: String, source: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        val arr = JSONArray(json)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val text = o.optString("text").trim()
            if (text.isEmpty()) continue
            val start = o.optDouble("start", 0.0)
            val end = o.optDouble("end", start + 1.0)
            out.add(SubtitleCue(text, start, end, source))
        }
        out.sortBy { it.startSec }
        return out
    }

    /** Merge nearby cues into translatable sentences: a new group
     * starts when the gap from the previous cue's end exceeds 1.5 s,
     * or the group's span exceeds ~7.5 s, or its text exceeds
     * ~40 chars. Within a group the texts are joined with a space
     * (harmless in Chinese, correct in Latin scripts). The merged
     * sentence keeps the FIRST cue's arrival wall time (the
     * segment hold target). */
    private fun mergeSubtitleCues(cues: List<SubtitleCue>): List<SubtitleCue> {
        if (cues.isEmpty()) return cues
        val out = ArrayList<SubtitleCue>()
        var groupStart = cues[0]
        var groupText = StringBuilder(cues[0].text)
        var groupEnd = cues[0].endSec
        var groupSource = cues[0].source
        var groupArrival = cues[0].arrivalWallMs
        fun flush() {
            out.add(SubtitleCue(groupText.toString().trim(), groupStart.startSec, groupEnd, groupSource, groupArrival))
        }
        for (i in 1 until cues.size) {
            val c = cues[i]
            val gap = c.startSec - groupEnd
            val span = c.endSec - groupStart.startSec
            val len = groupText.length + 1 + c.text.length
            if (gap > 1.5 || span > 7.5 || len > 40) {
                flush()
                groupStart = c
                groupText = StringBuilder(c.text)
                groupEnd = c.endSec
                groupSource = c.source
                groupArrival = c.arrivalWallMs
            } else {
                groupText.append(' ').append(c.text)
                if (c.endSec > groupEnd) groupEnd = c.endSec
            }
        }
        flush()
        return out
    }

    /** Schedule the merge flush for live textTracks cues (1 s after
     * the first cue of a group; a running timer is not rescheduled,
     * so a group flushes at most 1 s after its first cue). */
    private fun scheduleSubtitleFlush() {
        if (subtitleFlushRunnable != null) return
        val r = Runnable {
            subtitleFlushRunnable = null
            flushSubtitlePending()
        }
        subtitleFlushRunnable = r
        mainHandler.postDelayed(r, 1000L)
    }

    /** Flush the pending live cues as merged sentence(s). */
    private fun flushSubtitlePending() {
        val cues: List<SubtitleCue>
        synchronized(subtitlePending) {
            if (subtitlePending.isEmpty()) return
            cues = subtitlePending.toList()
            subtitlePending.clear()
        }
        if (!capturing || !subtitleMode || !subtitleActive) return
        val merged = mergeSubtitleCues(cues)
        for (sentence in merged) {
            submitSubtitleSentence(sentence)
        }
    }

    /** Release fetched-list cues whose startTime has arrived (video
     * clock): speak the pre-translated text at once (near-zero lag),
     * or translate it now if it was not pre-translated. */
    private fun releaseFetchedCues() {
        if (!capturing || !subtitleMode || !subtitleActive) return
        if (subtitleFetchedCues.isEmpty()) return
        val vt = subtitleVideoTimeSec
        if (vt < 0.0 || subtitleVideoPaused) return
        while (subtitleFetchedIdx < subtitleFetchedCues.size) {
            val cue = subtitleFetchedCues[subtitleFetchedIdx]
            if (cue.startSec > vt + 0.25) break
            val idx = subtitleFetchedIdx
            val pre = subtitlePreTranslated[idx]
            if (pre != null && pre.isEmpty()) {
                // Pre-translation still in flight (""): do not
                // advance and do not submit a duplicate — the next
                // video-clock update (~0.5 s) releases it as soon
                // as the text lands. (A failure removes the key, so
                // the next update submits a fresh translation.)
                break
            }
            subtitleFetchedIdx++
            lastSubtitleCueAtMs = System.currentTimeMillis()
            // Wall time this cue appeared in the original video
            // (the segment hold target = this + D).
            val appearWall = if (lastSubtitleTimeWallMs > 0L) {
                (lastSubtitleTimeWallMs + ((cue.startSec - vt) * 1000).toLong())
                    .coerceAtMost(System.currentTimeMillis())
            } else {
                System.currentTimeMillis()
            }
            if (pre != null) {
                // Pre-translated: speak it now. The seq is taken at
                // release time, in cue order, so the drain keeps the
                // sentences in order even if a later cue translated
                // faster. Arrival latency is 0 (the translation was
                // ready before the cue appeared).
                val (segSeq, segGen) = takeSegmentSeq()
                recordSubtitleTranslation(pre, cue.source)
                enqueueSegment(
                    QueuedSegment(segSeq, segGen, pre, appearWall, appearWall, 0L)
                )
            } else {
                submitSubtitleSentence(cue.copy(arrivalWallMs = appearWall))
            }
        }
    }

    /** Pre-translate the next few fetched cues (starting within the
     * next ~10 s, up to 3 ahead) so the voice is ready when the
     * subtitle appears. Results are stored by index; a failure is
     * silent (the cue is translated on release instead). */
    private fun preTranslateFetchedCues() {
        if (!capturing || !subtitleMode || !subtitleActive) return
        if (subtitleFetchedCues.isEmpty()) return
        val vt = subtitleVideoTimeSec
        if (vt < 0.0 || subtitleVideoPaused) return
        var ahead = 0
        var i = subtitleFetchedIdx
        while (i < subtitleFetchedCues.size && ahead < 3) {
            val cue = subtitleFetchedCues[i]
            if (cue.startSec > vt + 10.0) break
            if (!subtitlePreTranslated.containsKey(i)) {
                // Placeholder ("") = in flight; a real translation
                // replaces it, a failure removes the key.
                subtitlePreTranslated[i] = ""
                val idx = i
                val client = groq ?: return
                client.updateKeys(Prefs.groqKey(this), Prefs.geminiKeys(this), Prefs.deepseekKey(this))
                client.translateText(cue.text, object : GroqFallback.Listener {
                    override fun onTranslated(text: String) { onTranslated(text, "Gemini") }
                    override fun onTranslated(text: String, engine: String) {
                        if (capturing && subtitleMode) {
                            subtitlePreTranslated[idx] = text
                        }
                    }
                    override fun onError(message: String) {
                        subtitlePreTranslated.remove(idx)
                    }
                    override fun onProgress(message: String) {}
                    override fun onGeminiFailed(note: String) {}
                }, geminiFirst = true)
                ahead++
            }
            i++
        }
    }

    /** Submit one subtitle sentence for translation, then speak it
     * via the segment queue (same path as accurate mode: the TTS
     * read feeds the delay tracker, so D is measured). */
    private fun submitSubtitleSentence(cue: SubtitleCue) {
        if (!capturing || !subtitleMode || !subtitleActive) return
        val client = groq ?: return
        client.updateKeys(Prefs.groqKey(this), Prefs.geminiKeys(this), Prefs.deepseekKey(this))
        val (segSeq, segGen) = takeSegmentSeq()
        // uttStart = when this subtitle appeared in the original
        // video (the segment hold target is uttStart + D, so the
        // voice lands on the delayed picture). Live cues carry
        // their arrival wall time; fetched cues get it from the
        // video clock at release time.
        val uttStart = if (cue.arrivalWallMs > 0L) cue.arrivalWallMs else System.currentTimeMillis()
        client.translateText(cue.text, object : GroqFallback.Listener {
            override fun onTranslated(text: String) { onTranslated(text, "Gemini") }
            override fun onTranslated(text: String, engine: String) {
                // The session may have fallen back to the audio path
                // while this translation was in flight — do not speak
                // a stale subtitle over the audio dub. Skip the
                // segment so later ones are not blocked behind it.
                if (!capturing || !subtitleMode || !subtitleActive) {
                    skipSegment(segSeq, segGen)
                    return
                }
                val readyMs = System.currentTimeMillis()
                val arrivalLatencyMs = (readyMs - uttStart).coerceAtLeast(0L)
                subtitleTranslatedCount++
                recordSubtitleTranslation(text, cue.source)
                // uttEnd = translation-ready time (a subtitle has no
                // audio end — the read is a point in time, not a span).
                enqueueSegment(
                    QueuedSegment(segSeq, segGen, text, uttStart, readyMs, arrivalLatencyMs)
                )
            }
            override fun onError(message: String) {
                Log.w(TAG, "subtitle translate failed: $message")
                lastTranslateError = message
                lastTranslateErrorAtMs = System.currentTimeMillis()
                translateErrorCount++
                skipSegment(segSeq, segGen)
            }
            override fun onProgress(message: String) {
                setStatus("Đang dịch phụ đề…")
            }
            override fun onGeminiFailed(note: String) {
                lastGeminiFallbackNote = note
                lastGeminiFallbackAtMs = System.currentTimeMillis()
                setStatus("Dịch phụ đề: $note")
            }
        }, geminiFirst = true)
    }

    /** Record a subtitle translation for the "Dịch: …" diag line
     * and restore the steady subtitle status (a "Đang dịch phụ đề…"
     * progress line must not stick after the sentence is out). */
    private fun recordSubtitleTranslation(text: String, source: String) {
        lastTranslatedText = text
        lastTranslatedAtMs = System.currentTimeMillis()
        lastOutputAtMs = lastTranslatedAtMs
        lastTranslateError = null
        // v1.0.39 — OCR: the steady status is just "OCR" (the
        // recognised Chinese was already shown by onOcrText when
        // the line arrived).
        if (source == "OCR") {
            setStatus("OCR")
            return
        }
        if (subtitleSource.isBlank()) subtitleSource = source
        setStatus("Phụ đề: ${subtitleSourceLabel(subtitleSource.ifBlank { source })}")
    }

    // ================================================================
    // v1.0.39 — "Chế độ đọc chữ từ hình (OCR)" pipeline.
    // OcrCapture reads burned-in subtitle lines from the screen
    // (MediaProjection frames + ML Kit Chinese OCR, bundled model);
    // each NEW line lands here, is translated through the same text
    // path as subtitle mode (GroqFallback.translateText,
    // geminiFirst=true — no Whisper, no Live) and spoken through
    // the segment queue + VoicePlayer, so D is measured through the
    // same noteTtsReadStart/Done path. The Vietnamese translation
    // also shows on the subtitle overlay (TYPE_SUBTITLE, broadcast
    // when the segment speaks — see drainSpeakQueueLocked), exactly
    // like a subtitle-mode sentence. The D cap (20 s), stretch cap
    // and picture-delay canvas are NOT touched.
    // ================================================================

    /** v1.0.43 — the <video> element's rect arrived from the page
     * (TapJs findTopVideo, via MainActivity). It replaces the
     * WebView rect as the OCR frame: the burned-in subtitle lives
     * INSIDE the video, so the band must be measured against the
     * video, not the whole WebView. Ignored outside an OCR
     * session. The lock is dropped (the frame moved). */
    private fun onVideoRect(rect: FloatArray) {
        if (!capturing || !ocrMode) return
        ocrWebRectF = rect
        ocrCapture?.updateRect(rect)
        Log.i(TAG, "ocr: video rect updated: ${rect.joinToString(",")}")
    }

    /** v1.0.44 — the user picked / cleared a manual subtitle region
     * (MainActivity, "Chọn vùng phụ đề" → "Xong" / Settings "Xóa
     * vùng tay chọn"). The saved region is the source of truth for
     * the NEXT session (Prefs); this applies it to the LIVE
     * capture too, so the user sees the effect immediately
     * without restarting the session. A null / invalid extra
     * clears the manual region — OCR returns to the automatic
     * band + adaptive lock. Ignored outside an OCR session. */
    private fun onOcrManualRect(rect: FloatArray?) {
        if (!capturing || !ocrMode) return
        val valid = rect != null && rect.size == 4 && rect[2] > rect[0] && rect[3] > rect[1]
        ocrManualRectF = if (valid) rect else null
        ocrCapture?.setManualRect(ocrManualRectF)
        Log.i(TAG, if (ocrManualRectF == null) "ocr: manual rect cleared (back to auto)" else "ocr: manual rect applied: ${ocrManualRectF!!.joinToString(",")}")
    }

    /** v1.0.51 — "🔍 Tự tìm phụ đề": one-shot auto-detect of the
     * subtitle band on the current frame (see
     * OcrCapture.detectSubtitleRegion). On success the band is saved
     * as the manual region (Prefs + fullscreen flag, exactly like a
     * hand-picked "Xong") and applied to the live capture via
     * onOcrManualRect — no restart needed, no Dừng/Bắt đầu lại. On
     * failure the old region is left untouched and the reason is
     * shown. Ignored outside an OCR session. */
    private fun onOcrAutoDetect(fullscreen: Boolean) {
        val cap = ocrCapture
        if (!capturing || !ocrMode || cap == null) {
            broadcast(TYPE_OCR_REGION_FOUND,
                message = "Chưa có phiên OCR — hãy bấm 'Bắt đầu lồng tiếng' trước, rồi bấm '🔍 Tự tìm phụ đề'.")
            return
        }
        cap.detectSubtitleRegion { rect, error ->
            mainHandler.post {
                if (!capturing || !ocrMode) return@post
                if (rect != null) {
                    Prefs.setOcrManualRect(this, rect)
                    Prefs.setOcrManualRectFullscreen(this, fullscreen)
                    onOcrManualRect(rect)
                    val yt = (rect[1] * 100).toInt()
                    val yb = (rect[3] * 100).toInt()
                    val msg = "Đã tìm thấy phụ đề ở y $yt–$yb% — đang dịch từ vùng này"
                    Log.i(TAG, "ocr auto-detect: region=${rect.joinToString(",")} (y $yt–$yb%)")
                    setStatus(msg)
                    broadcast(TYPE_OCR_REGION_FOUND, message = msg, rect = rect)
                } else {
                    val msg = error ?: "Không tìm thấy chữ Trung trên màn hình — hãy mở video toàn màn hình lúc phụ đề đang hiện rồi bấm lại."
                    Log.i(TAG, "ocr auto-detect: not found ($msg)")
                    setStatus(msg)
                    broadcast(TYPE_OCR_REGION_FOUND, message = msg)
                }
            }
        }
    }

    /** Start the OCR frame feed. Requires a MediaProjection token
     * (mediaProjection != null).
     * v1.0.40 — OCR is EXCLUSIVE: on failure (no token / the
     * VirtualDisplay or recognizer cannot start) there is NO
     * fallback to the audio path. ocrActive goes false, the
     * status says OCR cannot capture (so the user knows to stop,
     * restart and allow screen recording), and the audio gate
     * (onSpeechEnd, on ocrMode alone) stays closed — the session
     * translates nothing until OCR works. */
    private fun startOcrCapture() {
        val proj = mediaProjection
        if (proj == null) {
            Log.w(TAG, "ocr: no MediaProjection token, OCR cannot capture (no audio fallback)")
            ocrActive = false
            // v1.0.41 — say WHY, not just that it failed: the reason
            // was recorded by setupMediaProjection (or by startDub
            // when no token arrived at all), so a screenshot shows
            // the failing step (denied dialog vs. system refusal
            // vs. empty token) instead of one generic line.
            val reason = lastProjectionError ?: "chưa có quyền ghi màn hình"
            setStatus("OCR: không lấy được hình ($reason) — Dừng rồi Bắt đầu lại và cho phép ghi màn hình")
            return
        }
        try {
            val dm = resources.displayMetrics
            val cap = OcrCapture(
                projection = proj,
                densityDpi = dm.densityDpi,
                screenW = dm.widthPixels,
                screenH = dm.heightPixels,
                webRectF = ocrWebRectF,
                // v1.0.44 — the hand-picked region (null = automatic
                // band + adaptive lock). Read from Prefs at session
                // start; replaceable mid-session via
                // ACTION_OCR_MANUAL_RECT.
                manualRectF = ocrManualRectF,
                // OcrCapture calls back from its own HandlerThread;
                // hop onto the service main thread so all OCR state
                // mutates in one place (like the subtitle intents).
                onText = { text -> mainHandler.post { onOcrText(text) } },
                onError = { msg ->
                    Log.w(TAG, "ocr capture error: $msg")
                    mainHandler.post {
                        if (capturing && ocrMode && ocrActive) {
                            ocrActive = false
                            setStatus(msg.ifBlank { "OCR: lỗi đọc hình — Dừng rồi bắt đầu lại" })
                        }
                    }
                },
                // v1.0.41 — the feed is up but no frame arrives:
                // status-only (never kills the feed, frames may
                // still come); the first frame clears the stall.
                onStalled = { msg ->
                    Log.w(TAG, "ocr stalled: $msg")
                    mainHandler.post {
                        if (capturing && ocrMode && ocrActive) {
                            ocrStalled = true
                            ocrStallMsg = msg
                            setStatus(msg)
                        }
                    }
                },
                onFirstFrame = {
                    mainHandler.post {
                        if (ocrStalled) {
                            ocrStalled = false
                            ocrStallMsg = null
                            if (capturing && ocrMode && ocrActive) setStatus("OCR: đang chờ chữ…")
                        }
                    }
                },
                // v1.0.46 — per-poll OCR report (raw lines ML Kit
                // returned vs lines actually emitted): the service
                // turns it into the on-screen diagnosis, so a
                // screenshot says whether OCR reads nothing, reads
                // but filters everything, or reads + emits.
                onPollResult = { raw, emitted ->
                    mainHandler.post { onOcrPollResult(raw, emitted) }
                }
            )
            ocrCapture = cap
            cap.start()
        } catch (e: Exception) {
            Log.e(TAG, "ocr start failed", e)
            ocrActive = false
            // v1.0.41 — include the exception, so the failing step
            // is visible (VirtualDisplay / ImageReader / recognizer).
            val msg = (e.message ?: "").replace(Regex("\\s+"), " ").trim().take(70)
            setStatus("OCR: không khởi động được" + (if (msg.isNotEmpty()) " ($msg)" else "") + " — Dừng rồi bắt đầu lại")
        }
    }

    /** v1.0.39 — one NEW subtitle line read from the screen
     * (OcrCapture already deduped identical text). Shows the
     * recognised Chinese on the status line and submits it for
     * translation. A near-duplicate of the last submitted line
     * (OCR noise: a trailing punctuation mark, one changed
     * character) is skipped so the same line is not spoken
     * twice.
     * v1.0.40 — no fallback to switch back from: OCR is the only
     * source for the whole session, so a line arriving just
     * means OCR is working (ocrActive may be false only if the
     * feed died — then the line is dropped). */
    private fun onOcrText(text: String) {
        if (!capturing || !ocrMode) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        // v1.0.41 — text arrived, so frames are flowing: clear any
        // earlier "no frame" stall (onFirstFrame already does this
        // for the first frame; this is the belt-and-braces copy).
        ocrStalled = false
        ocrStallMsg = null
        ocrEverSeen = true
        lastOcrTextAtMs = System.currentTimeMillis()
        lastOcrText = clean
        ocrTextCount++
        if (!ocrActive) return
        val prev = lastOcrSubmittedText
        if (prev != null && prev.length >= 4 && clean.length >= 4) {
            if (clean.contains(prev) || prev.contains(clean)) {
                Log.i(TAG, "ocr: near-duplicate skipped: $clean (prev: $prev)")
                return
            }
        }
        lastOcrSubmittedText = clean
        setStatus("OCR: $clean")
        submitOcrSentence(clean)
    }

    /** v1.0.46 — one OCR poll's report (raw lines ML Kit returned
     * vs lines actually emitted after the filters). Feeds the
     * on-screen diagnosis: the 60 s rolling windows (raw lines
     * seen / sentences translated) and the last poll's counts.
     * Runs on the service main thread (posted from the OCR
     * thread by startOcrCapture). Never throws (a bug here must
     * not kill the status flow). */
    private fun onOcrPollResult(rawLines: Int, emittedLines: Int) {
        if (!capturing || !ocrMode) return
        try {
            val now = System.currentTimeMillis()
            ocrDiagLastRaw = rawLines
            ocrDiagLastEmitted = emittedLines
            ocrDiagLastPollAtMs = now
            repeat(rawLines.coerceAtLeast(0)) { ocrDiagSeen60.addLast(now) }
            pruneOcrDiag60(now)
        } catch (_: Exception) { }
    }

    /** Drop 60 s window entries older than a minute. */
    private fun pruneOcrDiag60(now: Long) {
        while (ocrDiagSeen60.isNotEmpty() && now - ocrDiagSeen60.first() > 60_000L) ocrDiagSeen60.removeFirst()
        while (ocrDiagTranslated60.isNotEmpty() && now - ocrDiagTranslated60.first() > 60_000L) ocrDiagTranslated60.removeFirst()
    }

    /** Short label for the crop region OCR is using right now
     * (hand-picked screen percentages, or the automatic band). */
    private fun ocrDiagRegionShort(): String {
        val m = ocrManualRectF
        return if (m != null && m.size == 4) {
            "tay ${(m[0] * 100).toInt()}–${(m[2] * 100).toInt()}%×${(m[1] * 100).toInt()}–${(m[3] * 100).toInt()}%"
        } else "tự động"
    }

    /** v1.0.46 — the OCR diagnosis status (used by the watchdog
     * when no text has arrived for >10 s): names what the last
     * poll actually did, so a screenshot answers WHERE the
     * pipeline breaks — "reads nothing" (empty crop / dead
     * recognizer / no subtitle on screen), "reads but filters
     * everything" (crop catches UI text, static filter), or the
     * last raw line when one was seen. The 60 s counts say
     * whether anything at all happened recently. */
    private fun ocrDiagStatusText(): String {
        val now = System.currentTimeMillis()
        pruneOcrDiag60(now)
        val region = ocrDiagRegionShort()
        val counts = "60s: ${ocrDiagSeen60.size} dòng/${ocrDiagTranslated60.size} dịch"
        val lastRaw = lastOcrText?.take(25).orEmpty()
        return when {
            ocrDiagLastPollAtMs == 0L -> "OCR: đang chờ chữ… · vùng: $region · $counts"
            ocrDiagLastRaw == 0 -> "OCR: (không đọc được chữ) · vùng: $region · $counts"
            ocrDiagLastEmitted == 0 -> "OCR: đọc được ${ocrDiagLastRaw} dòng, lọc còn 0 · vùng: $region · $counts"
            lastRaw.isNotEmpty() -> "OCR: đọc “$lastRaw” · vùng: $region · $counts"
            else -> "OCR: đang chờ chữ… · vùng: $region · $counts"
        }
    }

    /** v1.0.39 — submit one OCR line for translation, then speak it
     * via the segment queue (same path as subtitle mode: the TTS
     * read feeds the delay tracker, so D is measured). Mirrors
     * submitSubtitleSentence; kept separate so an OCR bug cannot
     * break the proven subtitle path. */
    private fun submitOcrSentence(text: String) {
        if (!capturing || !ocrMode || !ocrActive) return
        val client = groq ?: return
        client.updateKeys(Prefs.groqKey(this), Prefs.geminiKeys(this), Prefs.deepseekKey(this))
        val (segSeq, segGen) = takeSegmentSeq()
        // uttStart = when this OCR line was read (the segment hold
        // target is uttStart + D, so the voice lands on the delayed
        // picture — the line appeared on screen just before it was
        // read, so the read time is a good stand-in).
        val uttStart = System.currentTimeMillis()
        client.translateText(text, object : GroqFallback.Listener {
            override fun onTranslated(text: String) { onTranslated(text, "Gemini") }
            override fun onTranslated(text: String, engine: String) {
                // v1.0.40 — no audio fallback any more, but the
                // guard stays: if OCR stopped (feed died / session
                // stopped) while this translation was in flight,
                // do not speak a stale OCR line. Skip the segment
                // so later ones are not blocked behind it.
                if (!capturing || !ocrMode || !ocrActive) {
                    skipSegment(segSeq, segGen)
                    return
                }
                val readyMs = System.currentTimeMillis()
                val arrivalLatencyMs = (readyMs - uttStart).coerceAtLeast(0L)
                ocrTranslatedCount++
                // v1.0.46 — 60 s diagnosis window (see
                // ocrDiagStatusText): a successful OCR translation
                // counts here, so the counts say whether anything
                // at all got through recently.
                ocrDiagTranslated60.addLast(readyMs)
                pruneOcrDiag60(readyMs)
                // v1.0.40 — record WHICH engine translated this OCR
                // line (the text paths never set this before, so the
                // "Dịch:" line showed a stale engine). A fresh
                // Gemini success clears the sticky Gemini-failed
                // note; a Groq rescue keeps it (mirrors the audio
                // path, v1.0.35 fix #2).
                lastTranslateEngine = engine
                if (engine == "Gemini") lastGeminiFallbackNote = null
                recordSubtitleTranslation(text, "OCR")
                enqueueSegment(
                    QueuedSegment(segSeq, segGen, text, uttStart, readyMs, arrivalLatencyMs)
                )
            }
            override fun onError(message: String) {
                Log.w(TAG, "ocr translate failed: $message")
                lastTranslateError = message
                lastTranslateErrorAtMs = System.currentTimeMillis()
                translateErrorCount++
                // v1.0.46 — a failed translation used to leave the
                // status stuck at "Đang dịch OCR…" (set by
                // onProgress) with no Vietnamese, no voice and no
                // hint why — the user could not tell a dead key /
                // 429 / no network from "OCR reads nothing". Say
                // the failure out loud (shortened); the watchdog's
                // diagnosis keeps the raw OCR text alongside it.
                val short = message.replace(Regex("\\s+"), " ").trim().take(70)
                setStatus("Dịch OCR lỗi: $short")
                skipSegment(segSeq, segGen)
            }
            override fun onProgress(message: String) {
                // v1.0.46 — name the line being translated: the
                // status then proves OCR read it (vs. a stale
                // "Đang dịch…" from minutes ago with no line).
                setStatus("Đang dịch OCR… · “${text.take(20)}”")
            }
            override fun onGeminiFailed(note: String) {
                lastGeminiFallbackNote = note
                lastGeminiFallbackAtMs = System.currentTimeMillis()
                setStatus("Dịch OCR: $note")
            }
        }, geminiFirst = true)
    }

    private fun minBufferSize(): Int {
        val minBuf = try {
            AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
        } catch (e: Exception) {
            Log.w(TAG, "getMinBufferSize failed", e)
            AudioRecord.ERROR_BAD_VALUE
        }
        return if (minBuf <= 0) 6400 else minBuf
    }

    /** v1.0.9 — min buffer for stereo 48 kHz capture (bytes). */
    private fun minBufferSizeStereo(): Int {
        val minBuf = try {
            AudioRecord.getMinBufferSize(
                STEREO_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
        } catch (e: Exception) {
            Log.w(TAG, "getMinBufferSize (stereo) failed", e)
            AudioRecord.ERROR_BAD_VALUE
        }
        return if (minBuf <= 0) 19200 else minBuf
    }

    /**
     * v1.0.9 — stereo 48 kHz system capture. This is the feed for the
     * delayed original audio: full-quality stereo straight into
     * DelayedBackgroundPlayer, plus a mono 16 kHz downmix for the
     * VAD/Live path. Null when the projection token is unusable
     * (single-app token, OEM block) or the device refuses the format.
     */
    private fun buildPlaybackRecordStereo(minBuf: Int, gameOnly: Boolean = false): AudioRecord? {
        val proj = mediaProjection ?: return null
        return try {
            // v1.0.11 — the capture matching follows the source: a
            // local file plays on USAGE_GAME, so the fallback capture
            // matches GAME only (MEDIA is never an input there); the
            // web fallback keeps MEDIA+GAME as before.
            val configBuilder = AudioPlaybackCaptureConfiguration.Builder(proj)
            if (!gameOnly) {
                configBuilder.addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            }
            configBuilder.addMatchingUsage(AudioAttributes.USAGE_GAME)
            val config = configBuilder.build()
            val record = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(STEREO_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                try { record.release() } catch (_: Exception) { }
                null
            } else {
                record
            }
        } catch (e: Exception) {
            Log.w(TAG, "Stereo AudioPlaybackCapture unavailable", e)
            null
        }
    }

    /** Null when the projection token is unusable (single-app token, OEM block). */
    private fun buildPlaybackRecordMono(minBuf: Int, gameOnly: Boolean = false): AudioRecord? {
        val proj = mediaProjection ?: return null
        return try {
            val configBuilder = AudioPlaybackCaptureConfiguration.Builder(proj)
            if (!gameOnly) {
                configBuilder.addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            }
            configBuilder.addMatchingUsage(AudioAttributes.USAGE_GAME)
            val config = configBuilder.build()
            val record = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                try { record.release() } catch (_: Exception) { }
                null
            } else {
                record
            }
        } catch (e: Exception) {
            Log.w(TAG, "AudioPlaybackCapture unavailable", e)
            null
        }
    }

    /** Null when RECORD_AUDIO is missing or the mic is busy. */
    private fun buildMicRecord(minBuf: Int): AudioRecord? {
        return try {
            val record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .build()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                try { record.release() } catch (_: Exception) { }
                null
            } else {
                record
            }
        } catch (e: Exception) {
            Log.w(TAG, "Mic AudioRecord unavailable", e)
            null
        }
    }

    /**
     * v1.0.11 — extracted from startCapture: the VAD + its listener
     * are shared by the system-capture thread AND the tap feeder
     * thread (WebAudio tap / local tap processor). Returns null on
     * failure (the caller stops the service).
     */
    private fun createVad(): VadDetector? {
        return try {
            val detector = VadDetector(
                // v1.0.5 — threshold from Settings (default 600, ALDA's
                // value) instead of the hard-coded 250.
                // v1.0.8 — this is the START threshold; the VAD derives
                // the hysteresis END threshold (40%) itself.
                startThreshold = vadThreshold,
                listener = object : VadDetector.Listener {
                override fun onSpeechStart(preRollAndHead: ShortArray) {
                    // v1.0.9 — a new source sentence starts: record its
                    // start for the latency sample (burst start −
                    // utterance start) and for the TTS hold target.
                    // The ALDA first-audio seed also starts its clock
                    // here: the first source audio of the session.
                    val now = System.currentTimeMillis()
                    // v1.0.17 — VAD DETECTION LAG: the speaker really
                    // started ~180 ms BEFORE this trigger (the 160 ms
                    // head that triggered the utterance + one 20 ms
                    // frame hop). The marker wall and the utterance
                    // stamps use the TRUE start; the head audio itself
                    // still ends at `now` (its slice wall is a
                    // capture time, not a recognition time).
                    val utteranceWallMs = now - DubDelayTracker.VAD_DETECTION_LAG_MS
                    currentUtteranceStartMs = utteranceWallMs
                    lastUtteranceStartMs = utteranceWallMs
                    if (firstAudioSentAtMs == 0L) firstAudioSentAtMs = utteranceWallMs
                    // v1.0.11 (hotfix) — the 160 ms head that triggered
                    // this utterance is sent to Live (below) but was
                    // NEVER counted as speech time: onSpeechMs is only
                    // called from onSpeechChunk, and the 8 loud frames
                    // that opened the utterance never reach it. Each
                    // utterance therefore undercounted ~160 ms of speech
                    // against the dub (which translates the head), and
                    // the slice queue drained a little every sentence
                    // until it hit zero — then every sample was <500 ms
                    // and dropped (the 22:35 screenshot: 133 dropped,
                    // 0 valid, queue empty, VAD speaking). The head is
                    // exactly the 8 frames (8 x 20 ms) the VAD needed
                    // to trigger; the pre-roll before it is mostly
                    // silence (no dub for it), so only the head counts.
                    // The head audio ended at `now`, so stamping it at
                    // `now` matches the slice end-time convention.
                    // v1.0.14 — the turn starts: the tracker records
                    // the marker (for the turnComplete/burst anchor)
                    // BEFORE the head is counted, so the marker's
                    // audio position is the speech position at the
                    // turn start.
                    try {
                        tracker?.onSpeechTurnStart(utteranceWallMs)
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker turnStart failed", e)
                    }
                    // v1.0.17 — frame check: ask the activity for the
                    // video's currentTime at this (true) turn start,
                    // so the burst-play residual has a marker video
                    // time to compare against.
                    try {
                        val markerSeq = tracker?.lastMarkerSeq ?: 0L
                        if (markerSeq != 0L) {
                            requestVideoTime("marker", markerSeq, utteranceWallMs)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "marker video time request failed", e)
                    }
                    try {
                        val headMs = minOf(160L, (preRollAndHead.size / 16).toLong())
                        tracker?.onSpeechMs(headMs, now)
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker head feed failed", e)
                    }
                    try { voicePlayer?.resetTurnFlag() } catch (_: Exception) { }
                    utteranceBytes.reset()
                    val bytes = shortsToBytes(preRollAndHead)
                    utteranceBytes.write(bytes)
                    // v1.0.35 — fix #1: in accurate mode the LISTEN
                    // phase is Whisper (which runs on Groq), not
                    // "Groq" the translator — the old label made
                    // users think accurate mode still went through
                    // Groq. Name the engine (Whisper); the translate
                    // phase already says "Đang dịch chuẩn
                    // (Whisper → Gemini)…".
                    // v1.0.40 — OCR is exclusive: a VAD turn starting
                    // must never overwrite the OCR status with a
                    // Groq/audio line (the turn is dropped in
                    // onSpeechEnd anyway). The VAD itself keeps
                    // running for the delay tracker.
                    if (!ocrMode) {
                        // v1.0.53 — Hub PC has its own listen line:
                        // useGroqOnly is true in a Hub PC session
                        // (only to keep Live away), so without this
                        // branch the status wrongly read "Đang nghe
                        // bằng Groq…" while the PC was translating.
                        setStatus(if (hubPcMode) "Đang nghe qua Hub PC…" else if (accurateMode) "Đang nghe câu nói (Whisper)…" else if (useGroqOnly) "Đang nghe bằng Groq…" else "Đang nghe câu nói…")
                    }
                    if (liveConnected) {
                        flushPendingAudio()
                        try { liveClient?.sendAudio(bytes) } catch (e: Exception) {
                            Log.w(TAG, "sendAudio failed", e)
                        }
                    } else {
                        // v1.0.2: never throw away speech just because Live
                        // is still connecting — buffer it (max ~10 s) and
                        // flush it the moment onConnected arrives.
                        bufferAudio(bytes)
                    }
                }

                override fun onSpeechChunk(samples: ShortArray) {
                    val bytes = shortsToBytes(samples)
                    utteranceBytes.write(bytes)
                    // v1.0.52 — Hub PC: cap a long monologue at ~12 s
                    // per segment (hubPcMaxBytes = 12*16000*2). A
                    // turn that runs past it is force-cut HERE:
                    // the accumulated part is submitted as one
                    // segment now, utteranceBytes is reset, and the
                    // rest of the turn continues as a new segment
                    // (uttStart moves to the cut, so its arrival
                    // latency is measured from the cut, not from a
                    // turn start minutes ago). Without the cap the
                    // hub would wait for a 25 s turn to end before
                    // translating anything.
                    if (hubPcMode && utteranceBytes.size() > hubPcMaxBytes) {
                        val cutPcm = utteranceBytes.toByteArray()
                        utteranceBytes.reset()
                        val cutEnd = System.currentTimeMillis()
                        val cutStart = lastUtteranceStartMs
                        lastUtteranceStartMs = cutEnd
                        submitHubPcTurn(cutPcm, cutStart, cutEnd)
                    }
                    // v1.0.20 — tracker feed gate REVERTED to the END
                    // threshold (240). v1.0.19 gated it at START
                    // (600) to keep music out of the marker clock,
                    // but it starved the tracker instead: quiet
                    // speech (RMS 240–600) never fed the tracker,
                    // so cumSpeechMs barely advanced, slices never
                    // completed, lastSpeechSliceAtMs went stale and
                    // the stall reset fired on every turn start and
                    // every dub chunk (device 28/11: 1 sample/60 s,
                    // 5 bursts, stall 159). The gated below-START
                    // end rule (VadDetector, v1.0.20) now bounds
                    // music exposure instead: a turn ends 300 ms
                    // after the speech stops being speech-like, so
                    // at most ~300 ms of music feeds per turn, and
                    // frames outside a turn never reach the tracker.
                    // The LIVE SEND below is UNGATED since v1.0.31
                    // (stutter cause #3): every frame inside a turn
                    // goes to the model, even below the END
                    // threshold — the gate only decides turn
                    // open/close now, never filters mid-turn.
                    val rms = rmsOf(samples)
                    if (rms >= vadEndThreshold) {
                        try {
                            tracker?.onSpeechMs(
                                (samples.size / 16).toLong(),
                                System.currentTimeMillis()
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "tracker onSpeechMs failed", e)
                        }
                    }
                    if (liveConnected) {
                        // v1.0.31 — CONTINUOUS send inside a turn
                        // (stutter cause #3): EVERY frame goes to
                        // Live, including frames below the END
                        // threshold (240). The old gate withheld
                        // those frames, so the model heard a stream
                        // full of holes — quiet syllables and the
                        // short pauses between them vanished, and
                        // the dub stuttered. The VAD gate now only
                        // decides turn open/close (VadDetector:
                        // spectral-gated start, 700 ms silence /
                        // 300 ms gated below-START end); it never
                        // filters frames mid-turn. The tracker feed
                        // above stays gated at END (240) — the
                        // v1.0.20 marker-clock fix is preserved.
                        // (utteranceBytes above already gets every
                        // frame for the Groq/Whisper path.)
                        if (rms < vadEndThreshold) belowEndSentFrames++
                        lastSpeechSentAtMs = System.currentTimeMillis()
                        try { liveClient?.sendAudio(bytes) } catch (e: Exception) {
                            Log.w(TAG, "sendAudio failed", e)
                        }
                    } else {
                        bufferAudio(bytes)
                    }
                }

                override fun onSpeechEnd() {
                    // v1.0.14 — this sentence ended: the tracker
                    // completes the oldest not-yet-done turn marker
                    // (a turn's 'end' can arrive after the next
                    // turn's 'start' when the pause is shorter than
                    // the 700 ms VAD tail).
                    try {
                        tracker?.onSpeechTurnEnd()
                    } catch (e: Exception) {
                        Log.w(TAG, "tracker turnEnd failed", e)
                    }
                    // v1.0.21 (21b) — finalize this VAD turn's tx
                    // source record (its fragments streamed during
                    // the turn; the tracker keys it by the turn
                    // onSpeechTurnEnd just completed). Guarded on
                    // a turn actually being open, so a stray end
                    // cannot overwrite the previous turn's entry.
                    if (currentUtteranceStartMs != 0L) {
                        try {
                            tracker?.noteTxSource(
                                lastUtteranceStartMs,
                                System.currentTimeMillis()
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "tracker tx source failed", e)
                        }
                    }
                    // v1.0.9 — this sentence ended. The Live stream is
                    // NOT cut here (endTurn below only tells the model
                    // the turn is over); the utterance start is kept
                    // in lastUtteranceStartMs for the TTS hold target,
                    // and cleared from currentUtteranceStartMs so a
                    // late burst cannot sample against it.
                    // The Groq path captures this utterance's start
                    // now: by the time the transcription returns, a
                    // new sentence may already have started.
                    // v1.0.29 — capture the END wall too (same
                    // moment as noteTxSource's end): the TTS read
                    // reports its END lateness against it.
                    val uttStart = lastUtteranceStartMs
                    val uttEnd = System.currentTimeMillis()
                    lastUtteranceEndMs = uttEnd
                    currentUtteranceStartMs = 0L
                    // v1.0.38 — subtitle mode is speaking: the audio
                    // turn is discarded (the subtitle pipeline is
                    // the dub voice now). The VAD state above is
                    // already reset, and the Live socket was never
                    // connected in subtitle mode (useGroqOnly), so
                    // there is nothing to endTurn. The gate re-opens
                    // automatically when the no-cue watchdog falls
                    // back to the audio path (subtitleActive=false).
                    // v1.0.39 — OCR mode is the same: while OCR text
                    // is flowing, the audio turn is discarded (the
                    // OCR pipeline is the dub voice now).
                    // v1.0.40 — OCR is EXCLUSIVE: the gate is on
                    // ocrMode ALONE, not ocrActive. It NEVER
                    // re-opens mid-session — no OCR text, a dead
                    // frame feed, nothing re-arms the audio path.
                    // The VAD turns are dropped for the whole
                    // session; only OCR lines translate.
                    if ((subtitleMode && subtitleActive) || ocrMode) {
                        Log.i(TAG, "text mode: skipping audio turn (subtitle/OCR is speaking)")
                        return
                    }
                    // v1.0.33 — the "translating…" status names the
                    // mode, so the user sees Dịch chuẩn working
                    // instead of a generic Groq line.
                    // v1.0.52 — Hub PC names itself the same way.
                    setStatus(if (hubPcMode) "Hub PC: đang dịch…" else if (accurateMode) "Đang dịch chuẩn (Whisper → Gemini)…" else if (useGroqOnly) "Đang dịch bằng Groq…" else "Đang dịch…")
                    if (liveConnected) {
                        try { liveClient?.endTurn() } catch (e: Exception) {
                            Log.w(TAG, "endTurn failed", e)
                        }
                    }
                    // v1.0.52 — Hub PC: this turn goes to the home
                    // PC (Whisper -> translate -> Edge TTS), NOT
                    // to Groq. The gate above already lets Hub PC
                    // turns through (it is not subtitle/OCR), and
                    // useGroqOnly is true in this session only to
                    // keep Live away — the Groq branch below must
                    // not run.
                    if (hubPcMode) {
                        val pcm = utteranceBytes.toByteArray()
                        if (pcm.isEmpty()) {
                            Log.w(TAG, "Hub PC: empty utterance, nothing to transcribe")
                            return
                        }
                        if (pcm.size <= 3200) {
                            // Blip shorter than ~100 ms: ignore, no error.
                            return
                        }
                        submitHubPcTurn(pcm, uttStart, uttEnd)
                        return
                    }
                    if (useGroqOnly) {
                        val pcm = utteranceBytes.toByteArray()
                        if (pcm.isEmpty()) {
                            Log.w(TAG, "Groq: empty utterance, nothing to transcribe")
                            return
                        }
                        if (pcm.size <= 3200) {
                            // Blip shorter than ~100 ms: ignore, no error.
                            return
                        }
                        val groqClient = groq
                        if (groqClient == null) {
                            setStatus("Lỗi ${textPipelineLabel()}: chưa khởi tạo được bộ dự phòng")
                            broadcast(TYPE_ERROR, message = "Lỗi ${textPipelineLabel()}: chưa khởi tạo được bộ dự phòng")
                            return
                        }
                        // v1.0.3: refresh keys right before the call — a Groq
                        // key typed mid-session takes effect immediately.
                        // v1.0.35 — fix #4: refresh BOTH Gemini keys
                        // (was firstOrNull() — key 2 was never tried).
                        // v1.0.50 — refresh the DeepSeek key too.
                        try {
                            groqClient.updateKeys(
                                Prefs.groqKey(this@DubbingService),
                                Prefs.geminiKeys(this@DubbingService),
                                Prefs.deepseekKey(this@DubbingService)
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "Groq updateKeys failed", e)
                        }
                        // v1.0.35 — fix #3b: this turn is one SEGMENT;
                        // take its sequence number NOW (turn order).
                        // Assigned only here — after the empty/blip/
                        // no-client early returns above — so a turn
                        // that never submits consumes no number.
                        val (segSeq, segGen) = takeSegmentSeq()
                        try {
                            // v1.0.33 — accurate mode: Gemini translates
                            // FIRST (geminiFirst=true), Groq chat only
                            // backs it up. Reading stays the device
                            // voice (speakText -> VoicePlayer), no
                            // Gemini TTS — the v1.0.27 decision.
                            groqClient.transcribeAndTranslate(pcm, object : GroqFallback.Listener {
                                override fun onTranslated(text: String) {
                                    // Kept for the interface contract;
                                    // GroqFallback always calls the
                                    // 2-arg version (fix #2), which is
                                    // the one that records the engine.
                                    onTranslated(text, "?")
                                }

                                override fun onTranslated(text: String, engine: String) {
                                    lastOutputAtMs = System.currentTimeMillis()
                                    // v1.0.27 — record for the "Dịch: …"
                                    // diag line; a success clears the
                                    // sticky error.
                                    // v1.0.35 — fix #2: record WHICH
                                    // engine translated; a fresh Gemini
                                    // success clears the sticky
                                    // Gemini-failed note, a Groq rescue
                                    // keeps it (the note is the only
                                    // trace the fallback happened).
                                    lastTranslatedText = text
                                    lastTranslatedAtMs = System.currentTimeMillis()
                                    lastTranslateEngine = engine
                                    if (engine == "Gemini") lastGeminiFallbackNote = null
                                    lastTranslateError = null
                                    setStatus(if (accurateMode) "Đang dùng Dịch chuẩn (Whisper → Gemini dịch → giọng máy)" else "Đang dùng dự phòng Groq")
                                    // v1.0.9 — same hold as the Live
                                    // voice: subtitle + TTS start at
                                    // (utterance start + D), or at once
                                    // when that moment already passed
                                    // (lagMs feeds the TTS catch-up
                                    // speed). showSubtitle takes the
                                    // same wait, so the two start
                                    // together.
                                    // v1.0.29 — the translation ARRIVAL
                                    // latency (ready − utterance start)
                                    // travels with the sentence: the
                                    // tracker feeds it to the EMA at
                                    // the read's onStart, so D moves
                                    // in Groq mode too.
                                    val readyMs = System.currentTimeMillis()
                                    val arrivalLatencyMs = (readyMs - uttStart)
                                        .coerceAtLeast(0L)
                                    // v1.0.35 — fix #3b: do NOT speak
                                    // here. Queue the segment and let
                                    // the drain speak it in segment
                                    // order (a later segment that
                                    // translated faster must not be
                                    // read before this one). The hold
                                    // (WebView: utterance start + D;
                                    // capture: at once) is computed at
                                    // speak time inside speakSegmentNow.
                                    enqueueSegment(
                                        QueuedSegment(
                                            segSeq, segGen, text,
                                            uttStart, uttEnd, arrivalLatencyMs
                                        )
                                    )
                                }

                                override fun onError(message: String) {
                                    // v1.0.27 — sticky in diagnostics:
                                    // the status line below is overwritten
                                    // by the next utterance's "Đang dịch…",
                                    // and Groq errors never reach the
                                    // Live-errors dialog, so without this
                                    // a failing Groq looks exactly like
                                    // the 18:23 photo (tx ok 0, no errors).
                                    lastTranslateError = message
                                    lastTranslateErrorAtMs = System.currentTimeMillis()
                                    translateErrorCount++
                                    setStatus("Lỗi ${textPipelineLabel()}: $message")
                                    broadcast(TYPE_ERROR, message = message)
                                    // v1.0.35 — fix #3b: this segment
                                    // will never translate — skip it
                                    // so later segments are not
                                    // blocked behind it.
                                    skipSegment(segSeq, segGen)
                                }

                                override fun onGeminiFailed(note: String) {
                                    // v1.0.35 — fix #2/#5: Gemini text
                                    // failed on every model/key and Groq
                                    // is rescuing this sentence. Keep it
                                    // STICKY in diagnostics (with its
                                    // HTTP codes) — the Groq success that
                                    // follows must NOT clear it, or the
                                    // fallback leaves no trace. Cleared
                                    // only by a fresh Gemini success
                                    // (see onTranslated above).
                                    lastGeminiFallbackNote = note
                                    lastGeminiFallbackAtMs = System.currentTimeMillis()
                                    setStatus("Dịch chuẩn: $note")
                                }

                                override fun onProgress(message: String) {
                                    setStatus(message)
                                }
                            }, geminiFirst = accurateMode)
                        } catch (e: Exception) {
                            Log.w(TAG, "Groq fallback call failed", e)
                            lastTranslateError = e.message
                            lastTranslateErrorAtMs = System.currentTimeMillis()
                            translateErrorCount++
                            setStatus("Lỗi ${textPipelineLabel()}: ${e.message}")
                            broadcast(TYPE_ERROR, message = "Lỗi ${textPipelineLabel()}: ${e.message}")
                            // v1.0.35 — fix #3b: the submit itself
                            // threw — this segment will never arrive,
                            // skip it so the queue is not blocked.
                            skipSegment(segSeq, segGen)
                        }
                    }
                }
            })
            // v1.0.56 — phrase onsets feed the ALAD lag tracker.
            detector.onPhraseSegment = { id, onsetMs, offsetMs, closed ->
                try { LagTracker.onSpeechSegment(id, onsetMs, offsetMs, closed) } catch (_: Exception) { }
            }
            vad = detector
            detector
        } catch (e: Exception) {
            Log.e(TAG, "VadDetector failed", e)
            broadcast(TYPE_ERROR, message = "Không khởi động được bộ lọc giọng: ${e.message}")
            null
        }
    }

    /**
     * v1.0.52 — submit one finished VAD turn to the Hub PC
     * (GroqFallback.transcribeViaHubPc). [pcm] is 16 kHz mono PCM,
     * [uttStart]/[uttEnd] the turn's walls. Called from
     * onSpeechEnd (natural turn end) and from onSpeechChunk (the
     * 12 s force-cut for long monologues). The segment number is
     * taken here — after the empty/blip early returns in the
     * callers — so a turn that never submits consumes no number
     * (same rule as the Groq path, fix #3b). The result is
     * enqueued with its arrival latency (ready − uttStart,
     * measured when BOTH the text and the hub voice have
     * arrived) so the delay tracker adapts D to the hub latency
     * (~10 s) exactly like the Groq path; no new delay mechanism
     * is needed (D cap 20 s already covers it). A failed turn
     * is skipped (skipSegment) so later segments are never
     * blocked behind it.
     */
    private fun submitHubPcTurn(pcm: ByteArray, uttStart: Long, uttEnd: Long) {
        if (pcm.size <= 3200) return // blip < ~100 ms, same as Groq
        val client = groq
        if (client == null) {
            setStatus("Hub PC: lỗi — chưa khởi tạo được bộ dự phòng")
            broadcast(TYPE_ERROR, message = "Hub PC: chưa khởi tạo được bộ dự phòng")
            return
        }
        val hubUrl = Prefs.hubPcUrl(this)
        val (segSeq, segGen) = takeSegmentSeq()
        Log.i(TAG, "Hub PC: submitting turn #$segSeq (${pcm.size} B, ${uttEnd - uttStart} ms) to $hubUrl")
        setStatus("Hub PC: đang dịch…")
        try {
            client.transcribeViaHubPc(pcm, hubUrl, object : GroqFallback.HubPcListener {
                override fun onResult(textVi: String, pcm24k: ByteArray?) {
                    // v1.0.53 — never let a failure while enqueueing
                    // the result escape the OkHttp callback: a dead
                    // dispatcher thread silently stops every later
                    // Hub PC turn, and a dangling segment blocks
                    // the whole speak queue. Log it loudly and skip
                    // the segment so the session keeps going.
                    try {
                        lastOutputAtMs = System.currentTimeMillis()
                        lastTranslatedText = textVi
                        lastTranslatedAtMs = System.currentTimeMillis()
                        lastTranslateEngine = "Hub PC"
                        lastTranslateError = null
                        setStatus("Hub PC: đã dịch: ${textVi.take(40)}")
                        val readyMs = System.currentTimeMillis()
                        val arrivalLatencyMs = (readyMs - uttStart).coerceAtLeast(0L)
                        Log.i(TAG, "Hub PC: result #$segSeq (${textVi.length} chars, voice=${pcm24k?.size ?: 0} B, arrival=${arrivalLatencyMs} ms)")
                        enqueueSegment(
                            QueuedSegment(segSeq, segGen, textVi, uttStart, uttEnd, arrivalLatencyMs, pcm24k)
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "Hub PC result #$segSeq failed to enqueue", t)
                        lastTranslateError = "Hub PC: lỗi nhận kết quả: ${t.message}"
                        lastTranslateErrorAtMs = System.currentTimeMillis()
                        translateErrorCount++
                        setStatus("Hub PC: lỗi nhận kết quả: ${t.message}")
                        broadcast(TYPE_ERROR, message = "Hub PC: lỗi nhận kết quả: ${t.message}")
                        skipSegment(segSeq, segGen)
                    }
                }

                override fun onNoSpeech() {
                    // The hub heard no speech (music / silence):
                    // a normal non-event, skip silently — no
                    // error status, no broadcast.
                    Log.i(TAG, "Hub PC: no_speech, skipping segment #$segSeq")
                    skipSegment(segSeq, segGen)
                }

                override fun onError(message: String) {
                    lastTranslateError = message
                    lastTranslateErrorAtMs = System.currentTimeMillis()
                    translateErrorCount++
                    setStatus("Hub PC: lỗi: $message")
                    broadcast(TYPE_ERROR, message = message)
                    skipSegment(segSeq, segGen)
                }

                override fun onProgress(message: String) {
                    setStatus("Hub PC: $message")
                }
            })
        } catch (t: Throwable) {
            // v1.0.53 — Throwable, not Exception: an Error here
            // (OOM, …) must not kill the VAD/capture thread.
            Log.e(TAG, "Hub PC submit failed", t)
            lastTranslateError = t.message
            lastTranslateErrorAtMs = System.currentTimeMillis()
            translateErrorCount++
            setStatus("Hub PC: lỗi: ${t.message}")
            broadcast(TYPE_ERROR, message = "Hub PC: ${t.message}")
            skipSegment(segSeq, segGen)
        }
    }

    private fun startCapture() {
        if (createVad() == null) {
            mainHandler.post { if (capturing) stopDub() }
            return
        }
        captureThread = Thread({
            val minBuf = minBufferSize()
            val minBufStereo = minBufferSizeStereo()
            var record: AudioRecord? = null
            // v1.0.9 — true while the record below is stereo 48 kHz.
            var stereo = false
            try {
                // Step 1: system audio via the projection token, if we have one.
                // v1.0.9 — try stereo 48 kHz FIRST: the delayed
                // background player needs full-quality stereo for the
                // original audio. If the device refuses stereo, mono
                // 16 kHz still works for the Live/VAD path (old
                // behaviour: direct audio, no delayed original).
                if (mediaProjection != null) {
                    // v1.0.11 — local capture fallback matches GAME
                    // only (the local player is USAGE_GAME).
                    val gameOnly = source == SOURCE_LOCAL
                    record = buildPlaybackRecordStereo(minBufStereo, gameOnly)
                    if (record != null) stereo = true
                    if (record == null) record = buildPlaybackRecordMono(minBuf, gameOnly)
                }
                if (record == null && mediaProjection != null) {
                    // Android 16 single-app token (user picked DubLive itself)
                    // or OriginOS blocked the capture — fall back to the mic.
                    broadcast(TYPE_FALLBACK, message = getString(R.string.projection_failed))
                    try { mediaProjection?.stop() } catch (_: Exception) { }
                    mediaProjection = null
                }
                // Step 2: mic (also the whole capture path in mic-only mode).
                if (record == null) record = buildMicRecord(minBuf)
                if (record == null) {
                    broadcast(
                        TYPE_ERROR,
                        message = "Không thu được tiếng: kiểm tra quyền micro trong Cài đặt ứng dụng"
                    )
                    mainHandler.post { if (capturing) stopDub() }
                    return@Thread
                }
                audioRecord = record
                // Step 3: startRecording — its own try/catch, one mic retry.
                var started = false
                try {
                    record.startRecording()
                    started = true
                } catch (e: Exception) {
                    Log.w(TAG, "startRecording failed", e)
                }
                if (!started) {
                    try { record.release() } catch (_: Exception) { }
                    audioRecord = null
                    stereo = false
                    if (mediaProjection != null) {
                        mediaProjection = null
                        record = buildMicRecord(minBuf)
                    } else {
                        record = null
                    }
                    if (record == null) {
                        broadcast(TYPE_ERROR, message = "Không thu được tiếng: micro đang bận hoặc chưa cấp quyền")
                        mainHandler.post { if (capturing) stopDub() }
                        return@Thread
                    }
                    audioRecord = record
                    try {
                        record.startRecording()
                    } catch (e: Exception) {
                        Log.w(TAG, "mic startRecording failed", e)
                        broadcast(TYPE_ERROR, message = "Không thu được tiếng: ${e.message}")
                        mainHandler.post { if (capturing) stopDub() }
                        return@Thread
                    }
                }
                // v1.0.9 — stereo system capture: start the delayed
                // background player (mutes STREAM_MUSIC, replays the
                // captured audio delayed by D on the voice-call stream).
                // The record is non-null here (every null path above
                // returned from the thread).
                val rec: AudioRecord = record ?: return@Thread
                captureIsStereo48k = stereo
                if (stereo) {
                    try {
                        startDelayedBackground()
                    } catch (e: Exception) {
                        Log.w(TAG, "delayed background failed", e)
                    }
                }
                val monoBuf = ShortArray(1600) // 100 ms at 16 kHz
                val stereoBuf = ShortArray(9600) // 100 ms stereo at 48 kHz
                while (capturing) {
                    if (captureIsStereo48k) {
                        val n = try {
                            rec.read(stereoBuf, 0, stereoBuf.size)
                        } catch (e: Exception) {
                            Log.w(TAG, "AudioRecord.read failed", e)
                            break
                        }
                        if (n > 0) {
                            // RAW stereo first: the delayed background
                            // player gets the audio before the VAD, never
                            // through it.
                            try {
                                backgroundPlayer?.feedPcm(shortsToBytes(stereoBuf, n))
                            } catch (e: Exception) {
                                Log.w(TAG, "bg feed failed", e)
                            }
                            // Then the mono 16 kHz downmix for VAD/Live.
                            val monoCount = downmixStereo48kToMono16k(stereoBuf, n, monoBuf)
                            if (monoCount > 0) {
                                try {
                                    vad?.feed(monoBuf, monoCount)
                                } catch (e: Exception) {
                                    Log.w(TAG, "VAD feed failed", e)
                                }
                            }
                        } else if (n < 0) {
                            Log.w(TAG, "AudioRecord.read error $n")
                            break
                        }
                    } else {
                        val n = try {
                            rec.read(monoBuf, 0, monoBuf.size)
                        } catch (e: Exception) {
                            Log.w(TAG, "AudioRecord.read failed", e)
                            break
                        }
                        if (n > 0) {
                            try { vad?.feed(monoBuf, n) } catch (e: Exception) {
                                Log.w(TAG, "VAD feed failed", e)
                            }
                        } else if (n < 0) {
                            Log.w(TAG, "AudioRecord.read error $n")
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Capture failed: ${e.message}")
                broadcast(TYPE_ERROR, message = "Không thu được tiếng: ${e.message}")
                mainHandler.post { if (capturing) stopDub() }
            } finally {
                try { record?.stop() } catch (_: Exception) { }
                try { record?.release() } catch (_: Exception) { }
                audioRecord = null
            }
        }, "DubLive-Capture").apply { start() }
    }

    /**
     * v1.0.11 — take the MediaProjection token and register the stop
     * callback (shared by the normal start and the tap -> capture
     * fallback transition). Returns false when the token is unusable
     * (single-app token, OEM block): the caller falls back to the mic.
     */
    private fun setupMediaProjection(resultCode: Int, resultData: Intent?): Boolean {
        if (resultData == null) {
            // v1.0.41 — record WHY (was swallowed before): the OCR
            // status line shows this, so the failing step is
            // visible from a screenshot.
            lastProjectionError = "chưa có quyền ghi màn hình (hộp thoại bị từ chối)"
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            lastProjectionError = "Android quá cũ (cần Android 10 trở lên)"
            return false
        }
        return try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mgr.getMediaProjection(resultCode, resultData)
            if (mediaProjection == null) {
                lastProjectionError = "hệ thống trả về token rỗng"
                // v1.0.41 — in an OCR session there is NO mic
                // fallback (v1.0.40 exclusivity), so do not broadcast
                // the "switched to mic" line: the OCR status is the
                // single source of truth.
                if (!ocrMode) broadcast(TYPE_FALLBACK, message = getString(R.string.projection_failed))
                false
            } else {
                lastProjectionError = null
                val cb = object : MediaProjection.Callback() {
                    override fun onStop() {
                        // User (or OriginOS) stopped sharing mid-session.
                        // Switch to the mic instead of dying with the token.
                        // v1.0.49 — except in OCR mode: the feed loss is
                        // reported by OcrCapture (stall/error status);
                        // the session must never silently become audio.
                        Log.w(TAG, "MediaProjection stopped by system/user, switching to mic")
                        mainHandler.post {
                            if (capturing && !stopped && !ocrMode) {
                                broadcast(TYPE_FALLBACK, message = getString(R.string.projection_failed))
                                switchCaptureToMic()
                            }
                        }
                    }
                }
                projectionCallback = cb
                try {
                    mediaProjection?.registerCallback(cb, mainHandler)
                } catch (e: Exception) {
                    Log.w(TAG, "registerCallback failed", e)
                }
                true
            }
        } catch (e: Exception) {
            // Single-app token (user picked DubLive itself), OriginOS
            // blocking the capture, or an expired token: fall back to mic.
            // v1.0.41 — record WHY instead of swallowing it.
            lastProjectionError = projectionFailureReason(e)
            Log.w(TAG, "getMediaProjection failed, falling back to mic", e)
            mediaProjection = null
            if (!ocrMode) broadcast(TYPE_FALLBACK, message = getString(R.string.projection_failed))
            false
        }
    }

    /** v1.0.41 — one short human-readable reason for a
     * getMediaProjection() failure, for the OCR status line (the
     * full exception stays in the log). A SecurityException on
     * Android 14+ almost always means the foreground service was
     * not started with the mediaProjection type when the token
     * was used. */
    private fun projectionFailureReason(e: Exception): String {
        val msg = (e.message ?: "").replace(Regex("\\s+"), " ").trim().take(70)
        return if (e is SecurityException) {
            "bị hệ thống từ chối (thiếu quyền mediaProjection)" + if (msg.isNotEmpty()) ": $msg" else ""
        } else {
            "lỗi ${e.javaClass.simpleName}" + if (msg.isNotEmpty()) ": $msg" else ""
        }
    }

    /**
     * v1.0.11 — tap feeder thread: drains TapAudioQueue into the VAD
     * (and, for stereo, the delayed background player). Runs instead
     * of the system-capture thread in the tap modes. The VAD listener
     * is the same as the capture path's, so speech slices, the Groq
     * path and the level meter all work unchanged.
     */
    private fun startTapFeeder() {
        if (createVad() == null) {
            mainHandler.post { if (capturing) stopDub() }
            return
        }
        tapFeederRunning = true
        lastTapChunkAtMs = 0L
        tapFeederThread = Thread({
            val monoBuf = ShortArray(1600)
            val stereoBuf = ShortArray(9600)
            while (tapFeederRunning && capturing) {
                val chunk = try {
                    TapAudioQueue.poll(200L)
                } catch (e: Exception) {
                    null
                } ?: continue
                lastTapChunkAtMs = System.currentTimeMillis()
                try {
                    when (chunk.kind) {
                        TapAudioQueue.Kind.MONO16K -> feedMono16k(chunk.bytes, monoBuf)
                        TapAudioQueue.Kind.STEREO48K -> feedStereo48k(chunk.bytes, stereoBuf, monoBuf)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "tap feed failed", e)
                }
            }
        }, "DubLive-TapFeed").apply { start() }
    }

    private fun stopTapFeeder() {
        tapFeederRunning = false
        tapFeederThread?.interrupt()
        try { tapFeederThread?.join(500) } catch (_: Exception) { }
        tapFeederThread = null
        try { TapAudioQueue.clear() } catch (_: Exception) { }
    }

    /** WebAudio tap: 16 kHz mono PCM16 straight into the VAD. */
    private fun feedMono16k(bytes: ByteArray, monoBuf: ShortArray) {
        var offset = 0
        while (offset < bytes.size) {
            val len = minOf(3200, bytes.size - offset)
            val n = bytesToShorts(bytes, offset, len, monoBuf)
            if (n > 0) {
                try { vad?.feed(monoBuf, n) } catch (e: Exception) {
                    Log.w(TAG, "VAD feed failed", e)
                }
            }
            offset += len
        }
    }

    /** Local tap: 48 kHz stereo PCM16 — background player first (raw,
     * before the VAD), then the mono 16 kHz downmix for VAD/Live. */
    private fun feedStereo48k(bytes: ByteArray, stereoBuf: ShortArray, monoBuf: ShortArray) {
        try { backgroundPlayer?.feedPcm(bytes) } catch (e: Exception) {
            Log.w(TAG, "bg feed failed", e)
        }
        var offset = 0
        while (offset + 4 <= bytes.size) {
            val len = minOf(19200, (bytes.size - offset) / 4 * 4)
            val n = bytesToShorts(bytes, offset, len, stereoBuf)
            if (n > 0) {
                val monoCount = downmixStereo48kToMono16k(stereoBuf, n, monoBuf)
                if (monoCount > 0) {
                    try { vad?.feed(monoBuf, monoCount) } catch (e: Exception) {
                        Log.w(TAG, "VAD feed failed", e)
                    }
                }
            }
            offset += len
        }
    }

    /** Little-endian PCM16 bytes -> shorts. Returns the count written. */
    private fun bytesToShorts(bytes: ByteArray, offset: Int, byteLen: Int, out: ShortArray): Int {
        val count = minOf(byteLen / 2, out.size)
        for (i in 0 until count) {
            val lo = bytes[offset + i * 2].toInt() and 0xFF
            val hi = bytes[offset + i * 2 + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort()
        }
        return count
    }

    /**
     * v1.0.11 — delayed original audio for LOCAL tap mode: the
     * ExoPlayer tap processor's stereo PCM replayed D seconds late
     * on USAGE_MEDIA (no enhancer — media is loud already). NO
     * stream mute: the live player audio is already silent
     * (player.volume = 0 in the activity); muting STREAM_MUSIC here
     * would silence this very player, since it is on MEDIA too.
     */
    private fun startDelayedBackgroundLocal() {
        if (delayedBackgroundActive) return
        try {
            backgroundPlayer?.stop()
            backgroundPlayer = DelayedBackgroundPlayer(this).also {
                it.start(AudioAttributes.USAGE_MEDIA, useEnhancer = false)
                it.setVolume(1.0f, false)
                it.setDelayMs(
                    if (delayEnabled) {
                        tracker?.currentDelayMs ?: Prefs.baseDelayMs(this)
                    } else {
                        0L
                    }
                )
            }
            delayedBackgroundActive = true
            Log.i(TAG, "Delayed background (local tap) active on MEDIA, delay ${tracker?.currentDelayMs}ms")
        } catch (e: Exception) {
            Log.e(TAG, "DelayedBackgroundPlayer (local) start failed", e)
            delayedBackgroundActive = false
            backgroundPlayer = null
        }
    }

    /** v1.0.11 — the dub slider drives the stream the voice is on. */
    private fun applyDubStreamVolume(pct: Int = Prefs.dubVolumePct(this)) {
        try {
            if (audioMode == AudioMode.TAP_WEB || audioMode == AudioMode.TAP_LOCAL) {
                VoicePlayer.applyMediaVolume(this, pct)
            } else {
                VoicePlayer.applyCallVolume(this, pct)
            }
        } catch (e: Exception) {
            Log.w(TAG, "applyDubStreamVolume failed", e)
        }
    }

    /** v1.0.11 — tell the activities which audio path is in use. */
    private fun broadcastAudioRoute(mode: String, label: String) {
        try {
            val intent = Intent(ACTION_DUB_EVENT).setPackage(packageName)
            intent.putExtra(EXTRA_TYPE, TYPE_AUDIO_ROUTE)
            intent.putExtra(EXTRA_AUDIO_MODE, mode)
            intent.putExtra(EXTRA_MESSAGE, label)
            sendBroadcast(intent)
        } catch (e: Exception) {
            Log.w(TAG, "broadcastAudioRoute failed", e)
        }
    }

    /**
     * v1.0.11 — the WebAudio tap died (probe) or was blocked (CORS).
     * Ask the foreground activity for a screen-capture token so the
     * session can fall back to system capture; arm the 90 s mic
     * safety net in case no activity answers. The Live connection
     * and D survive — only the audio input path changes.
     */
    private fun onTapDead(reason: String) {
        if (stopped || !capturing) return
        if (audioMode != AudioMode.TAP_WEB && audioMode != AudioMode.TAP_LOCAL) return
        if (tapDead) return
        // v1.0.49 — OCR is exclusive and never starts a tap
        // feeder, so a tap death is meaningless here: no
        // TYPE_NEED_PROJECTION, no 90 s mic-fallback timer, no
        // trip onto the call path.
        if (ocrMode) return
        tapDead = true
        Log.w(TAG, "Tap dead: $reason")
        // v1.0.40 — OCR is exclusive: an audio-route status must
        // never overwrite the OCR status (the tap death does not
        // stop OCR — it reads the screen, not the tap). The audio
        // route label still updates via broadcastAudioRoute.
        if (!ocrMode) {
            setStatus("Trang chặn lấy tiếng, đang chuyển sang đường cuộc gọi…")
        }
        broadcast(TYPE_NEED_PROJECTION, message = reason)
        if (!fallbackMicArmed) {
            fallbackMicArmed = true
            try { mainHandler.postDelayed(fallbackMicCheck, 90_000L) } catch (_: Exception) { }
        }
    }

    private fun onTapAlive() {
        if (stopped || !capturing) return
        if (audioMode != AudioMode.TAP_WEB) return
        broadcastAudioRoute(AUDIO_MODE_MEDIA, "Âm thanh: phương tiện")
        // v1.0.40 — OCR is exclusive: do not overwrite the OCR
        // status with an audio-route status.
        if (!ocrMode) {
            setStatus("Đã nhận tiếng trong trang — lồng tiếng qua âm thanh phương tiện")
        }
    }

    /** 90 s after a tap death with no projection token: use the mic. */
    private val fallbackMicCheck = Runnable {
        if (fallbackMicArmed && tapDead && capturing && !stopped &&
            (audioMode == AudioMode.TAP_WEB || audioMode == AudioMode.TAP_LOCAL)
        ) {
            Log.w(TAG, "No projection fallback in 90 s, switching to mic")
            fallbackToMic()
        }
    }

    /**
     * v1.0.11 — tap (or mic) -> system-capture transition, in place.
     * The projection token arrives from the activity's fallback flow.
     * The Live connection, the tracker (D) and the queued dub voice
     * survive; only the audio input path and the output stream
     * change. The tap feeder stops, the voice goes back to the call
     * stream, the capture thread starts (its stereo path mutes
     * STREAM_MUSIC and starts the delayed background player, exactly
     * like the v1.0.10 start).
     */
    private fun transitionToCapture(resultCode: Int, resultData: Intent?, src: String) {
        if (stopped || !capturing) return
        // v1.0.49 — OCR is exclusive: a stale fallback token must
        // never switch an OCR session onto system capture (it
        // would replace the projection feeding OCR and start the
        // call path). Stay in OCR.
        if (ocrMode) {
            Log.w(TAG, "transitionToCapture refused: OCR mode is exclusive")
            return
        }
        fallbackMicArmed = false
        tapDead = false
        try { mainHandler.removeCallbacks(fallbackMicCheck) } catch (_: Exception) { }
        try { stopTapFeeder() } catch (e: Exception) {
            Log.w(TAG, "stopTapFeeder failed", e)
        }
        try { stopDelayedBackground() } catch (e: Exception) {
            Log.w(TAG, "stopDelayedBackground failed", e)
        }
        source = src
        audioMode = AudioMode.CAPTURE
        try {
            voicePlayer?.setOutputUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        } catch (e: Exception) {
            Log.w(TAG, "voice->call failed", e)
        }
        try { applyDubStreamVolume() } catch (_: Exception) { }
        // Stop the current capture thread first (mic mode), if any.
        val oldThread = captureThread
        capturing = false
        try { oldThread?.join(1500) } catch (_: Exception) { }
        captureThread = null
        // v1.0.12 — the service is foreground with MICROPHONE only
        // (tap mode). Upgrade to MEDIA_PROJECTION|MICROPHONE BEFORE
        // getMediaProjection(): from Android 14 the FGS type must
        // already include mediaProjection when the fresh token is
        // used. If the upgrade is rejected, fall back to the mic
        // instead of dying.
        if (!upgradeForegroundToProjection()) {
            fallbackToMic()
            return
        }
        if (!setupMediaProjection(resultCode, resultData)) {
            // Token unusable after all: mic mode instead of dying.
            mediaProjection = null
            fallbackToMic()
            return
        }
        capturing = true
        try {
            startCapture()
        } catch (e: Exception) {
            Log.e(TAG, "transition startCapture failed", e)
            broadcast(TYPE_ERROR, message = "Không thu được tiếng: ${e.message}")
        }
        broadcastAudioRoute(AUDIO_MODE_CALL, "Âm thanh: cuộc gọi (trang chặn lấy tiếng)")
        // v1.0.40 — OCR is exclusive: do not overwrite the OCR
        // status with an audio-route status.
        if (!ocrMode) {
            setStatus("Đã chuyển sang đường cuộc gọi — lồng tiếng tiếp tục")
        }
    }

    /**
     * v1.0.11 — give up on the tap AND on the projection fallback:
     * hear the film through the microphone (the phone's speakers play
     * it) and dub on the call stream, like the old mic mode. Used
     * when the user denies the screen-capture dialog during a
     * fallback, and by the 90 s safety timer when no activity ever
     * answers the projection request.
     */
    private fun fallbackToMic() {
        if (stopped || !capturing) return
        if (audioMode == AudioMode.MIC) return
        // v1.0.49 — OCR is exclusive: never fall back to the mic
        // (the 90 s timer and the denied-dialog path both land
        // here; in OCR mode the session waits on the frame feed
        // and says so on the OCR status line instead).
        if (ocrMode) return
        fallbackMicArmed = false
        tapDead = false
        try { stopTapFeeder() } catch (e: Exception) { }
        try { stopDelayedBackground() } catch (e: Exception) { }
        audioMode = AudioMode.MIC
        source = SOURCE_WEB
        try {
            voicePlayer?.setOutputUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        } catch (e: Exception) {
            Log.w(TAG, "voice->call failed", e)
        }
        try { applyDubStreamVolume() } catch (_: Exception) { }
        broadcastAudioRoute(AUDIO_MODE_MIC, "Âm thanh: micro (trang chặn lấy tiếng — để điện thoại gần loa)")
        // v1.0.40 — OCR is exclusive: do not overwrite the OCR
        // status with an audio-route status.
        if (!ocrMode) {
            setStatus("Trang chặn lấy tiếng, đang nghe bằng micro — để điện thoại gần loa")
        }
        switchCaptureToMic()
    }

    private fun stopForegroundSafely() {
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
    }

    /** v1.0.49 — [forRestart] is an in-place restart for a
     * mid-session mode change (ACTION_APPLY_MODE): the pipelines
     * stop, but the service, its foreground notification and the
     * projection token survive, and no STATE_STOPPED is broadcast
     * (the activity would otherwise tear down the page tap with
     * DubLiveTapStop mid-restart). The caller re-runs startDub
     * with the stored start arguments right after. */
    private fun stopDub(forRestart: Boolean = false) {
        stopped = true
        capturing = false
        // v1.0.11 — stop the tap feeder + drop queued tap audio, and
        // disarm the mic-fallback timer (no fallback after a real stop).
        tapDead = false
        fallbackMicArmed = false
        localPlaying = false
        try { mainHandler.removeCallbacks(fallbackMicCheck) } catch (_: Exception) { }
        try { stopTapFeeder() } catch (_: Exception) { }
        audioMode = AudioMode.CAPTURE
        source = SOURCE_WEB
        try { mainHandler.removeCallbacks(watchdog) } catch (_: Exception) { }
        try { mainHandler.removeCallbacks(levelTicker) } catch (_: Exception) { }
        try { mainHandler.removeCallbacks(duckTicker) } catch (_: Exception) { }
        // v1.0.39 — OCR cleanup (mirror the subtitle block): the
        // capture owns a VirtualDisplay + ImageReader + ML Kit
        // recognizer. Close it BEFORE mediaProjection.stop() below
        // (a live VirtualDisplay cannot outlive its projection).
        // Cancel the no-text watchdog, then reset the state.
        try { mainHandler.removeCallbacks(ocrWatchdog) } catch (_: Exception) { }
        try { ocrCapture?.close() } catch (_: Exception) { }
        ocrCapture = null
        ocrActive = false
        ocrStalled = false
        ocrStallMsg = null
        ocrMode = false
        ocrEverSeen = false
        lastOcrTextAtMs = 0L
        ocrTextCount = 0
        ocrTranslatedCount = 0
        lastOcrText = null
        lastOcrSubmittedText = null
        // v1.0.46 — drop the diagnosis windows with the session.
        ocrDiagLastRaw = 0
        ocrDiagLastEmitted = 0
        ocrDiagLastPollAtMs = 0L
        ocrDiagSeen60.clear()
        ocrDiagTranslated60.clear()
        ocrWebRectF = null
        // v1.0.44 — the session's manual region dies with the
        // session; the SAVED region lives in Prefs and is re-read
        // at the next startDub.
        ocrManualRectF = null
        // v1.0.38 — subtitle mode: stop the no-cue watchdog + the
        // merge flush, and clear all subtitle state (a fresh
        // session starts clean; the segment queue is generation-
        // guarded separately, so in-flight translations are
        // dropped by their gen, not by this reset).
        try { mainHandler.removeCallbacks(subtitleWatchdog) } catch (_: Exception) { }
        subtitleFlushRunnable?.let { try { mainHandler.removeCallbacks(it) } catch (_: Exception) { } }
        subtitleFlushRunnable = null
        subtitleMode = false
        subtitleActive = false
        subtitleFallback = false
        subtitleSource = ""
        subtitlePageSource = ""
        subtitleHasTrack = false
        subtitleEverCued = false
        lastSubtitleCueAtMs = 0L
        subtitleCueCount = 0
        subtitleTranslatedCount = 0
        subtitleVideoTimeSec = -1.0
        subtitleVideoPaused = false
        subtitleFetchedCues.clear()
        subtitleFetchedIdx = 0
        subtitleFetchedSource = ""
        subtitlePreTranslated.clear()
        synchronized(subtitlePending) { subtitlePending.clear() }
        // v1.0.9 — stop the delayed original audio first and bring
        // STREAM_MUSIC back (stopDelayedBackground restores the saved
        // system volumes). The duck restore below only matters in mic
        // / mono mode: in delayed mode the activities never ducked
        // their direct volume (no TYPE_DUCK was sent).
        val wasDelayed = delayedBackgroundActive
        try { stopDelayedBackground() } catch (e: Exception) {
            Log.w(TAG, "stopDelayedBackground failed", e)
        }
        captureIsStereo48k = false
        // v1.0.5 — restore the original volume (the duck ticker is gone
        // now, so a ducked state would otherwise stick).
        if (ducked) {
            ducked = false
            if (!wasDelayed) {
                try { broadcast(TYPE_DUCK, message = "1.0") } catch (_: Exception) { }
            }
        }
        try { broadcast(TYPE_SUBTITLE, text = "") } catch (_: Exception) { }
        try { captureThread?.join(1000) } catch (_: Exception) { }
        captureThread = null
        try { liveClient?.close() } catch (_: Exception) { }
        liveClient = null
        try { tracker?.stop() } catch (_: Exception) { }
        try { LagLog.sessionEnd() } catch (_: Exception) { }
        tracker = null
        try { vad?.reset() } catch (_: Exception) { }
        vad = null
        try { voicePlayer?.release() } catch (_: Exception) { }
        voicePlayer = null
        synchronized(pendingChunks) { pendingChunks.clear() }
        pendingBytes = 0
        ducked = false
        reconnectPending = false
        // v1.0.49 — in-place restart (see stopDub): keep the
        // service, the foreground notification and the projection
        // token; the STOPPED broadcast is skipped so the activity
        // does not tear down the page tap mid-restart. The caller
        // re-runs startDub right after; when a fresh token is
        // coming with the stored start arguments, the kept
        // projection is dropped there first.
        if (!forRestart) {
            try {
                projectionCallback?.let { mediaProjection?.unregisterCallback(it) }
            } catch (_: Exception) { }
            projectionCallback = null
            try { mediaProjection?.stop() } catch (_: Exception) { }
            mediaProjection = null
            try { setStatus("Đã dừng lồng tiếng") } catch (_: Exception) { }
            try { broadcast(TYPE_STATE, state = STATE_STOPPED) } catch (_: Exception) { }
            stopForegroundSafely()
            try { stopSelf() } catch (_: Exception) { }
        }
    }

    /**
     * v1.0.49 — apply an OCR-mode change mid-session (Settings
     * save -> ACTION_APPLY_MODE): when the saved OCR checkbox no
     * longer matches this session's ocrMode, restart the session
     * in place with the stored start arguments and the new mode.
     * The video keeps playing (it lives in the WebView); the user
     * never stops/starts. A kept projection token is reused when
     * no fresh token is coming (e.g. a capture session switching
     * to OCR); when a fresh token IS coming, the kept projection
     * is dropped first (callback first, so its onStop cannot fire
     * into the new session) and startDub sets up a new one. A
     * restarted tap session gets its page tap re-armed explicitly
     * (TYPE_TAP_RESUME — the activity only resumes it on RUNNING
     * when pendingTapStart is set, which a service-side restart
     * never sets).
     */
    private fun restartForModeChange() {
        if (!capturing || stopped) return
        val wantOcr = Prefs.ocrModeEnabled(this) && lastTapMode && lastSource == SOURCE_WEB
        // v1.0.52 — same for Hub PC mode: a mid-session toggle
        // (Settings -> Save while dubbing) restarts the session
        // in place instead of waiting for the next start. Hub PC
        // wins over OCR in the arming, so a change in either flag
        // restarts.
        val wantHubPc = Prefs.hubPcModeEnabled(this)
        if (wantOcr == ocrMode && wantHubPc == hubPcMode) return
        Log.i(TAG, "mode change mid-session: ocrMode $ocrMode -> $wantOcr, hubPcMode $hubPcMode -> $wantHubPc, restarting in place")
        stopDub(forRestart = true)
        if (lastResultData != null) {
            try { projectionCallback?.let { mediaProjection?.unregisterCallback(it) } } catch (_: Exception) { }
            projectionCallback = null
            try { mediaProjection?.stop() } catch (_: Exception) { }
            mediaProjection = null
        }
        startDub(lastResultCode, lastResultData, lastMicOnly, lastSource, lastTapMode, lastOcrRectF)
        if (lastTapMode && lastSource == SOURCE_WEB && !ocrMode) {
            broadcast(TYPE_TAP_RESUME)
        }
    }

    /**
     * v1.0.9 — start the delayed original audio (ALDA FIX37 end
     * state). Called once the stereo 48 kHz system capture is
     * running.
     *
     *  1. Mute the direct audio at the SYSTEM level: STREAM_MUSIC ->
     *     0. This silences the speakers but NOT the
     *     AudioPlaybackCapture tap — the tap reads the track before
     *     the stream volume is applied, which is exactly why ALDA
     *     mutes this way. NEVER mute via the video element volume
     *     (v.volume = 0): the element volume IS applied at the track,
     *     so the capture — and with it the delayed player AND the
     *     Live input — would go silent (the v1.0.2 lesson).
     *  2. The call stream now carries BOTH the dub voice and the
     *     delayed original audio (v1.0.10: the alarm stream is gone
     *     entirely at the user's request). Set STREAM_VOICE_CALL to
     *     the louder of the dub slider and the original level, so
     *     both are audible; the two in-app sliders set the ratio
     *     between them (track gains), and the hardware buttons move
     *     both together. The saved music volume is restored by
     *     [stopDelayedBackground].
     *  3. Start [DelayedBackgroundPlayer] with the current D (its
     *     queue reads the live delay every poll, so later D changes
     *     follow at once) at full volume — the duck ticker drives its
     *     volume from here on.
     */
    private fun startDelayedBackground() {
        if (delayedBackgroundActive) return
        // v1.0.49 — OCR is exclusive: the picture delay in an OCR
        // session delays ONLY the picture (WebView canvas). The
        // original audio must never be re-routed onto the call
        // stream here (muting STREAM_MUSIC + starting the delayed
        // background player is the exact "jump to the call path"
        // the user reported on 06/12).
        if (ocrMode) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (initialMusicVolume < 0) {
                initialMusicVolume = try {
                    am.getStreamVolume(AudioManager.STREAM_MUSIC)
                } catch (e: Exception) {
                    Log.w(TAG, "getStreamVolume (music) failed", e)
                    -1
                }
            }
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            } catch (e: Exception) {
                Log.w(TAG, "mute STREAM_MUSIC failed", e)
            }
            // v1.0.10 — the shared call stream (dub voice + delayed
            // original) gets the louder of the two sliders; flag 0,
            // no volume UI flash mid-session.
            try {
                val maxCall = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL).coerceAtLeast(1)
                val frac = maxOf(
                    Prefs.dubVolumePct(this),
                    Prefs.originalVolumePct(this)
                ) / 100f
                val target = (frac * maxCall).roundToInt().coerceIn(0, maxCall)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0)
            } catch (e: Exception) {
                Log.w(TAG, "set STREAM_VOICE_CALL failed", e)
            }
        } catch (e: Exception) {
            Log.w(TAG, "delayed-background volume setup failed", e)
        }
        try {
            backgroundPlayer?.stop()
            backgroundPlayer = DelayedBackgroundPlayer(this).also {
                it.start()
                it.setVolume(1.0f, false)
                it.setDelayMs(
                    if (delayEnabled) {
                        tracker?.currentDelayMs ?: Prefs.baseDelayMs(this)
                    } else {
                        0L
                    }
                )
            }
            delayedBackgroundActive = true
            setStatus("Tiếng gốc đang trễ theo hình qua đường cuộc gọi")
            Log.i(TAG, "Delayed background active (delay ${tracker?.currentDelayMs}ms)")
        } catch (e: Exception) {
            Log.e(TAG, "DelayedBackgroundPlayer start failed", e)
            delayedBackgroundActive = false
            backgroundPlayer = null
        }
    }

    /** Stop the delayed original audio and restore the system
     * volume saved by [startDelayedBackground]. No-op when the
     * delayed mode never started. */
    private fun stopDelayedBackground() {
        if (!delayedBackgroundActive && backgroundPlayer == null) return
        delayedBackgroundActive = false
        try { backgroundPlayer?.stop() } catch (e: Exception) {
            Log.w(TAG, "background player stop failed", e)
        }
        backgroundPlayer = null
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (initialMusicVolume >= 0) {
                try {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, initialMusicVolume, 0)
                } catch (e: Exception) {
                    Log.w(TAG, "restore STREAM_MUSIC failed", e)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "restore system volumes failed", e)
        }
        initialMusicVolume = -1
    }

    /**
     * v1.0.9 — downmix stereo 48 kHz to mono 16 kHz for the VAD/Live
     * path: average L+R, take every 3rd frame (48 kHz -> 16 kHz).
     * Returns the number of mono samples written to [out].
     */
    private fun downmixStereo48kToMono16k(stereo: ShortArray, n: Int, out: ShortArray): Int {
        val frames = n / 2
        var w = 0
        var i = 0
        while (i < frames && w < out.size) {
            val l = stereo[i * 2].toInt()
            val r = stereo[i * 2 + 1].toInt()
            out[w++] = ((l + r) / 2).coerceIn(-32768, 32767).toShort()
            i += 3
        }
        return w
    }

    /** ShortArray -> little-endian PCM bytes, first [length] shorts. */
    private fun shortsToBytes(samples: ShortArray, length: Int): ByteArray {
        val len = length.coerceIn(0, samples.size)
        val buf = ByteBuffer.allocate(len * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until len) buf.putShort(samples[i])
        return buf.array()
    }

    /**
     * v1.0.17 — frame check: ask the activity for the main video's
     * currentTime belonging to one event wall (a turn marker or a
     * burst play). The activity answers with ACTION_VIDEO_TIME.
     * No-op in mic mode (no WebView) and when not capturing; a
     * missing reply simply leaves the frame residual blank.
     */
    private fun requestVideoTime(purpose: String, seq: Long, eventWallMs: Long) {
        if (micOnly || !capturing) return
        try {
            val intent = Intent(ACTION_DUB_EVENT).setPackage(packageName)
            intent.putExtra(EXTRA_TYPE, TYPE_VIDEO_TIME_REQUEST)
            intent.putExtra(EXTRA_VIDEO_PURPOSE, purpose)
            intent.putExtra(EXTRA_VIDEO_SEQ, seq)
            intent.putExtra(EXTRA_EVENT_WALL_MS, eventWallMs)
            sendBroadcast(intent)
        } catch (e: Exception) {
            Log.w(TAG, "video time request failed", e)
        }
    }

    private fun broadcast(type: String, text: String? = null, delayMs: Long? = null,
                          state: String? = null, message: String? = null,
                          level: Int? = null, rms: Double? = null,
                          /** v1.0.51 — detected/changed manual OCR region
                           * (fractions of the screen), for TYPE_OCR_REGION_FOUND. */
                          rect: FloatArray? = null) {
        try {
            val intent = Intent(ACTION_DUB_EVENT).setPackage(packageName)
            intent.putExtra(EXTRA_TYPE, type)
            if (text != null) intent.putExtra(EXTRA_TEXT, text)
            if (delayMs != null) intent.putExtra(EXTRA_DELAY_MS, delayMs)
            if (state != null) intent.putExtra(EXTRA_STATE, state)
            if (message != null) intent.putExtra(EXTRA_MESSAGE, message)
            if (level != null) intent.putExtra(EXTRA_LEVEL, level)
            if (rms != null) intent.putExtra(EXTRA_RMS, rms)
            if (rect != null) intent.putExtra(EXTRA_OCR_MANUAL_RECT, rect)
            sendBroadcast(intent)
        } catch (e: Exception) {
            Log.w(TAG, "broadcast failed", e)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    /**
     * v1.0.27 — dòng chẩn đoán giọng máy, hiện mỗi giây cùng
     * diagnostics: engine + voice tiếng Việt đã chọn +
     * kết quả setLanguage, hoặc lỗi rõ khi không có giọng vi
     * ("CHƯA CÓ giọng tiếng Việt … — mở Cài đặt hệ thống …").
     * Đọc live từ VoicePlayer nên khi TTS init xong muộn thì
     * dòng tự hiện đúng, không cần đợi phiên sau.
     */
    private fun voiceDiagPart(): String {
        val vp = voicePlayer ?: return ""
        return "\nGiọng máy: ${vp.ttsVoiceStatus}"
    }

    /**
     * v1.0.27 — "Dịch: …" line, next to "Giọng máy: …", so the
     * user can tell "no translation came out" apart from
     * "translated but not read". States, in priority order:
     *  - LỖI + message + when + how many times: the last
     *    translation failed (wrong Groq key, out of turns, …)
     *    and nothing has succeeded since. Sticky — it survives
     *    the per-utterance status overwrite.
     *  - OK + when + last sentence + when it was read aloud
     *    ("chưa đọc" when speakText was never reached).
     *  - Live audio OK: Live is speaking through audio (no
     *    text turn), so there is no text sentence to show.
     *  - chưa có câu nào: VAD may be hearing speech, but no
     *    translation output has arrived yet.
     */
    private fun translateDiagPart(): String {
        val now = System.currentTimeMillis()
        val err = lastTranslateError
        val errAgeS = if (lastTranslateErrorAtMs > 0L) (now - lastTranslateErrorAtMs) / 1000L else -1L
        val okAgeS = if (lastTranslatedAtMs > 0L) (now - lastTranslatedAtMs) / 1000L else -1L
        val readAgeS = if (lastReadAtMs > 0L) (now - lastReadAtMs) / 1000L else -1L
        return when {
            err != null && (okAgeS < 0L || lastTranslateErrorAtMs > lastTranslatedAtMs) -> {
                val short = if (err.length > 100) err.substring(0, 100) + "…" else err
                "\nDịch: LỖI $short (lần cuối ${errAgeS}s trước, $translateErrorCount lần)"
            }
            lastTranslatedAtMs > 0L -> {
                val read = if (readAgeS >= 0L) "đọc ${readAgeS}s trước" else "chưa đọc"
                // v1.0.35 — fix #2: name the engine that produced
                // this sentence, and keep the sticky Gemini-failed
                // note (if any) on its own line so a Groq rescue
                // stays visible instead of being wiped by the OK.
                val engine = lastTranslateEngine?.let { " · qua $it" }.orEmpty()
                val note = lastGeminiFallbackNote?.let {
                    val ageS = (now - lastGeminiFallbackAtMs) / 1000L
                    "\nDịch: $it (${ageS}s trước)"
                }.orEmpty()
                // v1.0.35 — fix #3b: how many translated segments
                // are waiting for a slow predecessor to speak first
                // (in order, not lost — see the segment queue).
                val waiting = synchronized(speakQueueLock) { speakQueue.size }
                val queueNote = if (waiting > 0) " · chờ nói $waiting đoạn" else ""
                // v1.0.38 — subtitle mode: name the subtitle source
                // and how many cues arrived / were translated, so a
                // screenshot shows the mode is really subtitle-driven.
                val subNote = if (subtitleMode) {
                    " · phụ đề ${subtitleSourceLabel(subtitleSource)} ($subtitleCueCount câu, $subtitleTranslatedCount đã dịch)"
                } else ""
                // v1.0.39 — OCR mode: same note, so a screenshot
                // shows the mode is really OCR-driven.
                // v1.0.40 — no "đang nghe tiếng" suffix any more:
                // OCR never falls back to the audio path.
                // v1.0.46 — name the last raw line OCR read + the
                // crop region + the 60 s seen/translated counts, so
                // the "Xem lỗi Live" dialog (full diag text) also
                // answers WHERE the pipeline breaks.
                val ocrNote = if (ocrMode) {
                    val raw = lastOcrText?.take(25).orEmpty()
                    pruneOcrDiag60(now)
                    // v1.0.47 — the OCR image size after the 2x
                    // upscale + contrast + sharpen, so the diag
                    // proves the enhancement ran (not just the
                    // region + counts).
                    val enhanceNote = ocrCapture?.enhanceInfoText?.takeIf { it.isNotEmpty() }?.let { " · ảnh OCR $it" }.orEmpty()
                    " · OCR ($ocrTextCount chữ, $ocrTranslatedCount đã dịch · đọc: “$raw” · ${ocrDiagRegionShort()} · 60s: ${ocrDiagSeen60.size} dòng/${ocrDiagTranslated60.size} dịch$enhanceNote)"
                } else ""
                "\nDịch: OK ${okAgeS}s trước — \"${lastTranslatedText?.take(40).orEmpty()}\" / $read$engine$queueNote$subNote$ocrNote$note"
            }
            lastOutputAtMs > 0L && now - lastOutputAtMs < 60_000L -> {
                "\nDịch: Live audio OK (${(now - lastOutputAtMs) / 1000L}s trước) — không qua đường text"
            }
            else -> "\nDịch: chưa có câu nào (VAD nghe được nhưng chưa có output dịch)"
        }
    }

    /**
     * v1.0.20 — VAD/feed diagnostics part, appended to the
     * tracker's diagnostics HUD: VAD turns started / tracker-fed
     * speech ms / spectral-gate rejected frames in the last 60 s.
     * Sampled once per second (with the diagnostics broadcast)
     * and differenced over the window. A counter reset (new
     * session / VAD recreated) restarts the window instead of
     * producing negative rates. Returns "" when the VAD/tracker
     * is not running.
     */
    private fun vadDiagPart(nowMs: Long): String {
        val v = vad ?: return ""
        val tr = tracker ?: return ""
        val sample = VadDiagSample(nowMs, v.turnsStarted, tr.totalSpeechMs, v.gateRejectedFrames, belowEndSentFrames)
        vadDiagSamples.addLast(sample)
        while (vadDiagSamples.isNotEmpty() &&
            nowMs - vadDiagSamples.first().nowMs > 60_000L
        ) {
            vadDiagSamples.removeFirst()
        }
        val first = vadDiagSamples.firstOrNull() ?: return ""
        if (sample.turns < first.turns || sample.fedMs < first.fedMs ||
            sample.gateRejects < first.gateRejects || sample.belowEnd < first.belowEnd
        ) {
            vadDiagSamples.clear()
            vadDiagSamples.addLast(sample)
            return " · lượt VAD 0/60 s · lời nói 0 ms/60 s · gate loại 0 khung/60 s · gửi dưới ngưỡng 0 khung/60 s"
        }
        return " · lượt VAD %d/60 s · lời nói %d ms/60 s · gate loại %d khung/60 s · gửi dưới ngưỡng %d khung/60 s".format(
            sample.turns - first.turns,
            sample.fedMs - first.fedMs,
            sample.gateRejects - first.gateRejects,
            sample.belowEnd - first.belowEnd
        ) + try {
            // v1.0.21 (21d) — dubbed-voice chunks dropped by the
            // hold queue this session (overdue >1100 ms since
            // v1.0.31, or evicted past the cap).
            val dropped = voicePlayer?.droppedChunks ?: 0
            " · bỏ chunk giọng %d".format(dropped)
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * v1.0.31 — drop/underrun diagnostics part (stutter causes
     * #2/#4), appended to the main HUD: the tail valve's dropped
     * ms ("xả"), the hold queue's dropped chunks ("bỏ chunk")
     * and the AudioTrack underrun count, each as a 60 s rate.
     * The session totals stay where they were (the tracker's
     * diagnostics shows "xả %d ms" and vadDiagPart shows
     * "bỏ chunk giọng %d"); this part answers "is it dropping
     * RIGHT NOW". Sampled once per second with the diagnostics
     * broadcast; a counter reset restarts the window instead of
     * producing negative rates. Returns "" when the tracker is
     * not running.
     */
    private data class DropDiagSample(
        val atMs: Long,
        val tailDroppedMs: Long,
        val droppedChunks: Int,
        val underruns: Int
    )
    private val dropDiagSamples = ArrayDeque<DropDiagSample>()

    private fun dropDiagPart(now: Long): String {
        val tr = tracker ?: return ""
        val tailDropped = try { tr.tailValveDroppedMs } catch (_: Exception) { 0L }
        val dropped = try { voicePlayer?.droppedChunks ?: 0 } catch (_: Exception) { 0 }
        val underruns = try { voicePlayer?.underrunCount ?: 0 } catch (_: Exception) { 0 }
        val sample = DropDiagSample(now, tailDropped, dropped, underruns)
        dropDiagSamples.addLast(sample)
        while (dropDiagSamples.isNotEmpty() &&
            now - dropDiagSamples.first().atMs > 60_000L
        ) {
            dropDiagSamples.removeFirst()
        }
        val first = dropDiagSamples.firstOrNull() ?: return ""
        if (sample.tailDroppedMs < first.tailDroppedMs ||
            sample.droppedChunks < first.droppedChunks ||
            sample.underruns < first.underruns
        ) {
            dropDiagSamples.clear()
            dropDiagSamples.addLast(sample)
            return " · xả 0 ms/60 s · bỏ chunk 0/60 s · underrun 0/60 s"
        }
        return " · xả %d ms/60 s · bỏ chunk %d/60 s · underrun %d/60 s".format(
            sample.tailDroppedMs - first.tailDroppedMs,
            sample.droppedChunks - first.droppedChunks,
            sample.underruns - first.underruns
        )
    }

    /** v1.0.5 — RMS of one PCM chunk, for the noise gate in onSpeechChunk. */
    private fun rmsOf(samples: ShortArray): Double {
        if (samples.isEmpty()) return 0.0
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s.toDouble()
        return kotlin.math.sqrt(sum / samples.size)
    }

    private fun shortsToBytes(samples: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) buf.putShort(s)
        return buf.array()
    }

    override fun onCreate() {
        super.onCreate()
        // v1.0.45 — see isRunning above.
        isRunning = true
    }

    override fun onDestroy() {
        // v1.0.45 — see isRunning above.
        isRunning = false
        try {
            if (capturing) stopDub()
        } catch (_: Exception) { }
        super.onDestroy()
    }
}
