package com.alad.app.core.audio

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * FIX58: speaker-gender / female-speaker classification from the
 * fundamental frequency (F0) of the ORIGINAL speech.
 *
 * Gemini Live Translate returns no speaker diarization in a live
 * session (inputTranscription is text only), and the preset dub
 * voice is fixed in the session setup — so the app classifies the
 * speaker itself from the captured PCM and reconnects with the
 * matching preset voice when the speaker changes.
 *
 * Method: 32 ms frames (512 samples at 16 kHz), normalized
 * autocorrelation over lags for 85–260 Hz, a clarity + RMS +
 * spectral-shape gate so music/noise frames do not vote, then the
 * median F0 of the current utterance. Median <= 160 Hz -> male,
 * >= 170 Hz -> female, between -> uncertain (keep the current
 * voice; never guess). Female utterances are clustered by median
 * F0 into at most two slots so two different women get two
 * different dub voices; a second cluster only forms when a female
 * median differs from the first cluster by >= 40 Hz on a sustained
 * utterance, so one woman's intonation does not split into two
 * voices.
 *
 * Decisions are emitted while the utterance is still running (once
 * enough confident frames exist) so the voice can switch before
 * the translation of the new speaker is spoken, and again as a
 * final log line when the utterance closes. Pure Kotlin, no
 * Android dependencies; the caller passes a monotonic timestamp.
 */
class SpeakerPitchClassifier(
    private val sampleRateHz: Int = 16000
) {
    enum class Slot { MALE, FEMALE_1, FEMALE_2, UNCERTAIN }

    data class Decision(
        val utteranceId: Int,
        val slot: Slot,
        val medianF0Hz: Float,
        val confidentFrames: Int,
        val voicedMs: Long,
        val utteranceStartMs: Long,
        val final: Boolean,
        val femaleCluster1Hz: Float,
        val femaleCluster2Hz: Float
    )

    companion object {
        private const val FRAME_SAMPLES = 512 // 32 ms at 16 kHz
        private const val MIN_F0_HZ = 85f
        private const val MAX_F0_HZ = 260f
        // A frame votes only if it is loud enough and periodic
        // enough. The MIC path's speech RMS sits near 0.01
        // (FIX56 measurement); 180/32768 = 0.0055 keeps quiet
        // speech while rejecting room noise.
        private const val MIN_RMS = 180f / 32768f
        private const val MIN_CLARITY = 0.55f
        // Gender boundary with an uncertain band: typical adult
        // male F0 85-180 Hz, female 165-255 Hz; the overlap zone
        // must not flip the voice on a guess.
        private const val MALE_MAX_HZ = 160f
        private const val FEMALE_MIN_HZ = 170f
        // A decision needs this much confident voiced audio in the
        // utterance (about 0.5 s of actual voicing).
        private const val MIN_CONFIDENT_FRAMES = 16
        private const val MIN_VOICED_MS = 450L
        // Pause that closes an utterance (matches the send gate's
        // 450 ms end-of-utterance silence, a little longer so a
        // clause break does not split one speaker turn).
        private const val UTTERANCE_GAP_MS = 700L
        // Female clustering: same woman stays within ~35 Hz of her
        // cluster centre; a second woman must differ by >= 40 Hz.
        private const val FEMALE_SAME_CLUSTER_HZ = 35f
        private const val FEMALE_NEW_CLUSTER_HZ = 40f
        // Re-emit a running decision at most this often per
        // utterance (the service applies its own hysteresis).
        private const val REEMIT_MS = 500L
    }

    private val spectralGate = SpectralGate()

    // Sample accumulator: capture callbacks deliver variable-size
    // blocks; pitch frames are fixed 512-sample windows.
    private val pending = ArrayDeque<Short>()
    private var utteranceId = 0
    private var utteranceStartMs = -1L
    private var lastVoicedMs = -1L
    private var voicedMs = 0L
    private val f0s = ArrayList<Float>()
    private var lastEmitMs = -1L
    private var lastEmittedSlot: Slot? = null

    // Female cluster centres (median F0), 0 = not formed yet.
    // Session-scoped: they survive reconnects (the classifier is
    // owned by the service for the whole dubbing session).
    private var femaleCluster1Hz = 0f
    private var femaleCluster2Hz = 0f

    /**
     * Feed one PCM block (16-bit mono at [sampleRateHz]). [held]
     * marks echo-gate-held mic audio: the samples are the dub
     * voice coming back through the speakers, so they must not
     * vote — only the timestamp advances (the utterance gap clock
     * still runs). Returns any decisions that became due.
     */
    @Synchronized
    fun feed(pcm: ByteArray, nowMs: Long, held: Boolean = false): List<Decision> {
        val out = ArrayList<Decision>()
        // Close the utterance on a long enough voicing gap. Done
        // here (not on a timer) so the final decision is logged
        // with the next block; the gap clock uses block arrival
        // times, which track real time on every capture path.
        if (utteranceStartMs >= 0 && lastVoicedMs >= 0 &&
            nowMs - lastVoicedMs >= UTTERANCE_GAP_MS
        ) {
            closeUtterance()?.let { out.add(it) }
        }
        if (held) return out

        var i = 0
        while (i + 1 < pcm.size) {
            val low = pcm[i].toInt() and 0xFF
            val high = pcm[i + 1].toInt()
            pending.addLast(((high shl 8) or low).toShort())
            i += 2
        }
        while (pending.size >= FRAME_SAMPLES) {
            val frame = ShortArray(FRAME_SAMPLES)
            for (k in 0 until FRAME_SAMPLES) frame[k] = pending.removeFirst()
            val f0 = estimateF0(frame)
            if (f0 != null) {
                if (utteranceStartMs < 0) {
                    utteranceId++
                    utteranceStartMs = nowMs
                    voicedMs = 0L
                    f0s.clear()
                    lastEmitMs = -1L
                    lastEmittedSlot = null
                }
                f0s.add(f0)
                voicedMs += FRAME_SAMPLES * 1000L / sampleRateHz
                lastVoicedMs = nowMs
                maybeEmit(nowMs)?.let { out.add(it) }
            }
        }
        return out
    }

    /** Flush at session stop: final decision for an open utterance. */
    @Synchronized
    fun finish(): Decision? = closeUtterance()

    private fun maybeEmit(nowMs: Long): Decision? {
        if (f0s.size < MIN_CONFIDENT_FRAMES || voicedMs < MIN_VOICED_MS) return null
        val median = median(f0s)
        val slot = classify(median, allowNewCluster = voicedMs >= 1200L)
        if (slot == Slot.UNCERTAIN) return null
        val due = lastEmitMs < 0 || nowMs - lastEmitMs >= REEMIT_MS ||
            slot != lastEmittedSlot
        if (!due) return null
        lastEmitMs = nowMs
        lastEmittedSlot = slot
        return Decision(
            utteranceId, slot, median, f0s.size, voicedMs,
            utteranceStartMs, false, femaleCluster1Hz, femaleCluster2Hz
        )
    }

    private fun closeUtterance(): Decision? {
        if (utteranceStartMs < 0) return null
        val start = utteranceStartMs
        val frames = f0s.size
        val voiced = voicedMs
        val decision = if (frames >= MIN_CONFIDENT_FRAMES && voiced >= MIN_VOICED_MS) {
            val median = median(f0s)
            val slot = classify(median, allowNewCluster = true)
            Decision(
                utteranceId, slot, median, frames, voiced, start,
                true, femaleCluster1Hz, femaleCluster2Hz
            )
        } else if (frames > 0) {
            // Too little confident voicing to classify: still log
            // the utterance as uncertain so a test can see it.
            Decision(
                utteranceId, Slot.UNCERTAIN, median(f0s), frames,
                voiced, start, true, femaleCluster1Hz, femaleCluster2Hz
            )
        } else {
            null
        }
        utteranceStartMs = -1L
        lastVoicedMs = -1L
        voicedMs = 0L
        f0s.clear()
        lastEmitMs = -1L
        lastEmittedSlot = null
        return decision
    }

    /**
     * Map an utterance median F0 to a speaker slot, maintaining
     * the two female clusters. A new second cluster only forms on
     * a sustained utterance ([allowNewCluster]) whose median is
     * far from the first cluster; otherwise the nearer cluster
     * wins. Cluster centres track their members with a slow EMA
     * so one woman's centre follows her natural range without
     * drifting into the other woman.
     */
    private fun classify(medianHz: Float, allowNewCluster: Boolean): Slot {
        if (medianHz <= MALE_MAX_HZ) return Slot.MALE
        if (medianHz < FEMALE_MIN_HZ) return Slot.UNCERTAIN
        if (femaleCluster1Hz == 0f) {
            femaleCluster1Hz = medianHz
            return Slot.FEMALE_1
        }
        val d1 = abs(medianHz - femaleCluster1Hz)
        if (femaleCluster2Hz == 0f) {
            if (allowNewCluster && d1 >= FEMALE_NEW_CLUSTER_HZ) {
                femaleCluster2Hz = medianHz
                return Slot.FEMALE_2
            }
            if (d1 <= FEMALE_SAME_CLUSTER_HZ) {
                femaleCluster1Hz += (medianHz - femaleCluster1Hz) * 0.15f
            }
            return Slot.FEMALE_1
        }
        val d2 = abs(medianHz - femaleCluster2Hz)
        return if (d1 <= d2) {
            if (d1 <= FEMALE_SAME_CLUSTER_HZ) {
                femaleCluster1Hz += (medianHz - femaleCluster1Hz) * 0.15f
            }
            Slot.FEMALE_1
        } else {
            if (d2 <= FEMALE_SAME_CLUSTER_HZ) {
                femaleCluster2Hz += (medianHz - femaleCluster2Hz) * 0.15f
            }
            Slot.FEMALE_2
        }
    }

    private fun median(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid]
        else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    /**
     * F0 of one frame by normalized autocorrelation, or null when
     * the frame is not confidently voiced speech. The smallest lag
     * whose correlation is within 90% of the best is preferred, so
     * a strong second harmonic does not halve the pitch (the
     * classic octave error that would make a woman classify as a
     * man). Parabolic interpolation refines the peak.
     */
    private fun estimateF0(frame: ShortArray): Float? {
        var sumSq = 0.0
        var mean = 0.0
        for (s in frame) mean += s.toDouble()
        mean /= frame.size
        val x = DoubleArray(frame.size)
        for (i in frame.indices) {
            x[i] = (frame[i] - mean) / 32768.0
            sumSq += x[i] * x[i]
        }
        val rms = sqrt(sumSq / frame.size)
        if (rms < MIN_RMS) return null
        // Music/noise must not vote: reuse the FIX44 spectral
        // shape gate on the first 20 ms of the frame.
        if (!spectralGate.isSpeechLike(frame.copyOf(minOf(320, frame.size)))) return null

        val minLag = (sampleRateHz / MAX_F0_HZ).toInt() // 61
        val maxLag = (sampleRateHz / MIN_F0_HZ).toInt() // 188
        val corr = DoubleArray(maxLag + 2)
        var best = -1.0
        var bestLag = -1
        for (lag in minLag..maxLag) {
            var num = 0.0
            var denA = 0.0
            var denB = 0.0
            val n = frame.size - lag
            for (i in 0 until n) {
                num += x[i] * x[i + lag]
                denA += x[i] * x[i]
                denB += x[i + lag] * x[i + lag]
            }
            val den = sqrt(denA * denB)
            val c = if (den > 0) num / den else 0.0
            corr[lag] = c
            if (c > best) {
                best = c
                bestLag = lag
            }
        }
        if (bestLag < 0 || best < MIN_CLARITY) return null
        // Octave guard: prefer the shortest local peak that is
        // nearly as strong as the best.
        var lag = bestLag
        for (l in minLag..maxLag) {
            val isPeak = corr[l] >= corr[l - 1] && corr[l] >= corr[l + 1]
            if (isPeak && corr[l] >= best * 0.90) {
                lag = l
                break
            }
        }
        // Parabolic interpolation around the peak.
        var refined = lag.toDouble()
        if (lag > minLag && lag < maxLag) {
            val a = corr[lag - 1]
            val b = corr[lag]
            val c = corr[lag + 1]
            val denom = a - 2 * b + c
            if (abs(denom) > 1e-9) {
                val shift = 0.5 * (a - c) / denom
                if (abs(shift) <= 1.0) refined += shift
            }
        }
        val f0 = (sampleRateHz / refined).toFloat()
        // Sanity: keep only plausible voice pitch; a frame outside
        // the band is an artifact, not a vote.
        if (f0 < MIN_F0_HZ - 5f || f0 > MAX_F0_HZ + 15f) return null
        return f0
    }
}
