package com.dublive.live

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.0.56 — ALAD 1.2.47/FIX67 lag measurement, applied inside the
 * DubLive v1.0.53 structure (user 15/12: "nguyên lý lấy y như alad",
 * "cách alad đo trễ như thế nào"). Ported from ALAD
 * core/util/LagTracker.kt + core/util/LagLog.kt +
 * core/audio/LatencyEma.kt (FIX62/63/64) + core/audio/RotationPolicy.kt
 * (FIX34), logic unchanged; only the package, the log file name and
 * the class name of the EMA differ. DubLive timestamps are
 * currentTimeMillis throughout the service, so the pairing anchors
 * use that clock consistently (ALAD uses elapsedRealtime; the
 * arithmetic is identical).
 *
 * HOW ALAD MEASURES LAG (the exact mechanism):
 * 1. The VAD gate marks PHRASE onsets: a phrase starts at a speech
 *    onset after a micro-pause >= 300 ms and is force-split every
 *    6 s of unbroken speech, so onsets keep resetting even in
 *    continuous dialogue (an utterance can stay open for minutes;
 *    anchoring to it accumulated to 164 s on the user's phone).
 * 2. Each played voice segment is paired with the MOST RECENT phrase
 *    onset whose age is between 800 ms and 20 s (the model needs
 *    >= 800 ms to hear and translate; older onsets are stale).
 *    onset_to_voice_ms = voice audible start - paired onset. It is a
 *    bounded segment-lag estimate, never an accumulating age.
 * 3. Exact anchors are logged beside it: in_age_ms (voice start -
 *    latest source-transcription fragment), out_to_voice_ms (voice
 *    start - latest translated fragment) and in->out fragment lag.
 * 4. The auto picture delay is steered ONLY by that segment lag:
 *    at each voice-burst start (voice chunk after >= 500 ms gap,
 *    silence-padding chunks excluded by peak >= 16) the sample is
 *    burstOnsetAgeMs; samples are capped at 8 s, EMA weight 0.3,
 *    target = EMA + 1000 ms margin clamped 1500..20000 ms, each
 *    applied step capped at 750 ms, changes under the 250 ms
 *    deadband are not applied. The first-audio seed is capped at
 *    3 s and its step is capped at 750 ms too.
 * 5. The voice itself is held only ONCE (first chunk: selected
 *    delay - first latency); after that it plays on arrival while
 *    the picture/original audio carry the delay.
 */
object LagLog {
    private const val TAG = "LagLog"
    private const val MAX_BYTES = 2_000_000L
    private var file: File? = null
    private val wallFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var sessionStartMs = 0L
    private var inCount = 0
    private var outCount = 0
    private var burstCount = 0
    private val burstLatencySamples = mutableListOf<Long>()
    private val autoDelaySamples = mutableListOf<Long>()
    private val onsetToVoiceSamples = mutableListOf<Long>()
    private val outToVoiceSamples = mutableListOf<Long>()
    private val inToOutSamples = mutableListOf<Long>()

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val dir = File(context.filesDir, "laglog")
        dir.mkdirs()
        file = File(dir, "dublive-lag-log.txt")
    }

    @Synchronized
    fun event(name: String, details: String = "") {
        val f = file ?: return
        try {
            if (f.exists() && f.length() > MAX_BYTES) {
                val backup = File(f.parentFile, "dublive-lag-log.1.txt")
                backup.delete()
                f.renameTo(backup)
            }
            val now = SystemClock.elapsedRealtime()
            val wall = wallFmt.format(Date())
            val clean = details.replace('\n', ' ').take(420)
            f.appendText("$now $wall $name $clean\n")
        } catch (e: Exception) {
            Log.w(TAG, "lag log write failed", e)
        }
    }

    @Synchronized
    fun sessionStart(details: String) {
        sessionStartMs = SystemClock.elapsedRealtime()
        inCount = 0; outCount = 0; burstCount = 0
        burstLatencySamples.clear(); autoDelaySamples.clear()
        onsetToVoiceSamples.clear(); outToVoiceSamples.clear()
        inToOutSamples.clear()
        event("SESSION_START", details)
    }

    @Synchronized
    fun sessionEnd() {
        if (sessionStartMs == 0L) return
        val durS = (SystemClock.elapsedRealtime() - sessionStartMs) / 1000
        event(
            "SUMMARY",
            "dur_s=$durS in=$inCount out=$outCount bursts=$burstCount " +
                "burst_latency_ms median=${median(burstLatencySamples)} " +
                "p90=${p90(burstLatencySamples)} n=${burstLatencySamples.size} " +
                "auto_delay_sample_ms median=${median(autoDelaySamples)} " +
                "p90=${p90(autoDelaySamples)} n=${autoDelaySamples.size} " +
                "onset_to_voice_ms median=${median(onsetToVoiceSamples)} " +
                "p90=${p90(onsetToVoiceSamples)} n=${onsetToVoiceSamples.size} " +
                "out_to_voice_ms median=${median(outToVoiceSamples)} " +
                "p90=${p90(outToVoiceSamples)} n=${outToVoiceSamples.size} " +
                "in_out_ms median=${median(inToOutSamples)} " +
                "p90=${p90(inToOutSamples)} n=${inToOutSamples.size}"
        )
        event("SESSION_END", "")
        sessionStartMs = 0L
    }

    @Synchronized fun countIn() { inCount++ }
    @Synchronized fun countOut() { outCount++ }
    @Synchronized fun countBurst(latencyMs: Long) {
        burstCount++
        if (latencyMs in 0..30000) burstLatencySamples.add(latencyMs)
    }
    @Synchronized fun countAutoDelay(sampleMs: Long) {
        if (sampleMs in 0..30000) autoDelaySamples.add(sampleMs)
    }
    @Synchronized fun countOnsetToVoice(ms: Long) { onsetToVoiceSamples.add(ms) }
    @Synchronized fun countOutToVoice(ms: Long) { outToVoiceSamples.add(ms) }
    @Synchronized fun countInToOut(ms: Long) { inToOutSamples.add(ms) }

    private fun median(v: List<Long>): Long =
        if (v.isEmpty()) -1 else v.sorted()[v.size / 2]

    private fun p90(v: List<Long>): Long =
        if (v.isEmpty()) -1 else v.sorted()[((v.size - 1) * 0.9).toInt()]
}

object LagTracker {
    private const val MIN_ONSET_AGE_MS = 800L
    private const val MAX_ONSET_AGE_MS = 20_000L
    private const val MAX_KEPT_ONSETS = 40

    private val phraseOnsets = ArrayDeque<Long>()
    private var lastInMs = -1L
    private var lastOutMs = -1L
    private var voiceSegSeq = 0L
    private var onsetsSinceVoiceSeg = 0
    @Volatile private var appliedDelayMs = -1L
    @Volatile private var estimatedDelayMs = -1L

    fun setDelays(appliedMs: Long, estimatedMs: Long) {
        appliedDelayMs = appliedMs
        estimatedDelayMs = estimatedMs
    }

    @Synchronized
    fun resetSession() {
        phraseOnsets.clear()
        lastInMs = -1L
        lastOutMs = -1L
        voiceSegSeq = 0L
        onsetsSinceVoiceSeg = 0
    }

    @Synchronized
    fun onSpeechSegment(id: Long, onsetMs: Long, offsetMs: Long, closed: Boolean) {
        if (closed) return
        phraseOnsets.addLast(onsetMs)
        while (phraseOnsets.size > MAX_KEPT_ONSETS) phraseOnsets.removeFirst()
        onsetsSinceVoiceSeg++
        LagLog.event("ONSET", "seg=$id")
    }

    @Synchronized
    fun onIn(nowMs: Long) {
        lastInMs = nowMs
    }

    @Synchronized
    fun onOut(nowMs: Long) {
        if (lastInMs > 0L) {
            val lag = nowMs - lastInMs
            if (lag in 0..10_000L) LagLog.countInToOut(lag)
        }
        lastOutMs = nowMs
    }

    @Synchronized
    fun burstOnsetAgeMs(nowMs: Long): Long {
        val onset = pairedOnset(nowMs) ?: return -1L
        return nowMs - onset
    }

    private fun pairedOnset(voiceStartMs: Long): Long? {
        var best: Long? = null
        for (onset in phraseOnsets) {
            val age = voiceStartMs - onset
            if (age in MIN_ONSET_AGE_MS..MAX_ONSET_AGE_MS) best = onset
        }
        return best
    }

    @Synchronized
    fun onVoiceSegmentStart(writeMs: Long, audibleMs: Long, pendingMs: Long) {
        voiceSegSeq++
        val onset = pairedOnset(audibleMs)
        val onsetToVoice = if (onset != null) audibleMs - onset else -1L
        val outToVoice = if (lastOutMs > 0L) audibleMs - lastOutMs else -1L
        val inAge = if (lastInMs > 0L) audibleMs - lastInMs else -1L
        if (onsetToVoice in 0..20_000L) LagLog.countOnsetToVoice(onsetToVoice)
        if (outToVoice in 0..20_000L) LagLog.countOutToVoice(outToVoice)
        LagLog.event(
            "VOICE_SEG",
            "seg=$voiceSegSeq onset_to_voice_ms=$onsetToVoice " +
                "out_to_voice_ms=$outToVoice in_age_ms=$inAge " +
                "pending_ms=$pendingMs phrases_since=$onsetsSinceVoiceSeg " +
                "applied_delay_ms=$appliedDelayMs estimated_delay_ms=$estimatedDelayMs"
        )
        onsetsSinceVoiceSeg = 0
        if (onset != null) {
            while (phraseOnsets.isNotEmpty() && phraseOnsets.first() <= onset) {
                phraseOnsets.removeFirst()
            }
        }
    }

    @Synchronized
    fun pendingPhrases(): Int = phraseOnsets.size
}

/** ALAD LatencyEma FIX62/63/64, logic unchanged. */
class AladLatencyEma(
    private val marginMs: Long = 1000L,
    private val minDelayMs: Long = 1500L,
    private val maxDelayMs: Long = 20000L
) {
    private var emaMs: Long? = null

    fun seed(latencyMs: Long) {
        emaMs = latencyMs.coerceIn(0L, MAX_SEED_MS)
    }

    fun sample(latencyMs: Long, currentDelayMs: Long, deadbandMs: Long = 250L): Int? {
        val sample = latencyMs.coerceIn(0L, MAX_SAMPLE_MS)
        emaMs = if (emaMs == null) sample else (emaMs!! * 7 + sample * 3) / 10
        val target = (emaMs!! + marginMs).coerceIn(minDelayMs, maxDelayMs)
        val newDelay = target.coerceIn(
            currentDelayMs - MAX_STEP_MS, currentDelayMs + MAX_STEP_MS
        ).coerceIn(minDelayMs, maxDelayMs)
        return if (kotlin.math.abs(newDelay - currentDelayMs) >= deadbandMs) {
            newDelay.toInt()
        } else {
            null
        }
    }

    fun ema(): Long? = emaMs

    companion object {
        const val MAX_STEP_MS = 750L
        const val MAX_SAMPLE_MS = 8000L
        const val MAX_SEED_MS = 3000L
    }
}

/** ALAD RotationPolicy FIX34, logic unchanged. */
class RotationPolicy(
    private val rotationIntervalMs: Long = 5 * 60 * 1000L,
    private val forceRotationMs: Long = 6 * 60 * 1000L,
    private val quietMs: Long = 3000L,
    private val stallTimeoutMs: Long = 60_000L
) {
    fun shouldRotate(
        nowMs: Long,
        connectAtMs: Long,
        lastOutputAtMs: Long,
        lastSpeechAtMs: Long
    ): Boolean {
        val age = nowMs - connectAtMs
        if (age < rotationIntervalMs) return false
        if (age >= forceRotationMs) return true
        val outputQuiet = lastOutputAtMs <= 0L || nowMs - lastOutputAtMs >= quietMs
        val speechQuiet = lastSpeechAtMs <= 0L || nowMs - lastSpeechAtMs >= quietMs
        return outputQuiet && speechQuiet
    }

    fun shouldReconnectForStall(
        nowMs: Long,
        lastOutputAtMs: Long,
        lastSpeechAtMs: Long
    ): Boolean {
        if (lastSpeechAtMs <= 0L) return false
        if (nowMs - lastSpeechAtMs >= stallTimeoutMs) return false
        return nowMs - lastOutputAtMs > stallTimeoutMs
    }
}
