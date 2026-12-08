package com.alad.app.core.audio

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
    private val preRoll = ArrayDeque<ByteArray>()
    private var preRollBytes: Int = 0
    private var sending: Boolean = false

    // FIX54: last block's RMS (diagnostics) + the effective speech
    // threshold. Starts at speechRms and relaxes down while the mic
    // is live but no speech is detected (see feed()); kept for the
    // session, reset in reset().
    @Volatile var lastBlockRms: Float = 0f
        private set
    @Volatile var effectiveSpeechRms: Float = speechRms
        private set
    private var firstBlockAtMs: Long = -1L

    // FIX56: continuous-stream mode (see the class doc). Set by the
    // service when the capture source is the MIC fallback; cleared
    // on the system-capture path. Deliberately NOT cleared by
    // reset(): reset() runs on every (re)connect, while the capture
    // source — and therefore this flag — survives reconnects.
    @Volatile var continuousStream: Boolean = false
        private set

    fun setContinuousStream(enabled: Boolean) {
        continuousStream = enabled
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
        // 600 (default) -> 300 after 60 s with no speech -> 200
        // after 120 s. Floor 200 keeps quiet room noise out while
        // still admitting a quiet speaker.
        private const val RELAXED_MID_RMS = 300f / 32768f
        private const val RELAXED_MIN_RMS = 200f / 32768f
    }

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
        if (firstBlockAtMs < 0) firstBlockAtMs = nowMs
        // FIX54: adaptive threshold — the FIX53 test stayed deaf for
        // ~50 min because the mic input sat just below the fixed
        // 600/32768 threshold (media volume 6/15): no utterance ever
        // opened, zero audio reached Gemini. If no speech has been
        // seen for 60 s while blocks keep arriving, the threshold
        // steps down 600 -> 300 -> 200 (floor) so a quiet input can
        // still open the gate. The 150 ms span rule + the spectral
        // gate still filter transients and music; the relaxed
        // threshold is kept for the session (reset in reset()).
        if (!sending) {
            val quietSince = if (lastSpeechAtMs >= 0) lastSpeechAtMs else firstBlockAtMs
            val quietMs = nowMs - quietSince
            if (quietMs >= 120_000L && effectiveSpeechRms > RELAXED_MIN_RMS) {
                effectiveSpeechRms = RELAXED_MIN_RMS
            } else if (quietMs >= 60_000L && effectiveSpeechRms > RELAXED_MID_RMS) {
                effectiveSpeechRms = RELAXED_MID_RMS
            }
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
        if (rms >= effectiveSpeechRms && spectralGateEnabled && !sending) {
            if (!spectralGate.isSpeechLike(firstFrameSamples(pcm))) {
                return if (continuousStream) silenceBlocks(pcm.size, pcm.size) else emptyList()
            }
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
        utteranceStartMs = -1L
        lastSpeechMs = -1L
        lastUtteranceStartMs = -1L
        lastSentenceStartMs = -1L
        lastSpeechAtMs = -1L
        preRoll.clear()
        preRollBytes = 0
        sending = false
        // FIX54: fresh VAD state for the new session.
        lastBlockRms = 0f
        effectiveSpeechRms = speechRms
        firstBlockAtMs = -1L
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
