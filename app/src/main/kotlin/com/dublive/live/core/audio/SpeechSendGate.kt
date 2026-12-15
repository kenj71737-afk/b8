package com.dublive.live.core.audio

/**
 * FIX30: VAD send gate — only forwards captured audio to Gemini once real
 * speech has been observed (at least 150 ms above the speech RMS
 * threshold). Background music, sound effects and room noise never reach
 * the model, so it cannot invent translations for them.
 *
 * Mirrors the v1.7 gate in the Gemini web userscript. The speech span is
 * measured as lastSpeech - utteranceStart (not the utterance's age), so a
 * short transient such as a door slam — only 1-2 frames above the
 * threshold — never opens the gate. The first frames of a sentence are
 * held in a pre-roll buffer and flushed when the span reaches 150 ms, so
 * the start of a sentence is never cut; if the utterance closes first,
 * the pre-roll is dropped.
 *
 * Pure Kotlin, no Android dependencies: the caller passes a monotonic
 * timestamp (SystemClock.elapsedRealtime()), so the logic is unit-testable.
 * All state access is synchronized; the gate is fed from the audio
 * capture threads.
 *
 * FIX56: continuous-stream mode (MIC fallback path only). The FIX55
 * emulator test showed the translation lag growing to minutes and
 * then stalling: on the MIC path the echo gate drops whole chunks
 * while the dub voice sounds and this gate drops every pause, so
 * Gemini receives a time-compressed stream with mid-word holes
 * spliced together. The model holds transcription waiting for
 * context, falls further behind, and eventually wedges (silence
 * padding out, no transcription; reconnects do not help because
 * every fresh session gets the same garbled stream shape). In
 * continuous mode every fed block yields exactly its own duration
 * of output: held/dropped blocks become digital-silence blocks of
 * the same size (music still never reaches the model — it becomes
 * a pause), the pre-roll hold still delays a sentence start by at
 * most ~500 ms but the flush makes the byte count whole again, and
 * a dropped pre-roll is compensated with silence. Invariant:
 * emitted bytes == fed bytes over any window longer than the
 * pre-roll hold, so the model's audio clock matches wall clock.
 * The system-capture path (real phone) keeps the old drop
 * behaviour: no echo gate there, no mid-word holes, and it works.
 *
 * FIX57: the adaptive threshold must survive reconnects, and its
 * relaxation clock must measure starvation, not silence. The FIX56
 * long-session test proved the continuous stream byte-exact yet
 * recognition still stalled after ~5 minutes: the FIX54 threshold
 * had relaxed 600 -> 300 during the muted intro (mic level on this
 * path sits near 600: 1.5 s of blocks >=600 vs 23.7 s >=300 in a
 * 90 s recording), then the 5-minute key rotation called reset(),
 * restoring 600 — and relaxation could never re-fire while quiet
 * speech was present, because it required 60 s with no speech
 * frame and stray loud peaks kept resetting that clock. Real audio
 * sent froze (+13.1 s in 9 minutes); every watchdog reconnect reset
 * the threshold again, so the recovery mechanism perpetuated the
 * deafness it detected. Fixes: (1) reset() keeps the adapted
 * threshold and its clocks, like continuousStream — the gate lives
 * for one dubbing session (the manager is recreated per session),
 * so the threshold survives rotations/reconnects but starts fresh
 * next session; (2) relaxation is based on time since real audio
 * was last sent in a sustained episode (>=1 s), so quiet speech
 * that cannot pass the gate no longer blocks relaxation, and brief
 * peak-triggered trickle sends do not reset the clock; (3) the MIC
 * path starts at the relaxed-mid level (300) instead of earning it
 * after 60 s of deafness — the spectral gate and the 150 ms span
 * rule still filter music/transients, and 300 is inside the range
 * FIX54 sessions already ran at after relaxing. Gain normalization
 * was considered and rejected for this fix: it rewrites the audio
 * sent to Gemini (clipping / noise-floor amplification) and needs
 * its own test, while the threshold change addresses the measured
 * root cause directly.
 *
 * FIX62: phrase-segment onsets for lag measurement. The FIX61 lag
 * log measured voice-burst age from lastUtteranceStartMs, but an
 * utterance only closes after 450 ms of silence — in continuous
 * dialogue (pauses under 450 ms) one utterance stays open for
 * minutes, so the logged age accumulated to 164 s on the user's
 * phone (external-app mode) and said nothing about true voice lag.
 * The gate now also tracks phrase segments: a segment starts at a
 * speech onset after a micro-pause (>= 300 ms below threshold) and
 * is force-split every 6 s of continuous speech, so onsets keep
 * resetting in every mode (browser / external / MIC — all capture
 * paths feed this gate). Segment events go to onSpeechSegment;
 * they never affect what is sent.
 */
class SpeechSendGate(
    private val sampleRateHz: Int = 16000,
    private val speechRms: Float = 600f / 32768f,
    private val silenceToEndMs: Long = 450L,
    private val minSpeechSpanMs: Long = 150L,
    private val maxPreRollBytes: Int = 16000, // ~500 ms at 16 kHz 16-bit mono
    // FIX38: a pause shorter than this still belongs to the same sentence
    // (a clause break); a longer pause starts a new sentence. Whole-
    // sentence mode translates per sentence, so its latency must be
    // measured from the sentence start, not the last clause's start.
    private val sentenceGapMs: Long = 1500L
) {
    private var utteranceStartMs: Long = -1L
    private var lastSpeechMs: Long = -1L
    // FIX32: start of the most recent utterance (kept after it closes, so
    // the service can measure per-turn translation latency: first
    // translated audio of a turn minus the utterance's start).
    @Volatile private var lastUtteranceStartMs: Long = -1L
    // FIX38: start of the most recent sentence (utterances separated by
    // less than sentenceGapMs belong to the same sentence). Whole-sentence
    // mode measures its latency from here: the model waits for the full
    // sentence, so measuring from the last clause would understate the
    // latency and leave the picture under-delayed.
    @Volatile private var lastSentenceStartMs: Long = -1L
    // FIX34: time of the most recent speech frame (kept after the utterance
    // closes, so the watchdog can tell a quiet scene from a dead key, and
    // can wait for a quiet moment before rotating keys).
    @Volatile private var lastSpeechAtMs: Long = -1L
    // FIX62: phrase segment for lag measurement (see class doc).
    // segOnsetMs = start of the current phrase segment, -1 when no
    // segment is open; segLastSpeechMs = its most recent speech
    // frame. onSpeechSegment fires on onset (closed=false) and on
    // close (closed=true, offset = last speech frame). Called from
    // feed() under the gate lock — the listener must be cheap and
    // must not call back into the gate.
    private var segOnsetMs: Long = -1L
    private var segLastSpeechMs: Long = -1L
    private var segSeq: Long = 0L
    @Volatile var onSpeechSegment: ((id: Long, onsetMs: Long, offsetMs: Long, closed: Boolean) -> Unit)? = null
    // FIX62: peak block RMS since the last consumePeakRms() — the
    // capture heartbeat reads it every ~5 s so a quiet scene (low
    // peak, blocks still fed) is distinguishable from dead capture
    // (peak 0 / fed counters frozen).
    private var peakRmsSinceRead: Float = 0f
    private val preRoll = ArrayDeque<ByteArray>()
    private var preRollBytes: Int = 0
    private var sending: Boolean = false

    // FIX54: last block's RMS (diagnostics) + the effective speech
    // threshold. Starts at speechRms and relaxes down while the mic
    // is live but no speech is detected (see feed()).
    // FIX57: kept across reset() (reconnects / key rotations) like
    // continuousStream — the adapted threshold is a property of the
    // input level, not of the Gemini session, and resetting it on
    // every reconnect was the FIX56 stall root cause. The gate is
    // recreated with the manager each dubbing session, so a fresh
    // session still starts from the default.
    @Volatile var lastBlockRms: Float = 0f
        private set
    @Volatile var effectiveSpeechRms: Float = speechRms
        private set
    private var firstBlockAtMs: Long = -1L
    // FIX57: starvation clock for threshold relaxation — the last
    // time real (non-silence) audio was sent in a sustained episode
    // (see feed()). Kept across reset() for the same reason as the
    // threshold itself.
    private var lastRealAudioSentAtMs: Long = -1L
    // FIX57: real-audio duration accumulated in the current sending
    // episode; brief peak-triggered trickle sends stay below the
    // sustained bar and do not reset the starvation clock.
    private var episodeRealMs: Long = 0L

    // FIX56: continuous-stream mode (see the class doc). Set by the
    // service when the capture source is the MIC fallback; cleared
    // on the system-capture path. Deliberately NOT cleared by
    // reset(): reset() runs on every (re)connect, while the capture
    // source — and therefore this flag — survives reconnects.
    @Volatile var continuousStream: Boolean = false
        private set

    fun setContinuousStream(enabled: Boolean) {
        continuousStream = enabled
        // FIX57: the MIC path starts at the relaxed-mid threshold.
        // Measured mic level on this path sits near the 600 default
        // (1.5 s of blocks >=600 vs 23.7 s >=300 in 90 s), so at 600
        // the gate is deaf until relaxation earns 300 after 60 s —
        // and cold-start speech at that level may never earn it.
        // 300 is inside the range FIX54 sessions already ran at
        // after relaxing; the spectral gate + 150 ms span rule still
        // filter music/transients. Only ever lowers: switching back
        // to system capture does not raise an adapted threshold
        // (that could re-deafen a quiet input).
        if (enabled && effectiveSpeechRms > MIC_DEFAULT_RMS) {
            effectiveSpeechRms = MIC_DEFAULT_RMS
        }
    }

    /** Silence blocks totalling [totalBytes], chunked like the input
     * blocks so the send cadence shape is unchanged. */
    private fun silenceBlocks(totalBytes: Int, chunkBytes: Int): List<ByteArray> {
        if (totalBytes <= 0) return emptyList()
        val step = if (chunkBytes > 0) chunkBytes else totalBytes
        val out = ArrayList<ByteArray>((totalBytes + step - 1) / step)
        var remaining = totalBytes
        while (remaining > 0) {
            val n = minOf(step, remaining)
            out.add(ByteArray(n))
            remaining -= n
        }
        return out
    }

    companion object {
        // FIX54: VAD relaxation steps (raw sample units / 32768):
        // 600 (default) -> 300 after 60 s starved -> 200 after
        // 120 s. Floor 200 keeps quiet room noise out while still
        // admitting a quiet speaker.
        private const val RELAXED_MID_RMS = 300f / 32768f
        private const val RELAXED_MIN_RMS = 200f / 32768f
        // FIX57: MIC-path starting threshold (see
        // setContinuousStream). Same level as the first relaxation
        // step, applied immediately instead of after 60 s deaf.
        private const val MIC_DEFAULT_RMS = RELAXED_MID_RMS
        // FIX57: a sending episode must carry at least this much
        // real audio to count as "audio is flowing" for the
        // relaxation clock. Brief peak-triggered sends (a loud peak
        // opens an utterance, ~450 ms tail, closes) stay below it.
        private const val SUSTAINED_SEND_MS = 1000L
        // FIX62: phrase-segment bounds for lag measurement. A
        // micro-pause of 300 ms ends a phrase (shorter than the
        // 450 ms utterance close, so dialogue phrases reset even
        // while the utterance stays open); 6 s of unbroken speech
        // force-splits so onsets can never age into minutes.
        private const val SEGMENT_GAP_MS = 300L
        private const val SEGMENT_MAX_MS = 6000L
    }

    /** Duration of [bytes] of 16-bit mono PCM at [sampleRateHz]. */
    private fun durationMs(bytes: Int): Long =
        bytes * 1000L / (sampleRateHz * 2L)

    // FIX44: spectral music filter (ported from DubLive v1.0.8). When
    // enabled, a loud block may only open / advance an utterance while
    // it has not started sending yet if its spectrum looks like speech
    // (voice-band energy + peaky spectrum). Loud background music fails
    // the gate and is dropped here, so it never opens an utterance or
    // reaches Gemini. Once the utterance is sending, the gate is not
    // checked — music under dialogue must never cut a sentence.
    private val spectralGate = SpectralGate()
    @Volatile var spectralGateEnabled: Boolean = true
        private set

    fun setSpectralGateEnabled(enabled: Boolean) {
        spectralGateEnabled = enabled
    }

    /** First 20 ms (320 samples) of a PCM block, as shorts, for the
     * spectral gate. Shorter blocks are used whole (the gate zero-pads). */
    private fun firstFrameSamples(pcm: ByteArray): ShortArray {
        val samples = minOf(pcm.size / 2, 320)
        val out = ShortArray(samples)
        var i = 0
        while (i < samples) {
            val low = pcm[i * 2].toInt() and 0xFF
            val high = pcm[i * 2 + 1].toInt()
            out[i] = ((high shl 8) or low).toShort()
            i++
        }
        return out
    }

    /** FIX62: advance phrase-segment tracking with one block.
     * [speech] is the segment-level speech decision (above
     * threshold and not spectral-rejected). Never affects sending. */
    private fun updateSegment(speech: Boolean, nowMs: Long) {
        if (speech) {
            if (segOnsetMs < 0) {
                segOnsetMs = nowMs
                segSeq++
                onSpeechSegment?.invoke(segSeq, nowMs, -1L, false)
            } else if (nowMs - segOnsetMs >= SEGMENT_MAX_MS) {
                // Force-split continuous speech: close at the last
                // speech frame, open the next phrase right here.
                onSpeechSegment?.invoke(segSeq, segOnsetMs, segLastSpeechMs, true)
                segOnsetMs = nowMs
                segSeq++
                onSpeechSegment?.invoke(segSeq, nowMs, -1L, false)
            }
            segLastSpeechMs = nowMs
        } else if (segOnsetMs >= 0 && segLastSpeechMs >= 0 &&
            nowMs - segLastSpeechMs >= SEGMENT_GAP_MS
        ) {
            onSpeechSegment?.invoke(segSeq, segOnsetMs, segLastSpeechMs, true)
            segOnsetMs = -1L
            segLastSpeechMs = -1L
        }
    }

    /** FIX62: peak block RMS since the last call (heartbeat). */
    @Synchronized
    fun consumePeakRms(): Float {
        val peak = peakRmsSinceRead
        peakRmsSinceRead = 0f
        return peak
    }

    /** FIX62: whether a phrase segment is currently open. */
    @Synchronized fun segmentOpen(): Boolean = segOnsetMs >= 0

    /**
     * Feed one PCM block (16-bit mono at [sampleRateHz]). Returns the
     * blocks to send to Gemini now (pre-roll flushed + this block), or
     * an empty list when the block is held or dropped. FIX56: in
     * continuous mode held/dropped time is returned as silence blocks
     * instead (see the class doc); only the pre-roll hold itself
     * still returns empty, and its flush makes the byte count whole.
     */
    @Synchronized
    fun feed(pcm: ByteArray, nowMs: Long): List<ByteArray> {
        val rms = rmsOf(pcm)
        lastBlockRms = rms
        if (rms > peakRmsSinceRead) peakRmsSinceRead = rms
        if (firstBlockAtMs < 0) firstBlockAtMs = nowMs
        // FIX54: adaptive threshold — the FIX53 test stayed deaf for
        // ~50 min because the mic input sat just below the fixed
        // 600/32768 threshold (media volume 6/15): no utterance ever
        // opened, zero audio reached Gemini. If no speech has been
        // seen for 60 s while blocks keep arriving, the threshold
        // steps down 600 -> 300 -> 200 (floor) so a quiet input can
        // still open the gate. The 150 ms span rule + the spectral
        // gate still filter transients and music.
        // FIX57: the clock now measures starvation — time since real
        // audio was last sent in a sustained episode — not time
        // since the last speech frame. The old basis could never
        // relax while quiet speech was present: stray peaks above
        // the threshold kept updating lastSpeechAtMs even though
        // almost no audio passed the gate (FIX56: +13.1 s real audio
        // in 9 minutes, threshold stuck at 600 after rotation).
        // Brief trickle sends do not reset this clock (see
        // SUSTAINED_SEND_MS); sustained dialogue does, so a healthy
        // session never relaxes spuriously. Checked on every block:
        // while a sustained episode is flowing the basis is ~now,
        // so no separate !sending guard is needed.
        val starvedSince = maxOf(lastRealAudioSentAtMs, firstBlockAtMs)
        val starvedMs = nowMs - starvedSince
        if (starvedMs >= 120_000L && effectiveSpeechRms > RELAXED_MIN_RMS) {
            effectiveSpeechRms = RELAXED_MIN_RMS
        } else if (starvedMs >= 60_000L && effectiveSpeechRms > RELAXED_MID_RMS) {
            effectiveSpeechRms = RELAXED_MID_RMS
        }
        // FIX44: spectral gate — a loud block that does not look like
        // speech (music / noise) is dropped while the utterance has not
        // started sending yet. It does not open or advance an utterance
        // and does not enter the pre-roll, so no music is ever sent. The
        // utterance stays open on its earlier passing blocks; if no more
        // speech comes, the 450 ms silence timeout closes it and drops
        // the pre-roll. A single speech frame that fails the gate only
        // delays the utterance start by one block.
        // FIX56: in continuous mode the rejected block becomes a
        // silence block of the same size — the model hears a pause
        // where the music was, and the stream keeps real-time pace.
        // FIX62: segment speech decision mirrors the send decision
        // (loud but spectral-rejected music opens no phrase), and
        // the segment clock advances on every block — including
        // rejected ones — so an open phrase still closes on time.
        var spectralRejected = false
        if (rms >= effectiveSpeechRms && spectralGateEnabled && !sending) {
            spectralRejected = !spectralGate.isSpeechLike(firstFrameSamples(pcm))
        }
        updateSegment(rms >= effectiveSpeechRms && !spectralRejected, nowMs)
        if (spectralRejected) {
            return if (continuousStream) silenceBlocks(pcm.size, pcm.size) else emptyList()
        }
        if (rms >= effectiveSpeechRms) {
            if (utteranceStartMs < 0) {
                utteranceStartMs = nowMs
                lastUtteranceStartMs = nowMs
                // FIX38: a new sentence starts only after a pause of at
                // least sentenceGapMs; shorter pauses are clause breaks
                // inside the same sentence. lastSpeechAtMs still holds
                // the previous utterance's last speech frame here (it is
                // updated below), so the gap is exact.
                if (lastSentenceStartMs < 0 || lastSpeechAtMs < 0 ||
                    nowMs - lastSpeechAtMs >= sentenceGapMs
                ) {
                    lastSentenceStartMs = nowMs
                }
            }
            lastSpeechMs = nowMs
            lastSpeechAtMs = nowMs
        } else if (utteranceStartMs >= 0 && lastSpeechMs >= 0 &&
            nowMs - lastSpeechMs >= silenceToEndMs
        ) {
            utteranceStartMs = -1L
            lastSpeechMs = -1L
        }
        if (utteranceStartMs < 0) {
            // No utterance open: drop any buffered transient, close the gate.
            // FIX56: in continuous mode the dropped pre-roll and this
            // block are compensated with silence, so no time is lost
            // from the stream (see the class doc).
            val droppedBytes = preRollBytes
            preRoll.clear()
            preRollBytes = 0
            sending = false
            // FIX57: sending episode over; the next utterance starts
            // a fresh episode for the starvation clock.
            episodeRealMs = 0L
            return if (continuousStream) {
                silenceBlocks(droppedBytes + pcm.size, pcm.size)
            } else {
                emptyList()
            }
        }
        val speechSpan = lastSpeechMs - utteranceStartMs
        if (sending || speechSpan >= minSpeechSpanMs) {
            val out = ArrayList<ByteArray>(preRoll.size + 1)
            out.addAll(preRoll)
            preRoll.clear()
            preRollBytes = 0
            sending = true
            out.add(pcm)
            // FIX57: real audio is flowing. Once this episode has
            // carried a sustained amount, stamp the starvation clock
            // (and keep stamping while it flows). Brief
            // peak-triggered trickle episodes never reach the bar,
            // so they cannot block threshold relaxation.
            var sentBytes = 0
            for (block in out) sentBytes += block.size
            episodeRealMs += durationMs(sentBytes)
            if (episodeRealMs >= SUSTAINED_SEND_MS) {
                lastRealAudioSentAtMs = nowMs
            }
            return out
        }
        preRoll.addLast(pcm)
        preRollBytes += pcm.size
        var trimmedBytes = 0
        while (preRollBytes > maxPreRollBytes && preRoll.isNotEmpty()) {
            val dropped = preRoll.removeFirst().size
            preRollBytes -= dropped
            trimmedBytes += dropped
        }
        // FIX56: pre-roll overflow trimmed the oldest held blocks.
        // In continuous mode emit silence for them now (they were the
        // oldest part of the stream, so order is preserved); the
        // rest of the hold is still just a delay, made whole by the
        // flush. Outside continuous mode they are dropped as before.
        return if (continuousStream && trimmedBytes > 0) {
            silenceBlocks(trimmedBytes, pcm.size)
        } else {
            emptyList()
        }
    }

    @Synchronized
    fun reset() {
        // FIX62: close any open phrase segment; segSeq keeps
        // counting across reconnects so ids stay unique per session.
        if (segOnsetMs >= 0) {
            onSpeechSegment?.invoke(segSeq, segOnsetMs, segLastSpeechMs, true)
            segOnsetMs = -1L
            segLastSpeechMs = -1L
        }
        peakRmsSinceRead = 0f
        utteranceStartMs = -1L
        lastSpeechMs = -1L
        lastUtteranceStartMs = -1L
        lastSentenceStartMs = -1L
        lastSpeechAtMs = -1L
        preRoll.clear()
        preRollBytes = 0
        sending = false
        episodeRealMs = 0L
        lastBlockRms = 0f
        // FIX57: effectiveSpeechRms, firstBlockAtMs and
        // lastRealAudioSentAtMs are deliberately NOT reset. reset()
        // runs on every (re)connect — key rotation, stall watchdog,
        // output-stall switch — while the input level that the
        // threshold adapted to survives reconnects. Restoring 600
        // here was the FIX56 stall root cause: after rotation the
        // gate went deaf and could never re-relax while quiet
        // speech was present. The gate itself is recreated with the
        // manager each dubbing session, so a fresh user session
        // still starts from the default threshold.
        // FIX56: continuousStream is NOT reset here — it follows the
        // capture source, which survives reconnects (see the field).
    }

    /** Whether an utterance is currently open (audio flowing to Gemini). */
    @Synchronized fun isSending(): Boolean = sending

    /** Start of the most recent utterance, or -1 if none has been seen. */
    fun lastUtteranceStartMs(): Long = lastUtteranceStartMs

    /** Start of the most recent sentence, or -1 if none has been seen. */
    fun lastSentenceStartMs(): Long = lastSentenceStartMs

    /** Time of the most recent speech frame, or -1 if none has been seen. */
    fun lastSpeechAtMs(): Long = lastSpeechAtMs

    /** RMS over every 4th sample — plenty for a speech/noise decision. */
    private fun rmsOf(pcm: ByteArray): Float {
        if (pcm.size < 2) return 0f
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val low = pcm[i].toInt() and 0xFF
            val high = pcm[i + 1].toInt()
            val sample = ((high shl 8) or low).toShort()
            val f = sample / 32768f
            sum += (f * f).toDouble()
            count++
            i += 8
        }
        if (count == 0) return 0f
        return kotlin.math.sqrt(sum / count).toFloat()
    }
}
