package com.dublive.live.core.util

import android.os.SystemClock

/**
 * FIX62: per-segment lag measurement for the lag log.
 *
 * The FIX61 log anchored voice-burst age to the most recent
 * utterance start. An utterance only closes after 450 ms of
 * silence, so in continuous dialogue it stays open for minutes
 * and the logged age accumulated (4.9 s -> 164.4 s on the user's
 * phone, external-app mode) — it measured utterance age, not
 * voice lag, and lip-sync could not be judged from it.
 *
 * This tracker pairs each played voice segment with speech
 * phrase onsets from the send gate (micro-pause segments,
 * force-split every 6 s — onsets keep resetting in browser,
 * external-app and MIC modes alike). Content alignment between
 * a voice segment and a phrase cannot be known exactly, so the
 * pairing is the most recent phrase onset at least
 * [MIN_ONSET_AGE_MS] before the voice starts (the model needs
 * some time to hear and translate): onset_to_voice_ms is a
 * bounded estimate, never an accumulating age. The exact anchors
 * are logged alongside it: in_age_ms / out_to_voice_ms (voice
 * start minus the latest source/translated fragment) and the
 * capture heartbeat's cumulative speech-vs-voice seconds, whose
 * drift shows whether the dub is falling behind at all.
 *
 * All entry points are synchronized; callers are the capture
 * thread (phrase onsets), the WebSocket reader thread (IN/OUT)
 * and the playback loop (voice segments). Work per call is a
 * small list update plus one log line.
 */
object LagTracker {
    // A phrase onset younger than this cannot be what the voice
    // segment is saying yet (the model must hear it first).
    private const val MIN_ONSET_AGE_MS = 800L
    // Onsets older than this are stale history, not candidates.
    private const val MAX_ONSET_AGE_MS = 20_000L
    private const val MAX_KEPT_ONSETS = 40

    private val phraseOnsets = ArrayDeque<Long>()
    private var lastInMs = -1L
    private var lastOutMs = -1L
    private var voiceSegSeq = 0L
    private var onsetsSinceVoiceSeg = 0
    // FIX62: media delay currently applied to the picture and the
    // auto-delay estimate, refreshed by the service heartbeat.
    // Logged on every VOICE_SEG so the applied delay can be judged
    // against the measured onset->voice lag directly (the user's
    // browser-mode phone log showed auto-delay at 4.6-16.1 s).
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

    /** Phrase segment event from the send gate. Onsets are kept
     * for pairing and logged; closes only matter for the record
     * (the offset is already implied by the next onset / gap). */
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
        // Exact fragment lag: translated text minus the latest
        // source fragment before it.
        if (lastInMs > 0L) {
            val lag = nowMs - lastInMs
            if (lag in 0..10_000L) LagLog.countInToOut(lag)
        }
        lastOutMs = nowMs
    }

    /** Age of the phrase onset a burst arriving now would pair
     * with, or -1. Used for the VOICE_BURST line so its age is
     * the bounded segment estimate, not utterance age. */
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

    /** A voice segment started writing to the track. [audibleMs]
     * estimates when its first frame sounds (write time plus the
     * track buffer ahead of it). Logs one VOICE_SEG line with
     * every lag precomputed. */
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
        // Onsets at or before the paired one are spoken history.
        if (onset != null) {
            while (phraseOnsets.isNotEmpty() && phraseOnsets.first() <= onset) {
                phraseOnsets.removeFirst()
            }
        }
    }

    @Synchronized
    fun onVoiceSegmentEnd(endMs: Long, durMs: Long) {
        LagLog.event("VOICE_SEG_END", "seg=$voiceSegSeq dur_ms=$durMs")
    }

    /** Phrase onsets not yet paired with a voice segment. */
    @Synchronized
    fun pendingPhrases(): Int = phraseOnsets.size

    @Synchronized
    fun inAgoMs(nowMs: Long = SystemClock.elapsedRealtime()): Long =
        if (lastInMs > 0L) nowMs - lastInMs else -1L

    @Synchronized
    fun outAgoMs(nowMs: Long = SystemClock.elapsedRealtime()): Long =
        if (lastOutMs > 0L) nowMs - lastOutMs else -1L
}
