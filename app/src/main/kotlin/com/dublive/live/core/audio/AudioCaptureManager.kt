package com.dublive.live.core.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.projection.MediaProjection
import android.util.Log
import kotlin.math.floor

class AudioCaptureManager {
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var isRecording = false

    /**
     * FIX52: which input the live session is actually listening to.
     * SYSTEM = AudioPlaybackCapture (the old path, still preferred:
     * it hears the video directly and never hears the dub voice).
     * MIC / MIC_44K = microphone fallback for devices where the
     * system refuses the capture config at build() — emulators
     * (MEmu Android 12: UnsupportedOperationException "could not
     * register audio policy") — and for any device where the
     * playback-capture record fails to initialise. The fallback
     * only engages when the main path fails, so behaviour on a
     * real phone (where playback capture works) is unchanged.
     * NONE = nothing started, or every attempt failed.
     */
    enum class CaptureSource(val statusText: String, val isMic: Boolean) {
        SYSTEM("Đang nghe tiếng hệ thống", false),
        MIC("Đang nghe bằng mic (tiếng hệ thống không thu được)", true),
        MIC_44K("Đang nghe bằng mic 44,1 kHz (tiếng hệ thống không thu được)", true),
        NONE("Chưa thu được tiếng", false),
    }

    /** Decided synchronously inside startCapture/startCaptureStereo. */
    var activeSource: CaptureSource = CaptureSource.NONE
        private set

    /** Fired once, synchronously, when the source is decided (or fails). */
    var onSourceChanged: ((CaptureSource) -> Unit)? = null

    companion object {
        private const val TAG = "AudioCaptureManager"
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        val MIN_BUFFER_SIZE = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        const val CHUNK_SIZE = 320 // 10ms of 16kHz 16-bit mono PCM (160 samples x 2 bytes)
        // FIX29: stereo capture for the voice-filter mode. 48 kHz stereo
        // is what the vocal remover needs; the same chunks are downmixed
        // to 16 kHz mono for Gemini, so translation input is unchanged.
        const val STEREO_SAMPLE_RATE = 48000
        const val STEREO_CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_STEREO
        const val STEREO_CHUNK_SIZE = 1920 // 10ms of 48kHz 16-bit stereo PCM (480 frames x 2 ch x 2 bytes)
        // FIX52: MIC fallback at 44.1 kHz (see startMicCapture).
        const val MIC_FALLBACK_RATE = 44100
        const val MIC_44K_CHUNK_BYTES = 882 // 10ms of 44.1kHz 16-bit mono PCM (441 samples x 2 bytes)
    }

    private fun setSource(source: CaptureSource) {
        activeSource = source
        Log.i(TAG, "Capture source: $source")
        try {
            onSourceChanged?.invoke(source)
        } catch (e: Exception) {
            Log.w(TAG, "onSourceChanged threw", e)
        }
    }

    @SuppressLint("MissingPermission")
    fun startCapture(mediaProjection: MediaProjection, appUid: Int, onAudioData: (ByteArray) -> Unit) {
        if (isRecording) return

        var record: AudioRecord? = null
        try {
            val configBuilder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

            // Do not exclude DubLive's own UID: BrowserActivity plays the source video
            // under the same UID. Excluding it prevents browser audio reaching Gemini.
            // Translated output uses USAGE_ASSISTANT, not the MEDIA/GAME/UNKNOWN usages
            // captured above, avoiding feedback from the Vietnamese voice.
            val config = configBuilder.build()

            val format = AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG)
                .build()

            val bufferSize = maxOf(MIN_BUFFER_SIZE, CHUNK_SIZE * 4)

            record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(bufferSize)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize! State: ${record.state}")
                throw IllegalStateException("AudioPlaybackCapture AudioRecord not initialized (state=${record.state})")
            }

            record.startRecording()
            audioRecord = record
            isRecording = true
            setSource(CaptureSource.SYSTEM)
            Log.d(TAG, "AudioPlaybackCapture started successfully. Recording state: ${record.recordingState}")

            startMonoReadLoop(record, CHUNK_SIZE, onAudioData)
        } catch (e: Exception) {
            // FIX52: on emulators (MEmu Android 12) build() itself throws
            // UnsupportedOperationException ("could not register audio
            // policy") and the old code just logged and left the session
            // with no audio at all ("Waiting for speech input..."
            // forever, 0 subtitles, 0 dub voice). Fall back to the
            // microphone instead of leaving the session silent.
            try {
                record?.release()
            } catch (_: Exception) {
            }
            if (audioRecord == null) {
                Log.w(TAG, "AudioPlaybackCapture unavailable, falling back to MIC", e)
                startMicCapture(onAudioData)
            }
        }
    }

    /**
     * FIX29: stereo capture for the voice-filter mode. Each 10 ms stereo
     * chunk goes two ways: raw to [onStereoAudioData] (background pipeline:
     * vocal removal + alarm-stream playback) and downmixed to 16 kHz mono
     * for [onMonoAudioData] (Gemini input — byte-identical in shape to what
     * [startCapture] delivers, so the translation path needs no changes).
     * The mono path is deliberately kept separate from [startCapture]:
     * the old method is untouched, so browser mode behaves exactly as
     * before.
     */
    @SuppressLint("MissingPermission")
    fun startCaptureStereo(
        mediaProjection: MediaProjection,
        appUid: Int,
        onMonoAudioData: (ByteArray) -> Unit,
        onStereoAudioData: (ByteArray) -> Unit
    ) {
        if (isRecording) return

        var record: AudioRecord? = null
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            // NOTE: USAGE_NOTIFICATION is deliberately NOT matched —
            // the filtered background plays on the notification stream
            // (FIX49; was USAGE_ALARM), so it must not be re-captured
            // (that would feed the background back into itself).

            val format = AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(STEREO_SAMPLE_RATE)
                .setChannelMask(STEREO_CHANNEL_CONFIG)
                .build()

            val minStereoBuffer = AudioRecord.getMinBufferSize(STEREO_SAMPLE_RATE, STEREO_CHANNEL_CONFIG, AUDIO_FORMAT)
            val bufferSize = maxOf(minStereoBuffer, STEREO_CHUNK_SIZE * 8) // ~80 ms absorbs write stalls

            record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(bufferSize)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "Stereo AudioRecord failed to initialize! State: ${record.state}")
                throw IllegalStateException("Stereo AudioPlaybackCapture AudioRecord not initialized (state=${record.state})")
            }

            record.startRecording()
            audioRecord = record
            isRecording = true
            setSource(CaptureSource.SYSTEM)
            Log.d(TAG, "Stereo AudioPlaybackCapture started (48kHz)")

            startStereoReadLoop(record, onMonoAudioData, onStereoAudioData)
        } catch (e: Exception) {
            // FIX52: same MIC fallback as the mono path (see startCapture).
            try {
                record?.release()
            } catch (_: Exception) {
            }
            if (audioRecord == null) {
                Log.w(TAG, "Stereo AudioPlaybackCapture unavailable, falling back to MIC", e)
                startMicCaptureStereo(onMonoAudioData, onStereoAudioData)
            }
        }
    }

    // ---- FIX52: microphone fallback -------------------------------------

    /**
     * Mono MIC fallback. Tries, in order:
     * 1. VOICE_COMMUNICATION @ 16 kHz mono — the platform applies its
     *    own echo cancellation for this source, so the mic hears less
     *    of the dub voice playing on the speaker.
     * 2. MIC @ 16 kHz mono — plain microphone.
     * 3. MIC @ 44.1 kHz mono + linear-interpolation downsample to 16 kHz
     *    (some devices/emulators refuse 16 kHz but accept 44.1 kHz).
     * Output is 16 kHz mono PCM16, byte-identical in shape to what
     * [startCapture] delivers, so the Gemini pipeline needs no changes.
     * RECORD_AUDIO is already granted by the time capture starts
     * (MainActivity / TransparentCaptureActivity gate dubbing on it),
     * so no new permission flow is needed.
     */
    @SuppressLint("MissingPermission")
    private fun startMicCapture(onAudioData: (ByteArray) -> Unit) {
        val attempts = listOf(
            Triple(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE, CaptureSource.MIC),
            Triple(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CaptureSource.MIC),
            Triple(MediaRecorder.AudioSource.MIC, MIC_FALLBACK_RATE, CaptureSource.MIC_44K),
        )
        for ((source, rate, captureSource) in attempts) {
            var record: AudioRecord? = null
            try {
                val chunkBytes = if (rate == MIC_FALLBACK_RATE) MIC_44K_CHUNK_BYTES else CHUNK_SIZE
                record = buildMicRecord(source, rate, CHANNEL_CONFIG, chunkBytes * 4)
                record.startRecording()
                tryEnableEchoCanceler(record)
                audioRecord = record
                isRecording = true
                setSource(captureSource)
                Log.i(TAG, "MIC fallback started (source=$source, rate=$rate)")
                if (rate == MIC_FALLBACK_RATE) {
                    startMic44kReadLoop(record, onAudioData)
                } else {
                    startMonoReadLoop(record, CHUNK_SIZE, onAudioData)
                }
                return
            } catch (e: Exception) {
                Log.w(TAG, "MIC fallback attempt failed (source=$source, rate=$rate)", e)
                try {
                    record?.release()
                } catch (_: Exception) {
                }
            }
        }
        Log.e(TAG, "MIC fallback failed on all attempts — session has no audio input")
        setSource(CaptureSource.NONE)
    }

    /**
     * Stereo MIC fallback for the voice-filter mode. Tries 48 kHz stereo
     * MIC first (keeps the stereo contract for the background player);
     * if the device refuses stereo MIC, falls back to 16 kHz mono MIC
     * and upmixes it to 48 kHz stereo (each mono sample repeated 3x on
     * both channels) for the stereo callback, while the mono callback
     * gets the 16 kHz mono directly.
     */
    @SuppressLint("MissingPermission")
    private fun startMicCaptureStereo(
        onMonoAudioData: (ByteArray) -> Unit,
        onStereoAudioData: (ByteArray) -> Unit
    ) {
        for (source in listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
            var record: AudioRecord? = null
            try {
                record = buildMicRecord(source, STEREO_SAMPLE_RATE, STEREO_CHANNEL_CONFIG, STEREO_CHUNK_SIZE * 8)
                record.startRecording()
                tryEnableEchoCanceler(record)
                audioRecord = record
                isRecording = true
                setSource(CaptureSource.MIC)
                Log.i(TAG, "Stereo MIC fallback started (source=$source, 48kHz stereo)")
                startStereoReadLoop(record, onMonoAudioData, onStereoAudioData)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Stereo MIC fallback attempt failed (source=$source)", e)
                try {
                    record?.release()
                } catch (_: Exception) {
                }
            }
        }
        for (source in listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
            var record: AudioRecord? = null
            try {
                record = buildMicRecord(source, SAMPLE_RATE, CHANNEL_CONFIG, CHUNK_SIZE * 4)
                record.startRecording()
                tryEnableEchoCanceler(record)
                audioRecord = record
                isRecording = true
                setSource(CaptureSource.MIC)
                Log.i(TAG, "Stereo MIC fallback started (source=$source, 16kHz mono + upmix)")
                startMonoUpmixReadLoop(record, onMonoAudioData, onStereoAudioData)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Mono MIC fallback attempt failed (source=$source)", e)
                try {
                    record?.release()
                } catch (_: Exception) {
                }
            }
        }
        Log.e(TAG, "Stereo MIC fallback failed on all attempts — session has no audio input")
        setSource(CaptureSource.NONE)
    }

    private fun buildMicRecord(
        source: Int,
        sampleRate: Int,
        channelConfig: Int,
        minBufferBytes: Int
    ): AudioRecord {
        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AUDIO_FORMAT)
        val bufferSize = maxOf(if (minBuffer > 0) minBuffer else 0, minBufferBytes)
        val format = AudioFormat.Builder()
            .setEncoding(AUDIO_FORMAT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .build()
        val record = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("MIC AudioRecord not initialized (source=$source, rate=$sampleRate)")
        }
        return record
    }

    /**
     * Best-effort echo cancellation for the MIC path: the dub voice
     * plays on the speaker while the mic is open, so without AEC the
     * mic hears the translation and feeds it back to Gemini. Returns
     * silently when the device has no AEC or the effect cannot be
     * created (needs MODIFY_AUDIO_SETTINGS, declared in the manifest
     * as a normal permission). VOICE_COMMUNICATION already applies
     * platform echo handling on most devices; this is the extra guard.
     */
    private fun tryEnableEchoCanceler(record: AudioRecord) {
        try {
            if (!AcousticEchoCanceler.isAvailable()) {
                Log.i(TAG, "AcousticEchoCanceler not available on this device")
                return
            }
            val aec = AcousticEchoCanceler.create(record.audioSessionId)
            if (aec == null) {
                Log.i(TAG, "AcousticEchoCanceler.create returned null")
                return
            }
            aec.enabled = true
            echoCanceler = aec
            Log.i(TAG, "AcousticEchoCanceler enabled on session ${record.audioSessionId}")
        } catch (e: Exception) {
            Log.w(TAG, "Could not enable AcousticEchoCanceler", e)
        }
    }

    // ---- Read loops (shared by the system and MIC paths) -----------------

    private fun startMonoReadLoop(
        record: AudioRecord,
        chunkSize: Int,
        onAudioData: (ByteArray) -> Unit
    ) {
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(chunkSize)
            var chunksRead = 0
            while (isRecording) {
                val read = safeRead(record, buffer)
                if (read > 0) {
                    chunksRead++
                    if (chunksRead % 100 == 0) {
                        Log.d(TAG, "Captured 100 chunks of size $read ($chunkSize expected)")
                    }
                    onAudioData(buffer.copyOf(read))
                } else if (read < 0) {
                    Log.e(TAG, "AudioRecord read failed: $read")
                    break
                }
            }
        }, "AudioCaptureThread").start()
    }

    private fun startStereoReadLoop(
        record: AudioRecord,
        onMonoAudioData: (ByteArray) -> Unit,
        onStereoAudioData: (ByteArray) -> Unit
    ) {
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(STEREO_CHUNK_SIZE)
            while (isRecording) {
                val read = safeRead(record, buffer)
                if (read > 0) {
                    // Floor to whole stereo frames (defensive; reads are
                    // normally frame-aligned).
                    val aligned = read / 4 * 4
                    if (aligned > 0) {
                        onStereoAudioData(buffer.copyOf(aligned))
                        val mono = VoiceFilterDsp.stereo48kToMono16k(buffer, aligned)
                        if (mono.isNotEmpty()) onMonoAudioData(mono)
                    }
                } else if (read < 0) {
                    Log.e(TAG, "Stereo AudioRecord read failed: $read")
                    break
                }
            }
        }, "AudioCaptureThreadStereo").start()
    }

    private fun startMic44kReadLoop(
        record: AudioRecord,
        onAudioData: (ByteArray) -> Unit
    ) {
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(MIC_44K_CHUNK_BYTES)
            val resampler = Resampler44100To16000()
            while (isRecording) {
                val read = safeRead(record, buffer)
                if (read > 0) {
                    val down = resampler.process(buffer, read)
                    if (down.isNotEmpty()) onAudioData(down)
                } else if (read < 0) {
                    Log.e(TAG, "MIC 44.1k AudioRecord read failed: $read")
                    break
                }
            }
        }, "AudioCaptureThreadMic44k").start()
    }

    private fun startMonoUpmixReadLoop(
        record: AudioRecord,
        onMonoAudioData: (ByteArray) -> Unit,
        onStereoAudioData: (ByteArray) -> Unit
    ) {
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(CHUNK_SIZE)
            while (isRecording) {
                val read = safeRead(record, buffer)
                if (read > 0) {
                    val mono = buffer.copyOf(read)
                    onMonoAudioData(mono)
                    val stereo = mono16kToStereo48k(mono, read)
                    if (stereo.isNotEmpty()) onStereoAudioData(stereo)
                } else if (read < 0) {
                    Log.e(TAG, "Mono MIC AudioRecord read failed: $read")
                    break
                }
            }
        }, "AudioCaptureThreadMicUpmix").start()
    }

    private fun safeRead(record: AudioRecord, buffer: ByteArray): Int {
        return try {
            record.read(buffer, 0, buffer.size)
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord read threw", e)
            -1
        }
    }

    /**
     * 16 kHz mono -> 48 kHz stereo upmix for the stereo MIC fallback:
     * each mono sample is repeated 3x on both channels (L = R). No
     * filtering — the background player only needs the original audio
     * delayed; the mono downmix for Gemini is taken from the mono
     * callback directly, not from this upmix.
     */
    private fun mono16kToStereo48k(mono: ByteArray, length: Int): ByteArray {
        val samples = (length.coerceAtMost(mono.size) / 2).coerceAtLeast(0)
        val out = ByteArray(samples * 3 * 4)
        var o = 0
        for (i in 0 until samples) {
            val lo = mono[i * 2]
            val hi = mono[i * 2 + 1]
            repeat(3) {
                out[o++] = lo
                out[o++] = hi // L
                out[o++] = lo
                out[o++] = hi // R
            }
        }
        return out
    }

    /**
     * FIX52: 44.1 kHz -> 16 kHz mono resampler (linear interpolation).
     * Stateful across chunks: `phase` is an absolute position in input
     * samples, so a chunk boundary never drops or repeats a sample —
     * only the single sample before the chunk (`prev`) is needed to
     * interpolate across the boundary. Ratio 44100/16000 = 2.75625.
     */
    private class Resampler44100To16000 {
        private val ratio = 44100.0 / 16000.0
        private var phase = 0.0 // absolute input-sample position of the next output sample
        private var prev: Short = 0 // last sample of the previous chunk
        private var chunkStartAbs = 0L // absolute index of input[0] in the current chunk

        fun process(input: ByteArray, bytes: Int): ByteArray {
            val count = bytes / 2
            if (count <= 0) return ByteArray(0)
            val base = chunkStartAbs
            val out = ArrayList<Short>(count / 2 + 1)
            while (true) {
                val i0 = floor(phase).toLong()
                if (i0 + 1 > base + count - 1) break
                val frac = (phase - i0).toFloat()
                val s0 = sampleAt(input, count, base, i0).toInt()
                val s1 = sampleAt(input, count, base, i0 + 1).toInt()
                out.add((s0 + ((s1 - s0) * frac)).toInt().coerceIn(-32768, 32767).toShort())
                phase += ratio
            }
            val b = (count - 1) * 2
            prev = ((input[b + 1].toInt() shl 8) or (input[b].toInt() and 0xFF)).toShort()
            chunkStartAbs += count
            val outBytes = ByteArray(out.size * 2)
            for (i in out.indices) {
                outBytes[i * 2] = (out[i].toInt() and 0xFF).toByte()
                outBytes[i * 2 + 1] = ((out[i].toInt() shr 8) and 0xFF).toByte()
            }
            return outBytes
        }

        private fun sampleAt(input: ByteArray, count: Int, base: Long, abs: Long): Short {
            if (abs < base) return prev // abs == base - 1: the carried sample
            val idx = (abs - base).toInt().coerceIn(0, count - 1)
            val b = idx * 2
            return ((input[b + 1].toInt() shl 8) or (input[b].toInt() and 0xFF)).toShort()
        }
    }

    fun stopCapture() {
        isRecording = false
        // NOTE: do NOT fire onSourceChanged here — stopDubbing() resets
        // the session status to "Disconnected" first, and the callback
        // would overwrite it with "Chưa thu được tiếng".
        activeSource = CaptureSource.NONE
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping audioRecord", e)
        }
        audioRecord = null
        try {
            echoCanceler?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing echo canceler", e)
        }
        echoCanceler = null
    }
}
