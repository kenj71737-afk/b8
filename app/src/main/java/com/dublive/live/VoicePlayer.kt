package com.dublive.live

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.PlaybackParams
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Plays the dubbed Vietnamese voice.
 *
 * Two sources:
 *  - Gemini Live audio (24 kHz PCM) played through AudioTrack.
 *  - Android TextToSpeech (Vietnamese) for text-only turns
 *    (Groq fallback / Live text-only). v1.0.27 — this is the
 *    PRIMARY read path again: Gemini TTS (v1.0.25/26) is REMOVED
 *    from the read path — it ran before Android TTS even when the
 *    Gemini key was WRONG (the user entered a wrong key on purpose
 *    to force Groq), so every sentence paid several failed 401
 *    round trips before falling back to the device voice. The
 *    device voice is fixed here instead: the engine is pinned to
 *    Google TTS when installed, a Vietnamese voice is SELECTED
 *    explicitly with setVoice() (setLanguage() alone does not
 *    guarantee speak() uses a Vietnamese voice — the engine can
 *    fall back to its default voice, Chinese on OriginOS, and
 *    read Vietnamese text as "tiếng gì đâu" with no error), and
 *    the chosen engine/voice/setLanguage result is reported on
 *    [ttsVoiceStatus] for the HUD. Reading speeds up to catch
 *    up: lag > 2 s -> 1.2x, lag > 4 s -> 1.35x.
 *
 * OUTPUT STREAM (v1.0.11 — selectable, was always the call stream):
 *  - USAGE_VOICE_COMMUNICATION (default): the system-capture mode.
 *    The capture only matches USAGE_MEDIA/GAME, so the dub voice is
 *    NOT re-captured (no echo loop). The call stream is quiet, so the
 *    track carries a LoudnessEnhancer (+8 dB).
 *  - USAGE_MEDIA: the WebAudio-tap and local-tap modes. The film
 *    sound comes from INSIDE the page / the ExoPlayer tap processor,
 *    never from the system capture — so no capture runs at all and
 *    the dub voice on MEDIA cannot be re-captured. Loud and on the
 *    stream the user's volume buttons already control; no enhancer
 *    (media is loud already, +8 dB would clip).
 *  [setOutputUsage] rebuilds the AudioTrack live (mode switch on tap
 *  fallback) WITHOUT clearing the hold queue — in-flight dubbed audio
 *  survives the switch.
 *
 * v1.0.9 — VOICE HOLD (ALDA mechanism, per burst): the translated
 * voice must NOT play the moment it arrives — it must wait until
 * (source utterance start + D), the moment the delayed picture
 * reaches that sentence. Each burst's hold (= D − latency of that
 * burst, recomputed at every burst start) is set by the service via
 * [setVoiceHoldMs]; chunks are queued in a [DelayedAudioQueue] with
 * that fixed due time and only written to the track once due. The
 * subtitle still shows when the voice STARTS PLAYING (the
 * onSpeechStarted callback fires when the first chunk is TAKEN from
 * the queue, i.e. after its hold), not when the chunk arrives.
 *
 * v1.0.17 — PLAY-START MEASUREMENT (the old delay was anchored on
 * ARRIVAL, not on sound). A chunk taken from the hold queue is
 * written to the AudioTrack, but it only SOUNDS once the hardware
 * drains the frames already queued ahead of it — the pipeline
 * (buffer backlog + hardware latency, typically 100–300 ms). The
 * old measurement assumed that pipeline was 0 and hid it inside a
 * fixed 2000 ms margin; the voice therefore always played
 * (pipeline) late against the picture, and no D could fix it
 * (the hold moves the voice by exactly as much as D moves the
 * picture). Now every burst's first chunk is measured: the service
 * calls [noteBurstStart] before the burst's first [playAudio], and
 * the player thread reports the real play start through
 * [onBurstPlayed] (burst seq, wall time the first frame sounded,
 * pipeline = play − due, estimated flag). Measurement uses
 * AudioTrack.getTimestamp(): at write time it predicts when the
 * chunk's first frame will render, then the thread polls the
 * playhead every loop tick until the frame position passes that
 * frame and reports the observed wall time (accurate to the ~5 ms
 * poll). If getTimestamp is unavailable (some OEM builds), the
 * fallback is due + queued audio + 30 ms hardware estimate, flagged
 * estimated=true so the diagnostics do not present it as measured.
 * v1.0.29 — TTS turns ARE measured now: [onTtsReadStart] fires at
 * the UtteranceProgressListener.onStart (burst play start) and
 * [onTtsReadDone] at onDone (burst end); the tracker turns those
 * into the play-anchored sync samples (lệch / lát-phát /
 * cuối-burst) and the translation-arrival latency into the EMA
 * sample that moves D. Before v1.0.29 the TTS path reported
 * nothing and D froze at its seed in Groq mode.
 */
class VoicePlayer(
    context: Context,
    private val onSpeechStarted: () -> Unit,
    /**
     * v1.0.29 — TTS read markers for the tracker (were a no-op
     * `onTtsStarted = {}` before, which is exactly why the
     * diagnostics showed 0 delay samples in Groq mode):
     * [onTtsReadStart] fires when a TTS utterance starts
     * sounding (utterance start wall, utterance end wall, play
     * wall, translation-arrival latency ms); [onTtsReadDone]
     * fires when it finishes (utterance start/end walls, end
     * wall). The service forwards them to the tracker's
     * noteTtsReadStart/noteTtsReadDone. A 0 utterance start
     * means "unknown turn" — the service then skips the
     * tracker report but the sentence still reads.
     */
    private val onTtsReadStart: (Long, Long, Long, Long) -> Unit = { _, _, _, _ -> },
    private val onTtsReadDone: (Long, Long, Long) -> Unit = { _, _, _ -> },
    /** v1.0.11 — output stream for this session (see class doc). */
    initialUsage: Int = AudioAttributes.USAGE_VOICE_COMMUNICATION,
    /**
     * v1.0.17 — per-burst play report: (burst seq, wall time the
     * burst's first frame actually sounded, pipeline ms =
     * play − (arrival + hold), true when the value is the
     * queue-based fallback instead of a getTimestamp measurement).
     * v1.0.18 — fifth value: the backlog (ms) already queued ahead
     * of the burst's first frame at write time.
     * v1.0.24 — sixth value: the MEASURED applied stretch speed
     * (playhead slope, [measuredSpeed]) at burst play, 0.0 when
     * not measured — the tracker divides the in-burst dub offset
     * by THIS, not by the target (HUD 1,50× trên ảnh 12:00 có thể
     * là số giả trong khi track kẹt 1,0×).
     */
    private val onBurstPlayed: (Long, Long, Long, Boolean, Long, Double) -> Unit = { _, _, _, _, _, _ -> },
    /**
     * v1.0.19 — TIME-STRETCH catch-up (the runaway-backlog fix).
     * Three callbacks into the tracker, all called on the player
     * thread:
     *  - [onPipelineSample]: every 20th chunk, the TYPICAL
     *    pipeline (render − due) so the tracker feeds its EMA
     *    with the mid-burst pipeline, not the burst-first one
     *    (which under-measures it ~10x).
     *  - [onWriteLate]: every chunk taken, how late the take was
     *    vs its due (take − due, ms). The tracker raises the
     *    stretch to 1.35x when the loop is >200 ms behind.
     *  - [onTrackLevel]: after every chunk write, the audio
     *    queued in the track (ms) and the buffer cap (ms). The
     *    tracker raises the stretch when the level is high.
     */
    private val onPipelineSample: (Long, Long) -> Unit = { _, _ -> },
    private val onWriteLate: (Long) -> Unit = { _ -> },
    private val onTrackLevel: (Long, Long) -> Unit = { _, _ -> },
    /**
     * v1.0.27 — fired once when the Android TTS init finishes
     * (ready = a Vietnamese voice was selected, status = the
     * "Giọng máy: …" line). The service shows the line on the
     * status row when ready == false, so a missing Vietnamese
     * voice is visible instead of reading in the wrong language
     * silently.
     */
    private val onTtsVoiceReady: (Boolean, String) -> Unit = { _, _ -> },
    /** v1.0.31 — user-settable stretch ceiling (Settings, default
     * 1.35x, may be lowered to 1.20x). [setPlaybackSpeed] clamps
     * to this, so a lowered ceiling is enforced even if the
     * tracker asks for more. */
    private val stretchCap: Double = 1.35
) {
    companion object {
        private const val TAG = "DubLive-Voice"

        /** v1.0.27 — Google TTS engine package: pinned when
         * installed, so the app uses the same engine the user
         * tested in the system TTS settings (the Settings sample
         * reads Vietnamese fine on this phone). */
        private const val GOOGLE_TTS_ENGINE = "com.google.android.tts"

        /**
         * v1.0.11 — the dub slider drives the SYSTEM volume of the
         * stream the voice is currently on: STREAM_VOICE_CALL in
         * capture mode, STREAM_MUSIC in tap mode (media). The service
         * picks the right one for the current audio mode
         * (DubbingService.applyDubStreamVolume); Settings sends
         * ACTION_APPLY_DUB_VOLUME so a mid-session drag lands on the
         * stream that is actually playing.
         */
        fun applyCallVolume(context: Context, pct: Int) {
            applyStreamVolume(context, AudioManager.STREAM_VOICE_CALL, pct)
        }

        /** v1.0.11 — dub slider -> media-stream volume (tap modes). */
        fun applyMediaVolume(context: Context, pct: Int) {
            applyStreamVolume(context, AudioManager.STREAM_MUSIC, pct)
        }

        private fun applyStreamVolume(context: Context, stream: Int, pct: Int) {
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
                val index = ((pct.coerceIn(0, 100) / 100f) * max).roundToInt().coerceIn(0, max)
                am.setStreamVolume(stream, index, AudioManager.FLAG_SHOW_UI)
            } catch (e: Exception) {
                Log.w(TAG, "setStreamVolume (dub voice) failed", e)
            }
        }

        /**
         * v1.0.10 — the dub voice used USAGE_VOICE_COMMUNICATION
         * always (the alarm option was removed at the user's request).
         * v1.0.11 — the usage is per-session now: the call stream in
         * system-capture mode, USAGE_MEDIA in the tap modes (no
         * capture runs there, so MEDIA cannot echo). Kept for
         * callers that need the capture-mode usage.
         */
        fun dubUsage(context: Context): Int =
            AudioAttributes.USAGE_VOICE_COMMUNICATION

        /**
         * v1.0.29 — the Google TTS engine package, or null. Moved
         * here from the instance method so Settings can reuse the
         * same detection (the voice picker enumerates voices from
         * a throwaway Google-engine instance). Same two checks as
         * v1.0.28: PackageManager first (works now that the
         * manifest declares <queries>), then the engines list
         * from a throwaway instance (getEngines is an INSTANCE
         * method — there is no static one).
         */
        fun findGoogleEnginePackage(context: Context): String? {
            @Suppress("DEPRECATION")
            try {
                context.packageManager.getPackageInfo(GOOGLE_TTS_ENGINE, 0)
                    ?.let { return GOOGLE_TTS_ENGINE }
            } catch (_: Exception) {
                // fall through to the engines probe
            }
            try {
                val probe = TextToSpeech(context.applicationContext, null)
                try {
                    if (probe.engines?.any { it.name == GOOGLE_TTS_ENGINE } == true) {
                        return GOOGLE_TTS_ENGINE
                    }
                } finally {
                    try { probe.shutdown() } catch (_: Exception) { }
                }
            } catch (e: Exception) {
                Log.w(TAG, "getEngines probe failed", e)
            }
            return null
        }

        /**
         * v1.0.29 — list the Vietnamese voices of the Google TTS
         * engine for the Settings voice picker. Runs on a
         * background thread (TTS init is async): creates a
         * throwaway Google-engine instance, waits at most 5 s
         * for init, returns the vi voices sorted best-first
         * (same order as [pickBestVietnameseVoice]), and shuts
         * the instance down. Empty list when Google TTS is
         * missing or init times out — the picker then shows
         * only "Tự động".
         */
        fun listGoogleVietnameseVoices(context: Context): List<Voice> {
            val engine = findGoogleEnginePackage(context) ?: return emptyList()
            val latch = CountDownLatch(1)
            var tts: TextToSpeech? = null
            try {
                tts = TextToSpeech(context.applicationContext, { latch.countDown() }, engine)
                if (!latch.await(5L, TimeUnit.SECONDS)) return emptyList()
                val t = tts ?: return emptyList()
                return pickBestVietnameseVoiceOrder(
                    t.voices?.filter { it.locale.language == "vi" } ?: emptyList()
                )
            } catch (e: Exception) {
                Log.w(TAG, "listGoogleVietnameseVoices failed", e)
                return emptyList()
            } finally {
                try { tts?.shutdown() } catch (_: Exception) { }
            }
        }

        /** v1.0.29 — one line per voice in the Settings picker:
         * the engine's voice name plus whether it needs network
         * and its quality band, so the user can tell the neural
         * voices apart from the generic "vi-VN-language". */
        fun voiceDisplayName(v: Voice): String {
            val net = if (v.isNetworkConnectionRequired()) "cần mạng" else "offline"
            val q = when {
                v.quality >= 500 -> "chất lượng rất cao"
                v.quality >= 400 -> "chất lượng cao"
                v.quality >= 300 -> "chất lượng thường"
                else -> "chất lượng thấp"
            }
            return "${v.name} ($net, $q)"
        }

        /**
         * v1.0.29 — best-first order for Vietnamese voices.
         * The generic "vi-VN-language" is a local voice of
         * NORMAL quality; the neural/network voices of the
         * Google engine are HIGH/VERY_HIGH quality and sound
         * clearly better (user 19:32: "giọng không hay lắm" on
         * the generic voice), and the app is online during
         * dubbing anyway (Groq/Gemini need the network), so
         * quality now outranks offline-ness: Google name first,
         * then quality descending, then offline first only as a
         * tiebreak. v1.0.27/28 had offline before quality and
         * therefore always landed on the generic voice.
         */
        fun pickBestVietnameseVoiceOrder(viVoices: List<Voice>): List<Voice> =
            viVoices.sortedWith(
                compareByDescending<Voice> { it.name.contains("google", ignoreCase = true) }
                    .thenByDescending { it.quality }
                    .thenBy { it.isNetworkConnectionRequired() }
            )
    }

    private val appContext = context.applicationContext

    /**
     * v1.0.11 — current output stream. Changed live by
     * [setOutputUsage] on a mode switch (tap -> capture fallback);
     * the hold queue survives the rebuild.
     */
    var outputUsage: Int = initialUsage
        private set

    /**
     * v1.0.9 — the dubbed voice waits behind its burst hold instead of
     * playing on arrival. [currentHoldMs] is set by the service at
     * every burst start (hold = D − latency of that burst); each chunk
     * enqueued by [playAudio] is due at arrival + that hold. A later
     * burst's different hold never retimes chunks already queued —
     * the queue stores a fixed due time per block.
     *
     * v1.0.19 — staleMs 700 (was the 500 default): a chunk >700 ms
     * overdue is dropped instead of played late. The sim showed
     * 500 ms drops 7.2% of the audio at a 2.5x generation burst,
     * 700 ms drops 3.1% and the 1.5x sync stays <500 ms, while
     * 1000 ms breaks the 1.5x sync (511 ms). Only the dub voice
     * gets 700 ms — the background player's queue keeps 500 ms.
     * v1.0.31 — staleMs 1100 (stutter cause #2): on 4G a chunk
     * arriving 700–1100 ms late was dropped and the tail of the
     * sentence was cut. 1100 ms is the middle of the audit's
     * 1000–1200 ms range; the old sim warning (1000 ms breaks
     * 1.5x sync) is bounded by the 1.35x stretch + the D
     * adaptation, and the visible symptom (cut tails) was worse
     * than the sim's 11 ms overshoot. The jitter buffer (30 ms)
     * re-times chunks inside a burst so the extra 400 ms is
     * rarely spent.
     */
    private val holdQueue = DelayedAudioQueue(staleMs = 1100L, jitterBufferMs = 30L)
    /** v1.0.21 (21d) — dubbed-voice chunks dropped by the hold
     * queue (overdue >1100 ms since v1.0.31, or evicted past the
     * cap) this session, for the diagnostics HUD. */
    val droppedChunks: Int get() = holdQueue.droppedBlocks
    /** v1.0.31 — AudioTrack underruns this session (the track
     * starved: the player loop had nothing to write). Sampled
     * every 20th chunk in the player loop; the service shows
     * the count on the main HUD. getUnderrunCount is API 24+,
     * minSdk 26. */
    @Volatile var underrunCount = 0
        private set
    private var lastUnderrunSeen = 0
    @Volatile private var currentHoldMs = 0L
    private var audioTrack: AudioTrack? = null
    /**
     * v1.0.7 — LoudnessEnhancer on the dub AudioTrack: the call stream
     * is quiet even at max index on this user's phone, and track gain
     * is already at its 1.0f ceiling. The enhancer boosts beyond that
     * (+8 dB target) while staying on the same stream. Released in
     * stop(); never allowed to crash start() (gain fallbacks 800→500→0).
     * TTS has no public audio-session id, so it gets no enhancer — it
     * is only the fallback path anyway.
     */
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var playerThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var speechStartedSignalled = false
    /**
     * v1.0.5 — when the last dubbed audio chunk was taken from the
     * queue (Live audio) or TTS started. The service's duck ticker
     * reads isSpeaking(): the original audio is only ducked while the
     * dub voice is REALLY playing, and returns to 100% 1.5 s after it
     * stops — v1.0.4 ducked once forever, so the user could never hear
     * the original sound again.
     */
    @Volatile private var lastDubAudioAtMs = 0L

    // ---- v1.0.17 — per-burst play measurement ----
    /**
     * The service calls [noteBurstStart] before the burst's first
     * [playAudio]; the note is attached to the next chunk enqueued
     * (chunks are FIFO, so the burst's first chunk is identified by
     * its enqueue index). The player thread confirms the play start
     * by polling the AudioTrack playhead until the chunk's first
     * frame has rendered. All three structures are touched from the
     * Live thread (note/playAudio) and the player thread (take/
     * confirm) — guarded by [measureLock].
     */
    private val measureLock = Any()
    private data class BurstStartInfo(
        val seq: Long,
        val arrivalWallMs: Long,
        val holdMs: Long,
        val chunkIndex: Long
    )
    private data class PendingConfirm(
        val seq: Long,
        val dueWallMs: Long,
        val firstFrame: Long,
        val queuedAtWallMs: Long,
        val predictedPlayWallMs: Long?,
        val predictedEstimated: Boolean,
        /** v1.0.18 — audio already queued ahead of this burst's
         * first frame at write time (ms), for the diagnostics. */
        val backlogMs: Long,
        val arrivalWallMs: Long,
        val holdMs: Long
    )
    private var chunksAdded = 0L
    private var chunksTaken = 0L
    private var totalFramesWritten = 0L
    private var pendingBurstNote: BurstStartInfo? = null
    private val burstStartQueue = ArrayDeque<BurstStartInfo>()
    private var pendingConfirm: PendingConfirm? = null
    /** A playhead confirmation not seen within this long falls back
     * to the timestamp prediction made at write time. */
    private val CONFIRM_TIMEOUT_MS = 2000L
    /** Hardware latency assumed by the fallback estimate (no
     * getTimestamp available). */
    private val FALLBACK_HW_MS = 30L
    /** v1.0.18 — max bytes per AudioTrack.write() call (50 ms of
     * 24 kHz mono 16-bit audio): the playhead poll runs between
     * slices, so it is never starved longer than ~50 ms. */
    private val SLICE_BYTES = 2400
    /**
     * v1.0.19 — TIME-STRETCH (AudioTrack.setPlaybackParams, Sonic
     * inside the framework: speed up without changing pitch).
     * The tracker asks for 1.0–1.35x; the service calls
     * [setPlaybackSpeed] and the player loop applies it. The
     * pending speed is applied in the player thread (not in the
     * setter) so a track rebuild never races a setPlaybackParams
     * call on a dead track.
     * v1.0.24 — [stretchSupported] is NO LONGER false forever:
     * every buildTrack (new track) retries stretch once; only if
     * setPlaybackParams throws again does it go false — and then
     * only for that track. The old behaviour (one throw → stuck
     * at 1.0x forever, silently) is the #1 suspect for the
     * ~1800 ms unexplained term on the 12:00 photo.
     */
    @Volatile private var pendingSpeed = 1.0
    @Volatile private var currentSpeed = 1.0
    @Volatile private var stretchSupported = true
    /** v1.0.24 — THIẾT BỊ ĐO TỐC ĐỘ ÁP DỤNG THẬT (port từ v1.0.23,
     * chỉ đo — đóng số hạng ~1800 ms chưa giải thích được trên
     * ảnh 12:00, khi HUD in 1,50× nhưng không ai biết track thật
     * chạy bao nhiêu):
     *  - [appliedSpeedReadback]: tốc độ đọc lại từ
     *    track.playbackParams ngay sau setPlaybackParams.
     *  - [appliedSpeedMismatch]: readback lệch target >0,02.
     *  - [measuredSpeed]: tốc độ thật đo bằng độ dốc playhead
     *    (dFrames/dWall/24000) trên cửa sổ 2 s, null khi không
     *    phát/không đo được. framePosition đếm frame ĐẦU RA sau
     *    stretch nên độ dốc chính là tốc độ thật — không cần ánh
     *    xạ input/output.
     *  - stretchSupported=false KHÔNG còn vĩnh viễn: mỗi lần
     *    buildTrack (track mới) thử lại một lần; chỉ khi throw
     *    tiếp mới lại false.
     */
    @Volatile private var appliedSpeedReadback = 1.0
    @Volatile private var appliedSpeedMismatch = false
    @Volatile private var stretchUnsupportedLogged = false
    private val speedSamples = ArrayDeque<Pair<Long, Long>>()
    private var lastSpeedSampleAtMs = 0L
    @Volatile private var measuredSpeedValue: Double? = null
    /** Tốc độ thật đang phát (độ dốc playhead), null khi chưa đo được. */
    val measuredSpeed: Double? get() = measuredSpeedValue
    /** Tốc độ đọc lại từ track sau lần setPlaybackParams gần nhất. */
    val appliedSpeed: Double get() = appliedSpeedReadback
    /** True khi readback lệch target >0,02. */
    val isAppliedSpeedMismatch: Boolean get() = appliedSpeedMismatch
    /** v1.0.19 — how often a mid-burst pipeline sample is taken
     * (every 20th chunk ≈ every 10 s of dub). */
    private val PIPELINE_SAMPLE_EVERY = 20
    private var chunksSincePipelineSample = 0
    /**
     * v1.0.19 — the framework's minimum buffer (bytes) and the
     * buffer actually built (bytes), for the diagnostics/log. The
     * honest hardware floor: at minBuf 32 KB the pipeline cannot
     * go below ~682 ms, and the dynamic margin must be built from
     * the MEASURED pipeline, not from the sim's 100–300 ms hope.
     */
    @Volatile var minBufferBytes = 0
        private set
    @Volatile var bufferBytes = 0
        private set

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

    // ---- v1.0.27 — Android TTS: explicit Vietnamese voice ----
    /**
     * v1.0.27 — root cause of the Groq-mode "đọc tiếng gì đâu"
     * (verified by reading this file, not by guessing):
     *  (a) init only called setLanguage(Locale("vi","VN")) once
     *      and merely logged on LANG_MISSING_DATA / NOT_SUPPORTED
     *      — it never selected a Voice with setVoice(), never
     *      checked that setLanguage actually returned AVAILABLE,
     *      and never told the user. speak() then reads Vietnamese
     *      text with the engine's default voice (Chinese on this
     *      OriginOS phone) and no error is raised anywhere.
     *  (b) TextToSpeech was created with NO engine — the ROM's
     *      default engine need not be the Google engine the user
     *      tested in system Settings (where the Vietnamese sample
     *      DOES read correctly).
     *  (c) speakWithAndroidTts returned silently when TTS had not
     *      finished init yet (async) — sentences arriving early
     *      were dropped without a sound.
     *  (d) speakText tried Gemini TTS FIRST even with a WRONG
     *      Gemini key (the user's deliberate trick to force Groq),
     *      paying several failed 401 round trips before the
     *      device voice got its turn.
     * Fixes: pin the Google engine when installed; enumerate
     * tts.voices and setVoice() one Vietnamese voice explicitly
     * (Google voice first); ttsReady only when setLanguage
     * returns AVAILABLE / COUNTRY_AVAILABLE; sentences arriving
     * before init completes are QUEUED and spoken after init;
     * Gemini TTS is gone from the read path entirely.
     * [ttsVoiceStatus] is the one-line diagnosis shown on the
     * HUD/status: "engine / voice / setLanguage=result", or a
     * plain-language error when no Vietnamese voice exists.
     *
     * v1.0.28 — the "pin Google" above NEVER RAN on the user's
     * phone: useGoogleEngine() used getPackageInfo(), which on
     * Android 11+ (targetSdk 34) throws NameNotFoundException
     * for any package not listed in <queries>, and the manifest
     * had no <queries> — so it always returned false, the app
     * used the default engine, HUD showed "mặc định / vi /
     * LANG_AVAILABLE" and the voice still read Vietnamese text
     * in the wrong language (user 19:04: "Không mặc định nên
     * nó đọc chữ gì đâu. chọn google đi"; 19:09: the phone is
     * a Chinese-market iQOO Z9 Turbo, its default engine is a
     * Chinese engine that reads Vietnamese as nonsense, while
     * Google TTS IS installed and set as the system preferred
     * engine). Fixed by adding the <queries> entry to the
     * manifest (so getPackageInfo sees Google TTS again) plus
     * a getEngines() probe from a throwaway TTS instance as a
     * second opinion — getEngines() is an INSTANCE method, not
     * static (build 1 failed on exactly that); Google is now
     * mandatory — no Google engine means a plain HUD error,
     * never a silent default-engine fallback (the only fallback
     * left is a Google init failure, loudly labelled on the
     * HUD with the real default engine package).
     */
    @Volatile var ttsEngineName: String = "?"
        private set
    @Volatile var ttsVoiceName: String? = null
        private set
    @Volatile var ttsVoiceStatus: String = "đang khởi tạo…"
        private set
    private val ttsPendingLock = Any()
    /** v1.0.29 — a sentence that arrived before TTS finished
     * init, with the turn context the tracker needs
     * (utterance start/end walls + the translation arrival
     * latency). Read when init completes, never dropped
     * silently. */
    private data class PendingTts(
        val text: String,
        val lagMs: Long,
        val utteranceStartMs: Long,
        val utteranceEndMs: Long,
        val arrivalLatencyMs: Long
    )
    private val ttsPending = ArrayDeque<PendingTts>()
    /** v1.0.29 — utteranceId -> turn context for the
     * UtteranceProgressListener: onStart/onDone fire per
     * utterance (QUEUE_ADD plays them in order), so the
     * tracker report for each read carries its own turn.
     * Entries are removed on onDone/onError. */
    private data class TtsTurn(
        val utteranceStartMs: Long,
        val utteranceEndMs: Long,
        val arrivalLatencyMs: Long
    )
    private val ttsTurnByUtterance = mutableMapOf<String, TtsTurn>()
    private var ttsEngineTriedFallback = false
    // v1.0.28 — true while the TTS actually runs on the Google
    // engine; false only on the labelled default-engine retry
    // after a Google init failure.
    private var ttsUsingGoogle = false

    init {
        // v1.0.28 — Google engine is mandatory for reading:
        // the system default engine reads Vietnamese text in
        // the wrong language on this phone (user: "Không mặc
        // định nên nó đọc chữ gì đâu. chọn google đi").
        // If Google TTS is not visible, say so plainly instead
        // of silently falling back to the default engine.
        if (findGoogleEnginePackage() != null) {
            createTts(useGoogle = true)
        } else {
            ttsReady = false
            ttsVoiceStatus = "CHƯA CÓ giọng Google: không thấy engine Google TTS (com.google.android.tts) — mở Cài đặt hệ thống > Chuyển văn bản thành lời nói để bật/cài Google TTS; app không dùng engine mặc định để tránh đọc sai tiếng"
            Log.w(TAG, "Giọng máy: $ttsVoiceStatus")
            try { onTtsVoiceReady(false, ttsVoiceStatus) } catch (_: Exception) { }
        }
    }

    /** v1.0.28 — find the Google TTS engine WITHOUT relying on
     * PackageManager visibility. (v1.0.29: the detection moved
     * to the companion so Settings can reuse it; this delegates
     * to it.) */
    private fun findGoogleEnginePackage(): String? =
        findGoogleEnginePackage(appContext)

    /** v1.0.28 — create the TextToSpeech with the Google engine
     * (mandatory; see init). The ONLY fallback to the default
     * engine is when the Google engine itself fails to init or
     * to be created — and that is labelled loudly on the HUD
     * ("mặc định (DỰ PHÒNG — Google lỗi khởi tạo) <package>")
     * so the user can see it, never silently. */
    private fun createTts(useGoogle: Boolean) {
        ttsUsingGoogle = useGoogle
        ttsEngineName = if (useGoogle) "Google $GOOGLE_TTS_ENGINE"
            else "mặc định (DỰ PHÒNG — Google lỗi khởi tạo)"
        val listener = TextToSpeech.OnInitListener { status ->
            try {
                if (status != TextToSpeech.SUCCESS) {
                    if (useGoogle && !ttsEngineTriedFallback) {
                        ttsEngineTriedFallback = true
                        Log.w(TAG, "Google TTS init failed (status=$status), retrying with default engine")
                        try { tts?.shutdown() } catch (_: Exception) { }
                        tts = null
                        createTts(false)
                        return@OnInitListener
                    }
                    ttsReady = false
                    ttsVoiceStatus = "CHƯA CÓ giọng tiếng Việt: TTS lỗi khởi tạo (status=$status)"
                    Log.w(TAG, "Giọng máy: $ttsVoiceStatus")
                    try { onTtsVoiceReady(false, ttsVoiceStatus) } catch (_: Exception) { }
                    return@OnInitListener
                }
                finishTtsInit()
            } catch (e: Exception) {
                Log.w(TAG, "TTS init callback failed", e)
                ttsReady = false
                ttsVoiceStatus = "CHƯA CÓ giọng tiếng Việt: TTS lỗi khởi tạo (${e.message})"
                try { onTtsVoiceReady(false, ttsVoiceStatus) } catch (_: Exception) { }
            }
        }
        val created: TextToSpeech? = try {
            if (useGoogle) TextToSpeech(appContext, listener, GOOGLE_TTS_ENGINE)
            else TextToSpeech(appContext, listener)
        } catch (e: Exception) {
            Log.w(TAG, "TextToSpeech creation failed", e)
            if (useGoogle && !ttsEngineTriedFallback) {
                ttsEngineTriedFallback = true
                createTts(false)
                return
            }
            ttsVoiceStatus = "CHƯA CÓ giọng tiếng Việt: không tạo được TTS (${e.message})"
            try { onTtsVoiceReady(false, ttsVoiceStatus) } catch (_: Exception) { }
            null
        }
        tts = created
    }

    /** v1.0.27 — TTS init succeeded: pick one Vietnamese voice
     * explicitly and prove setLanguage() really worked. Called
     * on the TTS init callback thread. */
    private fun finishTtsInit() {
        val t = tts ?: run {
            ttsReady = false
            ttsVoiceStatus = "CHƯA CÓ giọng tiếng Việt: TTS null sau init"
            try { onTtsVoiceReady(false, ttsVoiceStatus) } catch (_: Exception) { }
            return
        }
        val viVoices = try {
            t.voices?.filter { it.locale.language == "vi" } ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "tts.voices failed", e)
            emptyList()
        }
        // v1.0.29 — the voice the user picked in Settings wins
        // when it is still installed; otherwise the best-first
        // order (Google name, then quality DESC, then offline
        // as tiebreak — see pickBestVietnameseVoiceOrder). The
        // old v1.0.27/28 order put offline before quality and
        // always landed on the generic "vi-VN-language"
        // (NORMAL quality); the neural/network voices are
        // HIGH/VERY_HIGH quality and sound clearly better
        // (user 19:32: "giọng không hay lắm").
        val savedName = Prefs.ttsVoiceName(appContext)
        val chosen = if (savedName.isNotEmpty()) {
            viVoices.firstOrNull { it.name == savedName }
                ?: pickBestVietnameseVoiceOrder(viVoices).firstOrNull()
        } else {
            pickBestVietnameseVoiceOrder(viVoices).firstOrNull()
        }
        val langResult = try {
            t.setLanguage(Locale("vi", "VN"))
        } catch (e: Exception) {
            Log.w(TAG, "setLanguage failed", e)
            TextToSpeech.LANG_NOT_SUPPORTED
        }
        val langOk = langResult == TextToSpeech.LANG_AVAILABLE ||
            langResult == TextToSpeech.LANG_COUNTRY_AVAILABLE
        if (chosen != null) {
            try {
                t.setVoice(chosen)
            } catch (e: Exception) {
                Log.w(TAG, "setVoice failed", e)
            }
            ttsVoiceName = chosen.name
        }
        ttsReady = langOk
        // v1.0.28 — on the labelled default-engine retry, show
        // the ACTUAL default engine package on the HUD
        // (getDefaultEngine, API 26+, minSdk is 26) so the user
        // can see exactly which engine is reading.
        if (!ttsUsingGoogle) {
            val defPkg = try { t.defaultEngine } catch (_: Exception) { null }
            if (defPkg != null) {
                ttsEngineName = "mặc định (DỰ PHÒNG — Google lỗi khởi tạo) $defPkg"
            }
        }
        ttsVoiceStatus = if (langOk) {
            "$ttsEngineName / ${chosen?.name ?: "giọng vi mặc định của engine"} / setLanguage=${langResultName(langResult)}"
        } else {
            "CHƯA CÓ giọng tiếng Việt (setLanguage=${langResultName(langResult)}) — mở Cài đặt hệ thống > Chuyển văn bản thành lời nói > Cài đặt giọng nói để tải giọng Tiếng Việt"
        }
        Log.i(TAG, "Giọng máy: $ttsVoiceStatus")
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val nowMs = System.currentTimeMillis()
                lastDubAudioAtMs = nowMs
                // v1.0.29 — a TTS read started: report the burst
                // play start to the tracker (utterance walls +
                // arrival latency travel with the utteranceId).
                // No flag guard: onStart fires once per utterance.
                val turn = synchronized(ttsTurnByUtterance) {
                    ttsTurnByUtterance[utteranceId]
                }
                if (turn != null && turn.utteranceStartMs > 0L) {
                    try {
                        onTtsReadStart(
                            turn.utteranceStartMs, turn.utteranceEndMs,
                            nowMs, turn.arrivalLatencyMs
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "onTtsReadStart failed", e)
                    }
                }
            }

            override fun onDone(utteranceId: String?) {
                // v1.0.29 — the read finished: report the burst
                // end so the tracker records the end lateness
                // (cuối-burst). The entry is removed here.
                val turn = synchronized(ttsTurnByUtterance) {
                    ttsTurnByUtterance.remove(utteranceId)
                }
                if (turn != null && turn.utteranceStartMs > 0L && turn.utteranceEndMs > 0L) {
                    try {
                        onTtsReadDone(
                            turn.utteranceStartMs, turn.utteranceEndMs,
                            System.currentTimeMillis()
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "onTtsReadDone failed", e)
                    }
                }
            }

            override fun onError(utteranceId: String?) {
                // v1.0.29 — drop the turn's context (no read, no
                // tracker report) and log it: a silent onError
                // used to hide a dead voice completely.
                synchronized(ttsTurnByUtterance) {
                    ttsTurnByUtterance.remove(utteranceId)
                }
                Log.w(TAG, "TTS utterance error: $utteranceId")
            }
        })
        try { onTtsVoiceReady(langOk, ttsVoiceStatus) } catch (_: Exception) { }
        if (langOk) flushPendingTts()
    }

    private fun langResultName(code: Int): String = when (code) {
        TextToSpeech.LANG_AVAILABLE -> "LANG_AVAILABLE"
        TextToSpeech.LANG_COUNTRY_AVAILABLE -> "LANG_COUNTRY_AVAILABLE"
        TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE -> "LANG_COUNTRY_VAR_AVAILABLE"
        TextToSpeech.LANG_MISSING_DATA -> "LANG_MISSING_DATA"
        TextToSpeech.LANG_NOT_SUPPORTED -> "LANG_NOT_SUPPORTED"
        else -> "code=$code"
    }

    /** v1.0.27 — speak the sentences that arrived while TTS was
     * still initialising (previously dropped silently). */
    private fun flushPendingTts() {
        val pending = synchronized(ttsPendingLock) {
            val list = ttsPending.toList()
            ttsPending.clear()
            list
        }
        for (p in pending) {
            try {
                speakWithAndroidTts(p.text, p.lagMs, p.utteranceStartMs, p.utteranceEndMs, p.arrivalLatencyMs)
            } catch (e: Exception) {
                Log.w(TAG, "flush pending TTS failed", e)
            }
        }
    }

    fun start() {
        if (running) return
        buildTrack()
    }

    /**
     * v1.0.11 — build (or rebuild) the AudioTrack + playback thread
     * for the current [outputUsage]. The hold queue is NOT touched:
     * chunks queued before a mode switch keep playing after it.
     * The LoudnessEnhancer only applies to the call stream — the
     * media stream is loud already and +8 dB would clip it.
     */
    private fun buildTrack() {
        val attrs = AudioAttributes.Builder()
            .setUsage(outputUsage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(24000)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = try {
            val minBuf = AudioTrack.getMinBufferSize(
                24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            // v1.0.18 — the buffer was minBuf*4 (64 KB = 1365 ms of
            // audio at minBuf 16 KB: the 1438 ms pipeline spike on
            // the 27/11 device photos matches 1365 + ~70 ms
            // hardware/poll). Now max(minBuf, min(minBuf*2, 12000 B))
            // — cap 250 ms, never below the framework minimum.
            // At minBuf 16 KB the buffer stays 16 KB (341 ms, the
            // framework floor); at 4 KB it is 8 KB (170 ms).
            // v1.0.31 — buffer ~500 ms (stutter cause #4): the
            // 170–341 ms buffer starved on 4G jitter (Live chunks
            // arrive in bursts). Floor is now 24 KB = 500 ms at
            // 24 kHz mono 16-bit (48 bytes/ms), still capped by
            // the framework minimum when that is larger. The
            // extra ~160–330 ms of queue depth is absorbed by
            // the D adaptation (the track level is measured, not
            // assumed).
            val bufBytes = if (minBuf > 0) {
                maxOf(minBuf, 24000)
            } else {
                24000
            }
            // v1.0.19 — remember the floor for the diagnostics/log:
            // the device's minBuf is the honest pipeline floor.
            minBufferBytes = if (minBuf > 0) minBuf else 0
            bufferBytes = bufBytes
            Log.i(TAG, "AudioTrack minBuf=%d B (%d ms) buf=%d B (%d ms)"
                .format(minBufferBytes, minBufferBytes / 48,
                    bufferBytes, bufferBytes / 48))
            // v1.0.31 — PERFORMANCE_MODE_LOW_LATENCY like the
            // original-audio track (DelayedBackgroundPlayer): the
            // dub track never had it, so writes could wait on
            // the mixer. If the device rejects the mode (some
            // reject it with a large buffer), fall back to a
            // plain build — never fail the whole track.
            val baseBuilder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            try {
                baseBuilder.setPerformanceMode(
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                ).build()
            } catch (e: Exception) {
                Log.w(TAG, "LOW_LATENCY mode rejected, building plain track", e)
                baseBuilder.setPerformanceMode(
                    AudioTrack.PERFORMANCE_MODE_NONE
                ).build()
            }
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack creation failed", e)
            null
        } ?: return
        try {
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                try { track.release() } catch (_: Exception) { }
                return
            }
            track.play()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack.play failed", e)
            try { track.release() } catch (_: Exception) { }
            return
        }
        audioTrack = track
        running = true
        // v1.0.24 — track MỚI = thử lại stretch một lần: false cũ
        // chỉ áp cho track đã chết (setPlaybackParams throw một
        // lần → kẹt 1,0× vĩnh viễn, không chỗ nào set lại true —
        // ứng viên số 1 cho số hạng ~1800 ms trên ảnh 12:00).
        // Nếu máy thật sự không hỗ trợ, lần áp đầu tiên sẽ throw
        // lại và false như cũ — nhưng ít nhất mỗi rebuild được
        // một cơ hội, và HUD (isStretchSupported) nói rõ trạng
        // thái thay vì im lặng.
        stretchSupported = true
        stretchUnsupportedLogged = false
        appliedSpeedReadback = 1.0
        appliedSpeedMismatch = false
        synchronized(speedSamples) { speedSamples.clear() }
        measuredSpeedValue = null
        try { track.setVolume(1.0f) } catch (_: Exception) { }
        // v1.0.7 — LoudnessEnhancer: boost the dub voice beyond the
        // 1.0f gain ceiling (+8 dB target). Try 800 mB, then 500, then
        // 0 (enabled but no gain); any failure just means no boost —
        // start() must never die here. v1.0.11 — call stream only:
        // on USAGE_MEDIA the enhancer would clip a stream that is
        // already loud.
        if (outputUsage == AudioAttributes.USAGE_VOICE_COMMUNICATION) {
            try {
                val enhancer = try { LoudnessEnhancer(track.audioSessionId) } catch (e: Exception) { null }
                if (enhancer != null) {
                    var applied = false
                    for (gain in intArrayOf(800, 500, 0)) {
                        try {
                            enhancer.setTargetGain(gain)
                            enhancer.enabled = true
                            applied = true
                            Log.i(TAG, "LoudnessEnhancer on, targetGain=$gain mB")
                            break
                        } catch (e: Exception) {
                            Log.w(TAG, "LoudnessEnhancer gain $gain failed", e)
                        }
                    }
                    if (applied) {
                        loudnessEnhancer = enhancer
                    } else {
                        try { enhancer.release() } catch (_: Exception) { }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "LoudnessEnhancer setup failed", e)
                loudnessEnhancer = null
            }
        }
        playerThread = Thread({
            while (running) {
                try {
                    // v1.0.19 — apply the pending time-stretch speed
                    // (the service pushes the tracker's target; the
                    // setter only stores it, the loop applies it so
                    // a rebuild never races setPlaybackParams on a
                    // dead track). setPlaybackParams is Sonic inside
                    // the framework: faster without changing pitch.
                    applyPendingSpeed()
                    // v1.0.24 — tốc độ thật bằng độ dốc playhead
                    // (mỗi vòng lặp, throttle 50 ms bên trong).
                    samplePlayheadForSpeed()
                    // v1.0.17 — even with no chunk due, poll the
                    // playhead: a burst-start confirmation may be
                    // waiting for its first frame to render.
                    confirmPlayStart()
                    val takeNow = System.currentTimeMillis()
                    val dueInfo = holdQueue.pollDueInfo(takeNow, 0L)
                    if (dueInfo == null) {
                        try {
                            Thread.sleep(5)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    val chunk = dueInfo.first
                    val dueMs = dueInfo.second
                    // v1.0.19 — loop lateness (take − due): how far
                    // behind the player loop is. The tracker raises
                    // the stretch to 1.35x when this exceeds 200 ms
                    // (a 2.5x generation burst sits at ~330 ms
                    // median, a 1.5x one at ~40 ms).
                    try { onWriteLate((takeNow - dueMs).coerceAtLeast(0L)) } catch (_: Exception) { }
                    lastDubAudioAtMs = takeNow
                    if (!speechStartedSignalled) {
                        speechStartedSignalled = true
                        try { onSpeechStarted() } catch (_: Exception) { }
                    }
                    // v1.0.17 — is this chunk a burst's first one?
                    // Its enqueue index matches the burst-start note
                    // the service attached before playAudio().
                    val chunkIndex = synchronized(measureLock) {
                        val idx = chunksTaken
                        chunksTaken++
                        idx
                    }
                    val burstStart = synchronized(measureLock) {
                        // Drop notes for chunks that never arrived
                        // (e.g. a burst noted but never played).
                        while (burstStartQueue.isNotEmpty() &&
                            burstStartQueue.first().chunkIndex < chunkIndex
                        ) {
                            burstStartQueue.removeFirst()
                        }
                        if (burstStartQueue.isNotEmpty() &&
                            burstStartQueue.first().chunkIndex == chunkIndex
                        ) {
                            burstStartQueue.removeFirst()
                        } else {
                            null
                        }
                    }
                    val track = audioTrack
                    val firstFrame = totalFramesWritten
                    // v1.0.18 — the backlog ahead of this chunk's
                    // first frame, read from the playhead BEFORE
                    // writing (the tracker shows it as "chờ Z ms"
                    // so a big pipeline can be told apart: backlog
                    // vs hardware). Null playhead = unknown.
                    val backlogMs = try {
                        val head = readPlayhead()
                        if (head != null) {
                            maxOf(0L, ((firstFrame - head.first) * 1000L) / 24000L)
                        } else {
                            0L
                        }
                    } catch (_: Exception) {
                        0L
                    }
                    // v1.0.18 — write in <=2400 B (50 ms) slices
                    // with confirmPlayStart() between slices. The
                    // old code wrote a whole chunk in ONE blocking
                    // write() while confirmPlayStart() only ran at
                    // the top of the loop — the playhead poll was
                    // STARVED for the whole blocking write and the
                    // observed play wall was late by the block
                    // duration (the 1438 ms spike). A slice blocks
                    // at most ~50 ms, so the poll is never starved
                    // longer than that.
                    var writtenBytes = 0
                    if (track != null) {
                        var off = 0
                        while (off < chunk.size) {
                            val n = minOf(SLICE_BYTES, chunk.size - off)
                            try {
                                track.write(chunk, off, n)
                                writtenBytes += n
                            } catch (_: Exception) {
                                break
                            }
                            off += n
                            if (off < chunk.size) confirmPlayStart()
                        }
                    }
                    totalFramesWritten += (writtenBytes / 2).toLong()
                    // v1.0.19 — post-write track level + mid-burst
                    // pipeline sample. The level after this write is
                    // the audio queued in the track; the backlog
                    // ahead of THIS chunk's first frame is the level
                    // minus the chunk just written (the chunk sits
                    // at the END of the queue). Its first frame
                    // renders after that backlog drains at the
                    // current stretch speed, plus hardware — so the
                    // typical pipeline is (now − due) + backlog /
                    // speed + HW. Every 20th chunk this feeds the
                    // tracker's pipeline EMA (the burst-first
                    // pipeline under-measures the typical one ~10x).
                    val writeDoneWall = System.currentTimeMillis()
                    val chunkMs = (writtenBytes / 2L * 1000L) / 24000L
                    val capMs = if (bufferBytes > 0) bufferBytes / 48L else 0L
                    val levelAfterMs = try {
                        val head = readPlayhead()
                        if (head != null) {
                            maxOf(0L, ((totalFramesWritten - head.first) * 1000L) / 24000L)
                        } else {
                            backlogMs + chunkMs
                        }
                    } catch (_: Exception) {
                        backlogMs + chunkMs
                    }
                    try { onTrackLevel(levelAfterMs, capMs) } catch (_: Exception) { }
                    chunksSincePipelineSample++
                    if (chunksSincePipelineSample >= PIPELINE_SAMPLE_EVERY) {
                        chunksSincePipelineSample = 0
                        val aheadMs = maxOf(0L, levelAfterMs - chunkMs)
                        val speed = currentSpeed.coerceAtLeast(1.0)
                        val pipeSample = (writeDoneWall - dueMs +
                            (aheadMs / speed).toLong() + FALLBACK_HW_MS)
                            .coerceAtLeast(0L)
                        try { onPipelineSample(pipeSample, backlogMs) } catch (_: Exception) { }
                        // v1.0.31 — underrun counter (stutter
                        // cause #4): a rising count means the
                        // track starved even with the bigger
                        // buffer — the jitter is on the network
                        // side, not the track side.
                        val u = try { track?.underrunCount ?: 0 } catch (_: Exception) { 0 }
                        if (u > lastUnderrunSeen) {
                            Log.w(TAG, "AudioTrack underrun: %d (was %d)".format(u, lastUnderrunSeen))
                        }
                        lastUnderrunSeen = u
                        underrunCount = u
                    }
                    if (burstStart != null && track != null) {
                        beginPlayMeasurement(burstStart, firstFrame, backlogMs)
                    }
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "DubLive-AudioOut").apply { start() }
    }

    /**
     * v1.0.17 — the AudioTrack playhead, as (framePosition,
     * wall time the timestamp was taken).
     * v1.0.20 — CLOCK FIX (Error 1, device 28/11: "lệch hình
     * -135,043,353 ms" ≈ -37.5 h). AudioTimestamp.nanoTime is
     * in the CLOCK_MONOTONIC base (same as System.nanoTime()).
     * The old code subtracted SystemClock.elapsedRealtimeNanos(),
     * which is CLOCK_BOOTTIME (MONOTONIC + total suspend time
     * since boot) — the difference is MINUS the phone's total
     * suspend time, so the predicted play wall was ~37.5 h in
     * the past and every sync number derived from it was
     * garbage (its own comment claiming the two share a base
     * was WRONG). Reference System.nanoTime() (same base) and
     * validate the timestamp is fresh: a nanoTime more than
     * 60 s from now is stale/bogus — return null so the caller
     * falls back to due + hardware (estimated).
     */
    private fun readPlayhead(): Pair<Long, Long>? {
        val track = audioTrack ?: return null
        return try {
            val ts = AudioTimestamp()
            if (!track.getTimestamp(ts)) return null
            if (ts.framePosition < 0L) return null
            val nanoNow = System.nanoTime()
            if (kotlin.math.abs(ts.nanoTime - nanoNow) > 60_000_000_000L) return null
            val wallNow = System.currentTimeMillis()
            val tsWall = wallNow + (ts.nanoTime - nanoNow) / 1_000_000L
            ts.framePosition to tsWall
        } catch (_: Exception) {
            null
        }
    }

    /**
     * v1.0.17 — a burst's first chunk was just written: its first
     * frame is [firstFrame] in the track's frame stream and it was
     * due at (arrival + hold). Predict when it will sound from the
     * playhead now, then confirm by polling: the prediction is
     * exact only if the playhead keeps advancing at real-time rate.
     * When getTimestamp is unavailable, the fallback predicts
     * due + audio already queued ahead + 30 ms hardware.
     */
    private fun beginPlayMeasurement(start: BurstStartInfo, firstFrame: Long, backlogMs: Long) {
        val dueWall = start.arrivalWallMs + start.holdMs
        val (rawPredicted, estimated) = try {
            val head = readPlayhead()
            if (head == null) {
                // No timestamp on this device: no way to know the
                // backlog ahead of this chunk. The honest estimate
                // is due + hardware latency (a burst start usually
                // follows an idle track, so the backlog is ~0);
                // flagged estimated so the diagnostics say so.
                (dueWall + FALLBACK_HW_MS) to true
            } else {
                val (pos, tsWall) = head
                if (firstFrame <= pos) {
                    // Already rendering (underrun / tiny backlog).
                    tsWall to false
                } else {
                    // v1.0.19 — the backlog ahead drains at the
                    // current stretch speed, not real-time: divide
                    // by the speed (at 1.5x a 600 ms backlog drains
                    // in 400 ms). At 1.0x this is unchanged.
                    val speed = currentSpeed.coerceAtLeast(1.0)
                    tsWall + (((firstFrame - pos) * 1000L) / (24000L * speed)).toLong() to false
                }
            }
        } catch (_: Exception) {
            (dueWall + FALLBACK_HW_MS) to true
        }
        // v1.0.20 — clamp the prediction: a play wall more than
        // 1 s before its due or more than 20 s after it cannot be
        // real (this burst's audio is due now). A poisoned clock
        // (v1.0.19: -37.5 h) must never reach the tracker, even
        // if a future readPlayhead bug slips past the 60 s check.
        val predicted = rawPredicted.coerceIn(dueWall - 1000L, dueWall + 20000L)
        synchronized(measureLock) {
            pendingConfirm = PendingConfirm(
                seq = start.seq,
                dueWallMs = dueWall,
                firstFrame = firstFrame,
                queuedAtWallMs = System.currentTimeMillis(),
                predictedPlayWallMs = predicted,
                predictedEstimated = estimated,
                backlogMs = backlogMs,
                arrivalWallMs = start.arrivalWallMs,
                holdMs = start.holdMs
            )
        }
    }

    /**
     * v1.0.17 — called every player-loop tick: if a burst-start
     * confirmation is pending, check whether its first frame has
     * rendered yet. On confirmation report the OBSERVED wall time
     * (accurate to the ~5 ms poll); on timeout report the
     * prediction made at write time, flagged estimated.
     */
    private fun confirmPlayStart() {
        val confirm = synchronized(measureLock) { pendingConfirm } ?: return
        val nowWall = System.currentTimeMillis()
        // v1.0.19 — when the stretch is on (speed != 1.0), the
        // playhead framePosition counts POST-STRETCH output frames,
        // which advance faster than the input frames: the
        // `head.first >= firstFrame` check would fire EARLY (before
        // the audio actually sounds). Skip the poll and report the
        // prediction made at write time (which already divides the
        // backlog drain by the speed), flagged estimated=true.
        if (currentSpeed != 1.0) {
            synchronized(measureLock) {
                if (pendingConfirm === confirm) pendingConfirm = null
            }
            val playWall = confirm.predictedPlayWallMs ?: nowWall
            val pipeline = (playWall - confirm.dueWallMs).coerceAtLeast(0L)
            Log.i(TAG, "burst seq=%d arrival=%d hold=%d due=%d backlog=%d play=%d pipeline=%d est=%b (stretch %.2fx, predicted)"
                .format(confirm.seq, confirm.arrivalWallMs, confirm.holdMs,
                    confirm.dueWallMs, confirm.backlogMs, playWall, pipeline, true, currentSpeed))
            try { onBurstPlayed(confirm.seq, playWall, pipeline, true, confirm.backlogMs, measuredSpeed ?: 0.0) } catch (_: Exception) { }
            return
        }
        val head = try { readPlayhead() } catch (_: Exception) { null }
        if (head != null && head.first >= confirm.firstFrame) {
            synchronized(measureLock) {
                if (pendingConfirm === confirm) pendingConfirm = null
            }
            val pipeline = (nowWall - confirm.dueWallMs).coerceAtLeast(0L)
            // v1.0.18 — per-burst pipeline log: arrival, hold, due,
            // backlog ahead at write, play wall, pipeline, estimate
            // flag. This is the record that proves (or disproves)
            // the pipeline fix on a real device.
            Log.i(TAG, "burst seq=%d arrival=%d hold=%d due=%d backlog=%d play=%d pipeline=%d est=%b"
                .format(confirm.seq, confirm.arrivalWallMs, confirm.holdMs,
                    confirm.dueWallMs, confirm.backlogMs, nowWall, pipeline, false))
            try { onBurstPlayed(confirm.seq, nowWall, pipeline, false, confirm.backlogMs, measuredSpeed ?: 0.0) } catch (_: Exception) { }
            return
        }
        if (nowWall - confirm.queuedAtWallMs >= CONFIRM_TIMEOUT_MS) {
            synchronized(measureLock) {
                if (pendingConfirm === confirm) pendingConfirm = null
            }
            val playWall = confirm.predictedPlayWallMs ?: nowWall
            val pipeline = (playWall - confirm.dueWallMs).coerceAtLeast(0L)
            Log.i(TAG, "burst seq=%d arrival=%d hold=%d due=%d backlog=%d play=%d pipeline=%d est=%b (timeout)"
                .format(confirm.seq, confirm.arrivalWallMs, confirm.holdMs,
                    confirm.dueWallMs, confirm.backlogMs, playWall, pipeline, true))
            try { onBurstPlayed(confirm.seq, playWall, pipeline, true, confirm.backlogMs, measuredSpeed ?: 0.0) } catch (_: Exception) { }
        }
    }

    /** Stop the track + thread, keep the hold queue (mode switch). */
    private fun releaseTrack() {
        running = false
        playerThread?.interrupt()
        try { playerThread?.join(500) } catch (_: Exception) { }
        playerThread = null
        // v1.0.19 — a rebuilt track starts at 1.0x: reset the
        // applied speed so the loop re-applies the pending speed
        // to the new track (otherwise applyPendingSpeed sees
        // pending == current and never sets it on the new track).
        currentSpeed = 1.0
        // v1.0.17 — a rebuilt track starts a new frame stream: any
        // pending play measurement refers to the dead track's frames
        // and must not report against the new one.
        synchronized(measureLock) {
            pendingConfirm = null
            pendingBurstNote = null
            burstStartQueue.clear()
            totalFramesWritten = 0L
        }
        try { loudnessEnhancer?.release() } catch (_: Exception) { }
        loudnessEnhancer = null
        try { audioTrack?.stop() } catch (_: Exception) { }
        try { audioTrack?.release() } catch (_: Exception) { }
        audioTrack = null
    }

    /**
     * v1.0.11 — switch the output stream live (tap -> capture
     * fallback: MEDIA -> VOICE_COMMUNICATION). No-op when the usage
     * is unchanged or the track was never started (the usage is
     * applied at the next start() instead). The hold queue and the
     * current hold survive the rebuild; only the AudioTrack is swapped.
     */
    fun setOutputUsage(usage: Int) {
        if (usage == outputUsage) return
        outputUsage = usage
        if (audioTrack == null && !running) return
        try {
            releaseTrack()
            buildTrack()
        } catch (e: Exception) {
            Log.w(TAG, "setOutputUsage rebuild failed", e)
        }
    }

    /** v1.0.6 — track gain is always max (1.0f); the parameter is kept
     * for callers but ignored — loudness now comes from the SYSTEM
     * volume of the stream the voice is on (applyCallVolume /
     * applyMediaVolume), not from scaling the track. */
    fun setDubVolume(vol: Float) {
        try { audioTrack?.setVolume(1.0f) } catch (_: Exception) { }
    }

    /**
     * v1.0.5 — true while the dubbed voice is really playing: a Live
     * audio chunk was taken within the last 1.5 s, or TTS is speaking.
     * The service ducks the original audio only while this is true.
     */
    fun isSpeaking(): Boolean {
        if (!running) return false
        try {
            if (tts?.isSpeaking == true) return true
        } catch (_: Exception) { }
        return System.currentTimeMillis() - lastDubAudioAtMs < 1500L
    }

    /** Queue Gemini Live PCM (24 kHz, mono, 16-bit) behind the
     * current burst hold — it plays at arrival + hold, not at once.
     * v1.0.17 — if the service noted a burst start before this
     * chunk, the note attaches to it (its enqueue index): the
     * player thread will measure this chunk's real play start. */
    fun playAudio(pcm24k: ByteArray) {
        if (!running || pcm24k.isEmpty()) return
        // v1.0.53 — Hub PC feeds whole sentences here (up to ~600 KB
        // for a 12 s turn): never let a queue failure escape to the
        // calling thread (the speak Runnable on the main thread) —
        // log it and drop the chunk; the subtitle already showed.
        try {
            synchronized(measureLock) {
                pendingBurstNote?.let { note ->
                    burstStartQueue.addLast(
                        note.copy(chunkIndex = chunksAdded)
                    )
                    pendingBurstNote = null
                }
                chunksAdded++
            }
            holdQueue.add(System.currentTimeMillis(), pcm24k, currentHoldMs)
        } catch (t: Throwable) {
            Log.e(TAG, "playAudio failed (${pcm24k.size} B)", t)
        }
    }

    /**
     * v1.0.17 — the service calls this BEFORE the first [playAudio]
     * of a burst (burst seq from the tracker, arrival wall + the
     * hold this burst was given). The next chunk enqueued carries
     * the note; the player thread measures when that chunk's first
     * frame actually sounds and reports it via [onBurstPlayed].
     */
    fun noteBurstStart(seq: Long, arrivalWallMs: Long, holdMs: Long) {
        synchronized(measureLock) {
            pendingBurstNote = BurstStartInfo(
                seq = seq,
                arrivalWallMs = arrivalWallMs,
                holdMs = holdMs,
                chunkIndex = -1L
            )
        }
    }

    /**
     * v1.0.19 — TIME-STRETCH catch-up. The service pushes the
     * tracker's target speed (1.0–1.35x) here; the player loop
     * applies it via [applyPendingSpeed]. setPlaybackParams is
     * Sonic inside the framework (faster, same pitch). If the
     * device does not support it, the call throws: the player
     * then stays at 1.0x for THIS track ([stretchSupported] =
     * false) and the tracker falls back to dropping late words.
     * v1.0.24 — trần 1,35× (was 1,5×: user 12:11 "Giọng bị méo
     * khi bắt kịp"). Khi stretch không được hỗ trợ thì KHÔNG
     * return im lặng nữa: log cảnh báo một lần/track (service
     * đọc [isStretchSupported] để hiện lên HUD thay vì để HUD
     * in target 1,35× trong khi giọng chạy 1,0×).
     * Never throws.
     */
    fun setPlaybackSpeed(speed: Double) {
        if (!stretchSupported) {
            if (!stretchUnsupportedLogged) {
                stretchUnsupportedLogged = true
                Log.w(TAG, "setPlaybackSpeed(%.2f) ignored: stretch unsupported on this device, voice runs at 1.0x (tracker target is NOT the applied speed)"
                    .format(speed))
            }
            return
        }
        pendingSpeed = speed.coerceIn(1.0, stretchCap)
    }

    /** Current applied stretch speed (1.0 when unsupported). */
    val playbackSpeed: Double get() = currentSpeed

    /** True when this device supports setPlaybackParams. */
    val isStretchSupported: Boolean get() = stretchSupported

    /** v1.0.19 — apply [pendingSpeed] to the live track (player
     * thread only). A rebuild resets the speed to 1.0: re-apply
     * the pending value after a rebuild too (buildTrack calls
     * this once via the loop's first tick).
     *
     * v1.0.24 — READBACK: sau setSpeed thành công, đọc lại
     * track.playbackParams.speed và lưu vào [appliedSpeedReadback];
     * lệch >0,02 thì log cảnh báo + [appliedSpeedMismatch]. Đây
     * là nửa đầu của thiết bị đo tốc độ thật (nửa sau là độ dốc
     * playhead trong [samplePlayheadForSpeed]). */
    private fun applyPendingSpeed() {
        val want = pendingSpeed
        if (want == currentSpeed) return
        val track = audioTrack ?: return
        if (!stretchSupported) {
            pendingSpeed = 1.0
            currentSpeed = 1.0
            return
        }
        try {
            track.playbackParams = PlaybackParams().setSpeed(want.toFloat())
            currentSpeed = want
            val readback = try {
                track.playbackParams.speed.toDouble()
            } catch (_: Exception) {
                want
            }
            appliedSpeedReadback = readback
            appliedSpeedMismatch = kotlin.math.abs(readback - want) > 0.02
            if (appliedSpeedMismatch) {
                Log.w(TAG, "playback speed -> target %.2f (readback %.2f) MISMATCH — track runs slower than asked".format(want, readback))
            } else {
                Log.i(TAG, "playback speed -> %.2f (readback %.2f)".format(want, readback))
            }
        } catch (e: Exception) {
            Log.w(TAG, "setPlaybackParams(%.2f) unsupported on this device, staying at 1.0x".format(want), e)
            stretchSupported = false
            stretchUnsupportedLogged = true
            pendingSpeed = 1.0
            currentSpeed = 1.0
            appliedSpeedReadback = 1.0
            appliedSpeedMismatch = false
            try {
                track.playbackParams = PlaybackParams().setSpeed(1.0f)
            } catch (_: Exception) { }
        }
    }

    /**
     * v1.0.24 — TỐC ĐỘ THẬT BẰNG ĐỘ DỐC PLAYHEAD (port từ
     * v1.0.23): lấy mẫu readPlayhead() mỗi vòng lặp player
     * (throttle 50 ms), giữ cửa sổ 2 s; tốc độ thật =
     * (dFrames/dWall)/24000. framePosition đếm frame ĐẦU RA sau
     * stretch nên độ dốc chính là tốc độ áp dụng thật — không phụ
     * thuộc công thức ánh xạ input/output như confirmPlayStart.
     * Khi track đứng yên (không phát) thì dFrames = 0 → null.
     * Chạy cả khi speed != 1.0 (khác confirmPlayStart, vốn bỏ poll
     * khi stretch bật vì sợ check firstFrame fire sớm).
     */
    private fun samplePlayheadForSpeed() {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastSpeedSampleAtMs < 50L) return
        lastSpeedSampleAtMs = nowMs
        val head = try { readPlayhead() } catch (_: Exception) { null } ?: return
        val framePos = head.first
        val wallMs = head.second
        synchronized(speedSamples) {
            speedSamples.addLast(wallMs to framePos)
            while (speedSamples.isNotEmpty() &&
                wallMs - speedSamples.first().first > 2000L
            ) {
                speedSamples.removeFirst()
            }
            while (speedSamples.size > 60) speedSamples.removeFirst()
            val first = speedSamples.firstOrNull()
            val last = speedSamples.lastOrNull()
            if (first != null && last != null) {
                val dWall = last.first - first.first
                val dFrames = last.second - first.second
                measuredSpeedValue = if (dWall >= 500L && dFrames > 0L) {
                    ((dFrames / 24000.0) / (dWall / 1000.0))
                        .coerceIn(0.5, 2.0)
                } else {
                    null
                }
            }
        }
    }

    /**
     * v1.0.9 — set this burst's voice hold (ms): the voice waits this
     * long after each chunk's arrival before playing it. Computed by
     * the service at every burst start (hold = D − latency of that
     * burst). Chunks already queued keep the hold they were enqueued
     * with; only the NEXT burst's chunks use the new value.
     */
    fun setVoiceHoldMs(holdMs: Long) {
        currentHoldMs = holdMs.coerceAtLeast(0L)
    }

    /**
     * v1.0.27 — read translated text with the DEVICE voice
     * (Android TextToSpeech). Gemini TTS is GONE from this path
     * (deleted below): it ran first even with a WRONG Gemini key,
     * and the user does not want Gemini to read. The service
     * already waited until (utterance start + D) before calling
     * this. If TTS has not finished init yet, the sentence is
     * QUEUED and spoken when init completes instead of being
     * dropped silently as before. Never throws.
     *
     * v1.0.29 — the turn context travels with the sentence:
     * [utteranceStartMs]/[utteranceEndMs] are the source
     * sentence's walls and [arrivalLatencyMs] is the
     * translation pipeline (translation ready − utterance
     * start, measured by the service at onTranslated). The
     * UtteranceProgressListener reports them to the tracker at
     * onStart/onDone, so the TTS turns finally feed the delay
     * measurement. 0 means "unknown turn" (old callers): the
     * sentence still reads, only the tracker report is skipped.
     */
    fun speakText(
        text: String,
        lagMs: Long,
        utteranceStartMs: Long = 0L,
        utteranceEndMs: Long = 0L,
        arrivalLatencyMs: Long = 0L
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (!ttsReady) {
            synchronized(ttsPendingLock) {
                if (ttsPending.size >= 3) ttsPending.removeFirst()
                ttsPending.addLast(
                    PendingTts(clean, lagMs, utteranceStartMs, utteranceEndMs, arrivalLatencyMs)
                )
            }
            Log.i(TAG, "TTS not ready yet, queuing sentence (${clean.take(40)})")
            return
        }
        speakWithAndroidTts(clean, lagMs, utteranceStartMs, utteranceEndMs, arrivalLatencyMs)
    }

    /** v1.0.27 — the device-voice read path. Catch-up rate from
     * lagMs, max volume. The output stream is deliberately NOT
     * changed: [outputUsage] is USAGE_VOICE_COMMUNICATION in
     * system-capture mode because the capture only matches
     * MEDIA/GAME — putting the TTS voice on MEDIA there would
     * let AudioPlaybackCapture re-capture it into an echo loop
     * (see the class doc). In tap modes the usage is already
     * USAGE_MEDIA, so this is the same loud stream the system
     * Settings sample plays on. What IS fixed here: if the
     * volume of the stream the voice is actually on is 0, the
     * voice is mute with no error anywhere — raise it to 50%
     * (same mechanism as applyStreamVolume, FLAG_SHOW_UI so the
     * user sees it).
     *
     * v1.0.29 — the user's rate/pitch from Settings multiply the
     * lag catch-up (base = user rate; lag > 2 s ×1.2, > 4 s
     * ×1.35, clamped 0.5–2.0×) and the pitch is applied as-is,
     * so a nicer voice does not lose its catch-up. */
    private fun speakWithAndroidTts(
        text: String,
        lagMs: Long,
        utteranceStartMs: Long = 0L,
        utteranceEndMs: Long = 0L,
        arrivalLatencyMs: Long = 0L
    ) {
        val t = tts ?: return
        if (!ttsReady) {
            synchronized(ttsPendingLock) {
                if (ttsPending.size >= 3) ttsPending.removeFirst()
                ttsPending.addLast(
                    PendingTts(text, lagMs, utteranceStartMs, utteranceEndMs, arrivalLatencyMs)
                )
            }
            return
        }
        try {
            val stream = if (outputUsage == AudioAttributes.USAGE_VOICE_COMMUNICATION)
                AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            try {
                val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (am.getStreamVolume(stream) == 0) {
                    val half = (am.getStreamMaxVolume(stream) / 2).coerceAtLeast(1)
                    am.setStreamVolume(stream, half, AudioManager.FLAG_SHOW_UI)
                    Log.w(TAG, "TTS stream volume was 0, raised to $half (stream=$stream)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "TTS stream volume check failed", e)
            }
            val userRate = Prefs.ttsRate(appContext)
            val catchUp = when {
                lagMs > 4000 -> 1.35f
                lagMs > 2000 -> 1.2f
                else -> 1.0f
            }
            t.setSpeechRate((userRate * catchUp).coerceIn(0.5f, 2.0f))
            t.setPitch(Prefs.ttsPitch(appContext))
            t.setAudioAttributes(
                AudioAttributes.Builder()
                    // v1.0.11 — same output as the Live track: the
                    // current session usage (media in tap modes,
                    // call stream in capture mode).
                    .setUsage(outputUsage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            speechStartedSignalled = false
            lastDubAudioAtMs = System.currentTimeMillis()
            val params = Bundle().apply {
                // v1.0.6 — TTS at max too; loudness comes from the
                // system call-stream volume, not from scaling the voice.
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            // v1.0.29 — remember this utterance's turn so the
            // progress listener can report it to the tracker.
            val utteranceId = "dublive-${System.currentTimeMillis()}"
            if (utteranceStartMs > 0L) {
                synchronized(ttsTurnByUtterance) {
                    ttsTurnByUtterance[utteranceId] =
                        TtsTurn(utteranceStartMs, utteranceEndMs, arrivalLatencyMs)
                }
            }
            t.speak(text, TextToSpeech.QUEUE_ADD, params, utteranceId)
        } catch (e: Exception) {
            Log.w(TAG, "TTS speak failed", e)
        }
    }

    fun resetTurnFlag() {
        speechStartedSignalled = false
    }

    fun stop() {
        synchronized(ttsPendingLock) { ttsPending.clear() }
        synchronized(ttsTurnByUtterance) { ttsTurnByUtterance.clear() }
        releaseTrack()
        holdQueue.clear()
        try { tts?.stop() } catch (_: Exception) { }
    }

    fun release() {
        stop()
        try { tts?.shutdown() } catch (_: Exception) { }
        tts = null
    }
}
