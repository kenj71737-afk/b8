package com.alad.app.core.mimvox

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * FIX59: decode a Mimvox audio file (whatever container the hub
 * returns — wav/mp3/m4a/ogg/flac) into the 24 kHz 16-bit mono
 * PCM that AudioPlayerManager plays, so the Mimvox voice goes
 * through the exact same playback path as the Gemini voice:
 * same volume slider, same AGC/limiter, same headphone routing,
 * and — critically — the same isDubSounding() accounting that
 * drives the FIX53 half-duplex echo gate on the MIC path. A
 * separate MediaPlayer would bypass all of that and the mic
 * would hear the app's own dub voice and feed it back to
 * Gemini (the FIX52 loop).
 *
 * Decoding uses MediaExtractor + MediaCodec (no extra
 * dependency). Multi-channel output is downmixed to mono and
 * any sample rate is linearly resampled to 24 kHz. Returns null
 * on failure (already logged); the caller skips that sentence
 * and the queue moves on.
 */
object MimvoxAudioDecoder {

    private const val TAG = "MimvoxAudioDecoder"
    const val TARGET_SAMPLE_RATE = 24000

    fun decodeToPcm24kMono(context: Context, audioBytes: ByteArray): ByteArray? {
        if (audioBytes.isEmpty()) return null
        val tmp = try {
            File.createTempFile("mimvox-", ".audio", context.cacheDir)
        } catch (e: Exception) {
            Log.w(TAG, "FIX59 decode: cannot create temp file", e)
            return null
        }
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            tmp.writeBytes(audioBytes)
            extractor = MediaExtractor()
            extractor.setDataSource(tmp.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) {
                Log.w(TAG, "FIX59 decode: no audio track in ${audioBytes.size} bytes")
                return null
            }
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            Log.i(TAG, "FIX59 decode: mime=$mime rate=$sampleRate channels=$channels bytes=${audioBytes.size}")

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val mono = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            // Hard ceiling so a corrupt file can never wedge the
            // queue worker: ~10 minutes of audio is far beyond
            // any merged batch (300 chars reads in well under a
            // minute), and the wall-clock guard bounds the loop
            // even if the codec never signals EOS.
            val maxMonoBytes = TARGET_SAMPLE_RATE * 2 * 600
            val deadlineMs = System.currentTimeMillis() + 60_000L

            while (!outputDone) {
                if (System.currentTimeMillis() > deadlineMs) {
                    Log.w(TAG, "FIX59 decode: timed out after 60s")
                    return null
                }
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                        if (inputBuffer == null) {
                            inputDone = true
                        } else {
                            val size = extractor.readSampleData(inputBuffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(
                                    inputIndex, 0, 0, 0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(
                                    inputIndex, 0, size,
                                    extractor.sampleTime.coerceAtLeast(0L), 0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }
                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        Log.i(TAG, "FIX59 decode: output format rate=$sampleRate channels=$channels")
                    }
                    outputIndex >= 0 -> {
                        val outputBuffer = codec.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && bufferInfo.size > 0) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            appendDownmixed(mono, outputBuffer, channels.coerceAtLeast(1))
                            if (mono.size() > maxMonoBytes * 4) {
                                Log.w(TAG, "FIX59 decode: output too large, aborting")
                                codec.releaseOutputBuffer(outputIndex, false)
                                return null
                            }
                        }
                        val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                        if (eos) outputDone = true
                    }
                }
            }

            val monoPcm = mono.toByteArray()
            if (monoPcm.isEmpty()) {
                Log.w(TAG, "FIX59 decode: decoded to zero samples")
                return null
            }
            val resampled = resampleTo24k(monoPcm, sampleRate)
            Log.i(
                TAG,
                "FIX59 decode: ${monoPcm.size} mono bytes @${sampleRate}Hz -> " +
                    "${resampled.size} bytes @${TARGET_SAMPLE_RATE}Hz " +
                    "(${"%.1f".format(resampled.size / 48000.0)}s)"
            )
            return resampled
        } catch (e: Exception) {
            Log.w(TAG, "FIX59 decode failed", e)
            return null
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor?.release()
            } catch (_: Exception) {
            }
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    /** Append one codec output buffer (16-bit PCM, interleaved)
     *  to [out] as mono by averaging channels. */
    private fun appendDownmixed(out: ByteArrayOutputStream, buffer: ByteBuffer, channels: Int) {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val frameCount = buffer.remaining() / (2 * channels)
        val bytes = ByteArray(frameCount * 2)
        for (frame in 0 until frameCount) {
            var sum = 0
            for (ch in 0 until channels) {
                sum += buffer.short.toInt()
            }
            val sample = (sum / channels).coerceIn(-32768, 32767)
            bytes[frame * 2] = (sample and 0xFF).toByte()
            bytes[frame * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        out.write(bytes)
    }

    /** Linear-interpolation resample of 16-bit mono PCM to
     *  24 kHz. Speech from a TTS file does not need a polyphase
     *  filter; linear is inaudible here and has no dependency. */
    private fun resampleTo24k(pcm: ByteArray, fromRate: Int): ByteArray {
        if (fromRate == TARGET_SAMPLE_RATE || fromRate <= 0) return pcm
        val inSamples = pcm.size / 2
        if (inSamples == 0) return pcm
        val outSamples = (inSamples.toLong() * TARGET_SAMPLE_RATE / fromRate).toInt()
            .coerceAtLeast(1)
        val out = ByteArray(outSamples * 2)
        fun sampleAt(index: Int): Int {
            val i = index.coerceIn(0, inSamples - 1) * 2
            val low = pcm[i].toInt() and 0xFF
            val high = pcm[i + 1].toInt()
            return ((high shl 8) or low).toShort().toInt()
        }
        for (n in 0 until outSamples) {
            val srcPos = n.toDouble() * fromRate / TARGET_SAMPLE_RATE
            val srcIndex = srcPos.toInt()
            val frac = srcPos - srcIndex
            val a = sampleAt(srcIndex)
            val b = sampleAt(srcIndex + 1)
            val value = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767)
            out[n * 2] = (value and 0xFF).toByte()
            out[n * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }
}
