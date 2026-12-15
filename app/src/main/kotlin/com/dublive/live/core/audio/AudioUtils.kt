package com.dublive.live.core.audio

import kotlin.math.sqrt

/**
 * Utility functions for audio signal processing and amplitude calculation.
 */
object AudioUtils {

    private const val MAX_AMPLITUDE_16BIT = 32767f

    /**
     * Calculates the Root Mean Square (RMS) of 16-bit signed PCM audio bytes.
     */
    fun calculateRms(pcmData: ByteArray): Float {
        if (pcmData.isEmpty()) return 0f

        var sum = 0.0
        val sampleCount = pcmData.size / 2

        for (i in 0 until sampleCount) {
            val byteIndex = i * 2
            if (byteIndex + 1 < pcmData.size) {
                val low = pcmData[byteIndex].toInt() and 0xFF
                val high = pcmData[byteIndex + 1].toInt() shl 8
                val sample = (low or high).toShort().toFloat()
                sum += sample * sample
            }
        }

        return if (sampleCount > 0) {
            sqrt(sum / sampleCount).toFloat()
        } else {
            0f
        }
    }

    /**
     * Normalizes the RMS value to a 0.0f - 1.0f range with an optional visual boost factor.
     */
    fun normalizeRms(rms: Float, boostFactor: Float = 3.0f): Float {
        return (rms / MAX_AMPLITUDE_16BIT * boostFactor).coerceIn(0f, 1f)
    }

    /**
     * Applies a low-pass filter to smooth amplitude transitions for fluid UI animations.
     */
    fun smoothAmplitude(current: Float, target: Float, alpha: Float = 0.5f): Float {
        return current * (1f - alpha) + target * alpha
    }

    /**
     * FIX56: peak absolute sample of a 16-bit mono PCM chunk (0 =
     * digital silence). The service uses it to tell real dub-voice
     * chunks from the model's silence padding (98% of output chunks
     * in the FIX53 test were all-zero PCM): only voice chunks may
     * start a latency burst or count as translated output for the
     * stall watchdog. Same scan as AudioPlayerManager's private
     * copy; chunks are ~3 KB, negligible next to the DSP pass.
     */
    fun peakAbs(pcmData: ByteArray): Int {
        var peak = 0
        var i = 0
        while (i + 1 < pcmData.size) {
            val low = pcmData[i].toInt() and 0xFF
            val high = pcmData[i + 1].toInt()
            val sample = ((high shl 8) or low).toShort().toInt()
            val a = if (sample < 0) -sample else sample
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }

    /**
     * Complete pipeline: takes raw PCM data and the previous amplitude,
     * calculates RMS, normalizes it, and returns the smoothed amplitude.
     */
    fun processPcmAmplitude(pcmData: ByteArray, currentAmplitude: Float): Float {
        val rms = calculateRms(pcmData)
        val normalized = normalizeRms(rms, boostFactor = 3.0f)
        return smoothAmplitude(current = currentAmplitude, target = normalized, alpha = 0.5f)
    }
}
