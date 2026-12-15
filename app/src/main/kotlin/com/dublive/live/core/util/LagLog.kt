package com.dublive.live.core.util

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * FIX61: detailed per-fragment lag log so lip-sync can be checked
 * from data instead of screen recordings (recording stops the dub
 * because it fights the capture for MediaProjection).
 *
 * One line per event:
 *   <elapsedRealtimeMs> <wallClock HH:mm:ss.SSS> <EVENT> <details>
 * Events: SESSION_START/END, CAPTURE_SOURCE, SETUP_COMPLETE, IN
 * (source transcription fragment), OUT (translated fragment),
 * ONSET (speech phrase segment started, FIX62), VOICE_BURST
 * (first voice chunk of a burst arrived; age is the bounded
 * phrase-segment estimate since FIX62, not utterance age),
 * VOICE_SEG / VOICE_SEG_END (every played voice segment with
 * precomputed onset/in/out lags, FIX62), VOICE_WRITE (first real
 * chunk written to the track after a gap), CAPTURE_HB (5 s
 * capture heartbeat: source, levels, fed/sent counters, FIX62),
 * AUTO_DELAY (latency sample), KEY_ROTATE, DISCONNECT (with code,
 * incl. 1008), RECONNECT, SUMMARY.
 * Text fragments are included (they are the subtitles the user
 * already sees); API keys and credentials are NEVER logged.
 *
 * Stored in app-private files/laglog/dublive-lag-log.txt, rotated at
 * ~2 MB (one .1 backup). Writes are synchronized appends; event
 * rate is tens per minute, so this never slows the pipeline.
 */
object LagLog {
    private const val TAG = "LagLog"
    private const val MAX_BYTES = 2_000_000L
    private var file: File? = null
    private val wallFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // Session stats for the SUMMARY line.
    private var sessionStartMs = 0L
    private var inCount = 0
    private var outCount = 0
    private var burstCount = 0
    private val burstLatencySamples = mutableListOf<Long>()
    private val autoDelaySamples = mutableListOf<Long>()
    // FIX62: per-segment lag samples for the SUMMARY line.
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

    fun logFile(context: Context): File {
        init(context)
        return file!!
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
            val clean = details.replace('\n', ' ').take(420) // FIX65: heartbeat + smoothness fields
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
        // stopDubbing can run twice (stop button + projection
        // callback); only the first end writes SUMMARY/SESSION_END.
        if (sessionStartMs == 0L) return
        val durS = if (sessionStartMs > 0)
            (SystemClock.elapsedRealtime() - sessionStartMs) / 1000 else 0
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

    @Synchronized
    fun clear(context: Context) {
        init(context)
        try {
            file?.delete()
            File(file!!.parentFile, "dublive-lag-log.1.txt").delete()
        } catch (e: Exception) {
            Log.w(TAG, "lag log clear failed", e)
        }
    }
}
