package com.alad.app.core.mimvox

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.alad.app.core.audio.AudioPlayerManager
import com.alad.app.core.util.UtteranceFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * FIX59: Mimvox dub voice engine.
 *
 * Gemini Live still translates; in Mimvox mode the service
 * drops Gemini's own voice chunks and feeds the Vietnamese
 * outputTranscription here instead. This engine:
 *
 *  1. Accumulates transcription deltas into complete sentences
 *     (sentence terminator, or a silence gap for phrases with
 *     no terminator — same terminator set as the FIX54 bubble).
 *  2. Assigns each sentence a Mimvox voice by the speaker slot
 *     the FIX58 pitch classifier reports at sentence-completion
 *     time (Nữ 1 / Nữ 2 / Nam, or one fixed voice). Changing
 *     voice is just a different voice_id on the next request —
 *     the Gemini session is never reconnected for a Mimvox
 *     voice change.
 *  3. Queues sentences and synthesizes them ONE job at a time
 *     through the PC hub (submit + poll + download), decoding
 *     the returned file to 24 kHz PCM and playing it in
 *     sentence order through AudioPlayerManager — the same
 *     path as the Gemini voice, so volume, routing and the
 *     FIX53 echo gate (isDubSounding + 250 ms hangover) cover
 *     the Mimvox voice exactly like the Gemini voice. Playback
 *     is paced so the player's bounded channel (128 chunks,
 *     DROP_OLDEST) can never discard the head of a long file.
 *
 * Lag policy (the user accepted minutes of lag on 08/12, but
 * the voice must not fall behind forever): Mimvox on CPU takes
 * ~65-99 s to read a ~5 s sentence while new sentences arrive
 * every ~5-10 s, so the backlog grows by construction.
 *  - Merge: when the worker picks up work and >= 2 sentences
 *    are waiting, consecutive waiting sentences with the same
 *    slot+voice are merged into one synthesis of up to
 *    [MAX_MERGE_CHARS] chars (never across a gender boundary).
 *    One merged job pays the fixed synthesis overhead once.
 *    FIX60 raises the merge ceiling 300 -> 450 chars: replaying
 *    the FIX59 session showed larger batches amortize the
 *    per-job overhead without making a single job so long
 *    that nothing completes inside a normal viewing stretch.
 *  - Drop: while the estimated lag (in-flight remainder +
 *    waiting batches) exceeds the user-selected cap
 *    ([maxLagMinutes], FIX60 default 10 minutes, was a fixed
 *    4 minutes in FIX59), the OLDEST waiting sentence is
 *    dropped (logged with its text) until the estimate is
 *    back under the cap. The newest dialogue is what the
 *    voice eventually speaks. Raising the cap cannot beat
 *    CPU throughput; it stops the queue throwing away almost
 *    every sentence while one long job synthesizes.
 *  - The queue state ("chờ N câu, trễ ~X phút") is pushed to
 *    the UI through [onStatus] for the pill / main screen.
 *
 * Errors never wedge the session: a failed job is logged and
 * skipped, the queue moves on, and [onStatus] says what
 * happened (hub unreachable vs Mimvox API off vs job error).
 * Nothing switches back to the Gemini voice on its own unless
 * the service's auto-fallback option (default OFF) asks for it
 * via [onHardFailure].
 */
class MimvoxDubEngine(
    private val context: Context,
    private val hubUrlProvider: () -> String,
    /** slot -> (slot, voiceId) for a sentence completing now. */
    private val voiceResolver: () -> Pair<String, String>,
    private val playerProvider: () -> AudioPlayerManager?,
    private val onStatus: (String) -> Unit,
    private val onHardFailure: (String) -> Unit,
    initialMaxLagMinutes: Int = 10
) {

    companion object {
        private const val TAG = "MimvoxDubEngine"
        private const val MAX_MERGE_CHARS = 450
        private const val POLL_INTERVAL_MS = 2500L
        private const val SUBMIT_ATTEMPTS = 3
        private const val SUBMIT_RETRY_DELAY_MS = 10_000L
        private const val MAX_POLL_NETWORK_ERRORS = 12
        // Sentence flush timers: a buffer ending in a terminator
        // is complete after a short pause (the next delta would
        // have started a new sentence); a buffer with no
        // terminator flushes as a phrase after a longer silence.
        private const val TERMINATED_FLUSH_MS = 900L
        private const val PHRASE_FLUSH_MS = 2500L
        // Playback pacing: 200 ms chunks, never let more than
        // ~4 s sit in the player queue (its channel holds 128
        // chunks and drops the oldest beyond that).
        private const val PLAY_CHUNK_BYTES = 9600
        private const val PLAY_MAX_PENDING_MS = 4000L
    }

    private data class SentenceItem(
        val id: Int,
        val text: String,
        val slot: String,
        val voiceId: String,
        val enqueuedAtMs: Long
    )

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val running = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private var workerJob: Job? = null
    private var flushJob: Job? = null

    private val lock = Any()
    private val pending = ArrayDeque<SentenceItem>()
    private val sentenceBuffer = StringBuilder()
    private var lastDeltaAtMs = 0L
    private var nextSentenceId = 1
    private var inFlightBatch: List<SentenceItem> = emptyList()
    private var inFlightStartedAtMs = 0L
    private var inFlightEstSeconds = 0.0
    @Volatile private var lastErrorText: String = ""
    @Volatile private var lastErrorAtMs: Long = 0L
    private val queuedCount = AtomicInteger(0)
    private val droppedCount = AtomicInteger(0)
    private val playedCount = AtomicInteger(0)
    @Volatile private var maxLagMinutes: Int =
        initialMaxLagMinutes.coerceIn(4, 20)
    private val lastStatusAtMs = AtomicLong(0L)

    fun isRunning(): Boolean = running.get()

    /** Surface an error found outside the queue (e.g. the
     *  service's readiness probe on mode switch) in the status
     *  line, so the periodic queue status does not overwrite
     *  it. Cleared by the next successful read. */
    fun reportExternalError(text: String) {
        Log.w(TAG, "FIX59 external error: $text")
        setError(text)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val gen = generation.incrementAndGet()
        Log.i(
            TAG,
            "FIX60 Mimvox engine START (gen=$gen, hub=${hubUrlProvider()}, " +
                "maxLag=${maxLagMinutes}min, mergeMaxChars=$MAX_MERGE_CHARS)"
        )
        workerJob = scope.launch { workerLoop(gen) }
        flushJob = scope.launch { flushLoop(gen) }
        publishStatus(force = true)
    }

    /** Stop and discard everything waiting (mode switch back to
     *  Gemini, session stop). An in-flight poll/playback aborts
     *  at its next checkpoint via the generation counter, so no
     *  Mimvox audio can sound over the Gemini voice afterwards. */
    fun stop(reason: String) {
        if (!running.compareAndSet(true, false)) return
        generation.incrementAndGet()
        val discarded: Int
        synchronized(lock) {
            discarded = pending.size
            pending.clear()
            sentenceBuffer.setLength(0)
            inFlightBatch = emptyList()
        }
        workerJob?.cancel()
        flushJob?.cancel()
        workerJob = null
        flushJob = null
        Log.i(
            TAG,
            "FIX60 Mimvox engine STOP ($reason): discarded $discarded waiting sentences, " +
                "queued=${queuedCount.get()} dropped=${droppedCount.get()} " +
                "played=${playedCount.get()} maxLag=${maxLagMinutes}min"
        )
        onStatus("")
    }

    /** Discard waiting sentences + the partial sentence (video
     *  seek) but keep the engine running for the new scene. */
    fun clearQueue(reason: String) {
        generation.incrementAndGet()
        val discarded: Int
        synchronized(lock) {
            discarded = pending.size
            pending.clear()
            sentenceBuffer.setLength(0)
            inFlightBatch = emptyList()
        }
        Log.i(TAG, "FIX59 Mimvox queue cleared ($reason): $discarded waiting sentences discarded")
        if (running.get()) {
            // Restart the loops on the new generation so the
            // aborted in-flight job does not kill the worker.
            workerJob?.cancel()
            flushJob?.cancel()
            val gen = generation.get()
            workerJob = scope.launch { workerLoop(gen) }
            flushJob = scope.launch { flushLoop(gen) }
            publishStatus(force = true)
        }
    }

    // ------------------------------------------------------------------
    // Sentence accumulation
    // ------------------------------------------------------------------

    /** Feed one outputTranscription delta (Vietnamese). */
    fun onTranslatedDelta(deltaRaw: String) {
        if (!running.get()) return
        val delta = deltaRaw.trim()
        if (delta.isEmpty()) return
        synchronized(lock) {
            lastDeltaAtMs = SystemClock.elapsedRealtime()
            val current = sentenceBuffer.toString()
            when {
                current.isEmpty() -> sentenceBuffer.append(delta)
                delta.startsWith(current, ignoreCase = true) -> {
                    sentenceBuffer.setLength(0)
                    sentenceBuffer.append(delta)
                }
                current.startsWith(delta, ignoreCase = true) ||
                    current.endsWith(delta, ignoreCase = true) -> {
                    // Duplicate / already-contained delta: ignore.
                }
                else -> {
                    if (!current.endsWith(" ") &&
                        !delta.startsWith(" ") &&
                        !delta.startsWith(",") &&
                        !delta.startsWith(".") &&
                        !delta.startsWith("!") &&
                        !delta.startsWith("?")
                    ) {
                        sentenceBuffer.append(' ')
                    }
                    sentenceBuffer.append(delta)
                }
            }
            extractCompleteSentencesLocked()
        }
    }

    /** Flush whatever partial sentence is buffered (turn
     *  complete, session events). */
    fun flushBuffer(reason: String) {
        if (!running.get()) return
        synchronized(lock) {
            val text = sentenceBuffer.toString().trim()
            sentenceBuffer.setLength(0)
            if (text.isNotEmpty()) {
                Log.i(TAG, "FIX59 sentence flush ($reason): '$text'")
                enqueueLocked(text)
            }
        }
        publishStatus()
    }

    private fun isTerminator(c: Char): Boolean =
        c == '.' || c == '!' || c == '?' || c == '…' ||
            c == '。' || c == '！' || c == '？' || c == '；'

    /** Extract every sentence that is followed by more text.
     *  A terminator at the very end of the buffer is left for
     *  the flush timer (the next delta may continue it, e.g.
     *  "..." or a decimal). Caller holds [lock]. */
    private fun extractCompleteSentencesLocked() {
        while (true) {
            val text = sentenceBuffer.toString()
            var cut = -1
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (isTerminator(c)) {
                    // Decimal point inside a number is not a
                    // sentence end ("3.5").
                    val decimal = c == '.' && i > 0 && i + 1 < text.length &&
                        text[i - 1].isDigit() && text[i + 1].isDigit()
                    if (!decimal) {
                        // Consume a run of terminators ("?!", "...").
                        var j = i
                        while (j + 1 < text.length && isTerminator(text[j + 1])) j++
                        if (j + 1 < text.length) {
                            cut = j + 1
                            break
                        }
                        i = j
                    }
                }
                i++
            }
            if (cut < 0) {
                // No complete sentence; force-cut an overlong
                // buffer at a clause boundary so one endless
                // sentence cannot grow without bound.
                if (text.length > MAX_MERGE_CHARS + 60) {
                    val clauseCut = findClauseCut(text, MAX_MERGE_CHARS)
                    if (clauseCut > 0) {
                        val sentence = text.substring(0, clauseCut).trim()
                        val rest = text.substring(clauseCut).trimStart()
                        sentenceBuffer.setLength(0)
                        sentenceBuffer.append(rest)
                        if (sentence.isNotEmpty()) enqueueLocked(sentence)
                        continue
                    }
                }
                return
            }
            val sentence = text.substring(0, cut).trim()
            val rest = text.substring(cut).trimStart()
            sentenceBuffer.setLength(0)
            sentenceBuffer.append(rest)
            if (sentence.isNotEmpty()) enqueueLocked(sentence)
        }
    }

    private fun findClauseCut(text: String, maxChars: Int): Int {
        var best = -1
        val limit = minOf(maxChars, text.length)
        for (i in 0 until limit) {
            val c = text[i]
            if (c == ',' || c == ';' || c == ':' || c == '，' || c == '、' || c == ' ') {
                best = i + 1
            }
        }
        return if (best >= 80) best else -1
    }

    /** Caller holds [lock]. */
    private fun enqueueLocked(text: String) {
        if (UtteranceFilter.isMeaningless(text)) {
            Log.i(TAG, "FIX59 sentence dropped (noise only): '$text'")
            return
        }
        val (slot, voiceId) = voiceResolver()
        val id = nextSentenceId++
        if (voiceId.isEmpty()) {
            Log.w(TAG, "FIX59 sentence #$id dropped: no Mimvox voice assigned for slot $slot — '$text'")
            setError("Chưa gán giọng Mimvox cho ${slotLabel(slot)} — mở nút Giọng để gán")
            return
        }
        val item = SentenceItem(
            id = id,
            text = text,
            slot = slot,
            voiceId = voiceId,
            enqueuedAtMs = SystemClock.elapsedRealtime()
        )
        pending.addLast(item)
        queuedCount.incrementAndGet()
        Log.i(
            TAG,
            "FIX60 sentence #$id queued slot=$slot voice=$voiceId chars=${text.length} " +
                "waiting=${pending.size} queuedTotal=${queuedCount.get()} " +
                "maxLag=${maxLagMinutes}min — '${text.take(120)}'"
        )
        applyDropPolicyLocked()
    }

    private fun slotLabel(slot: String): String = when (slot) {
        "FEMALE_1" -> "Nữ 1"
        "FEMALE_2" -> "Nữ 2"
        "MALE" -> "Nam"
        else -> "giọng cố định"
    }

    // ------------------------------------------------------------------
    // Lag estimation + drop policy
    // ------------------------------------------------------------------

    /** Rough synthesis time for [chars] of text. Measured on
     *  the user's PC: a ~5 s sentence (~60 chars) takes
     *  65-99 s on CPU. 45 s fixed + 0.75 s/char tracks that
     *  (60 chars -> 90 s, 300 chars -> 270 s). Only used for
     *  the lag display and the drop cap, never for correctness. */
    private fun estimateSeconds(chars: Int): Double = 45.0 + chars * 0.75

    /** Estimated seconds until the newest waiting sentence
     *  would finish synthesizing. Caller holds [lock]. */
    private fun estimatedLagSecondsLocked(): Double {
        var total = 0.0
        if (inFlightBatch.isNotEmpty()) {
            val elapsed = (SystemClock.elapsedRealtime() - inFlightStartedAtMs) / 1000.0
            total += (inFlightEstSeconds - elapsed).coerceAtLeast(0.0)
        }
        // Waiting sentences will be merged in same-voice runs
        // of up to MAX_MERGE_CHARS, so estimate per merged batch.
        var batchChars = 0
        var batchVoice: String? = null
        var batchSlot: String? = null
        for (item in pending) {
            if (batchVoice != null &&
                (item.voiceId != batchVoice || item.slot != batchSlot ||
                    batchChars + item.text.length > MAX_MERGE_CHARS)
            ) {
                total += estimateSeconds(batchChars)
                batchChars = 0
            }
            batchVoice = item.voiceId
            batchSlot = item.slot
            batchChars += item.text.length + 1
        }
        if (batchChars > 0) total += estimateSeconds(batchChars)
        return total
    }

    /** Drop oldest waiting sentences while the estimated lag
     *  exceeds the cap. Caller holds [lock]. */
    private fun applyDropPolicyLocked() {
        val capSeconds = maxLagMinutes * 60.0
        while (pending.size > 1 && estimatedLagSecondsLocked() > capSeconds) {
            val dropped = pending.removeFirst()
            droppedCount.incrementAndGet()
            Log.w(
                TAG,
                "FIX60 sentence #${dropped.id} DROPPED (lag cap ${capSeconds.toInt()}s, " +
                    "est lag ${"%.0f".format(estimatedLagSecondsLocked())}s, " +
                    "waited ${(SystemClock.elapsedRealtime() - dropped.enqueuedAtMs) / 1000}s, " +
                    "droppedTotal=${droppedCount.get()}) " +
                    "slot=${dropped.slot} voice=${dropped.voiceId} — '${dropped.text.take(120)}'"
            )
        }
    }

    /** FIX60: apply a new lag cap live (picker / Settings).
     *  Lowering it immediately drops oldest waiting sentences
     *  back under the cap; raising it simply lets the queue
     *  hold more from now on. */
    fun updateMaxLagMinutes(minutes: Int, reason: String) {
        val sanitized = minutes.coerceIn(4, 20)
        val previous = maxLagMinutes
        maxLagMinutes = sanitized
        synchronized(lock) { applyDropPolicyLocked() }
        Log.i(
            TAG,
            "FIX60 max lag $previous -> $sanitized min ($reason), " +
                "waiting=${synchronized(lock) { pending.size }}"
        )
        publishStatus(force = true)
    }

    // ------------------------------------------------------------------
    // Status
    // ------------------------------------------------------------------

    private fun setError(text: String) {
        lastErrorText = text
        lastErrorAtMs = SystemClock.elapsedRealtime()
        publishStatus(force = true)
    }

    private fun publishStatus(force: Boolean = false) {
        if (!running.get()) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastStatusAtMs.get() < 2000L) return
        lastStatusAtMs.set(now)
        val waiting: Int
        val lagSeconds: Double
        val inFlight: Boolean
        synchronized(lock) {
            waiting = pending.size
            lagSeconds = estimatedLagSecondsLocked()
            inFlight = inFlightBatch.isNotEmpty()
        }
        val queueText = when {
            waiting == 0 && !inFlight -> "Giọng Mimvox: đang chờ câu dịch"
            else -> {
                val lagMin = lagSeconds / 60.0
                val lagText = if (lagMin < 1.0) "trễ ~${lagSeconds.toInt()} giây"
                else "trễ ~${"%.1f".format(lagMin)} phút"
                "Giọng Mimvox: chờ $waiting câu, $lagText (trần $maxLagMinutes phút)"
            }
        }
        val errorFresh = lastErrorText.isNotEmpty() && now - lastErrorAtMs < 120_000L
        onStatus(if (errorFresh) "$lastErrorText • $queueText" else queueText)
    }

    // ------------------------------------------------------------------
    // Loops
    // ------------------------------------------------------------------

    private suspend fun flushLoop(gen: Int) {
        while (running.get() && generation.get() == gen) {
            delay(300L)
            var flushed = false
            synchronized(lock) {
                val text = sentenceBuffer.toString().trim()
                if (text.isNotEmpty() && lastDeltaAtMs > 0L) {
                    val silenceMs = SystemClock.elapsedRealtime() - lastDeltaAtMs
                    val terminated = isTerminator(text.last())
                    if ((terminated && silenceMs >= TERMINATED_FLUSH_MS) ||
                        (!terminated && silenceMs >= PHRASE_FLUSH_MS)
                    ) {
                        sentenceBuffer.setLength(0)
                        Log.i(
                            TAG,
                            "FIX59 sentence flush (silence ${silenceMs}ms, terminated=$terminated): '$text'"
                        )
                        enqueueLocked(text)
                        flushed = true
                    }
                }
            }
            if (flushed) publishStatus(force = true) else publishStatus()
        }
    }

    private suspend fun workerLoop(gen: Int) {
        while (running.get() && generation.get() == gen) {
            val batch = synchronized(lock) {
                applyDropPolicyLocked()
                takeBatchLocked()
            }
            if (batch.isEmpty()) {
                delay(250L)
                continue
            }
            try {
                processBatch(gen, batch)
            } catch (e: Exception) {
                Log.e(TAG, "FIX59 worker error on batch ${batch.map { it.id }}", e)
            } finally {
                synchronized(lock) {
                    if (inFlightBatch === batch) inFlightBatch = emptyList()
                }
                publishStatus(force = true)
            }
        }
    }

    /** Take the head batch: merge consecutive waiting sentences
     *  with the same slot+voice up to MAX_MERGE_CHARS (only
     *  when at least 2 are waiting — a lone sentence goes
     *  immediately, merging must never add latency). Caller
     *  holds [lock]. */
    private fun takeBatchLocked(): List<SentenceItem> {
        if (pending.isEmpty()) return emptyList()
        val batch = mutableListOf<SentenceItem>()
        var chars = 0
        while (pending.isNotEmpty()) {
            val head = pending.first()
            if (batch.isNotEmpty()) {
                val first = batch.first()
                if (head.slot != first.slot || head.voiceId != first.voiceId) break
                if (chars + 1 + head.text.length > MAX_MERGE_CHARS) break
            }
            batch.add(pending.removeFirst())
            chars += head.text.length + 1
            if (pending.isEmpty()) break
            // Only merge when more sentences were already waiting
            // behind the head; takeBatchLocked is only called
            // with the queue as it stands, so batch.size >= 1
            // here means the merge candidates were waiting.
        }
        inFlightBatch = batch
        inFlightStartedAtMs = SystemClock.elapsedRealtime()
        inFlightEstSeconds = estimateSeconds(batch.sumOf { it.text.length })
        Log.i(
            TAG,
            "FIX60 batch picked sentences=${batch.map { it.id }} " +
                "slot=${batch.first().slot} voice=${batch.first().voiceId} " +
                "chars=${batch.sumOf { it.text.length }} mergeMax=$MAX_MERGE_CHARS " +
                "maxLag=${maxLagMinutes}min waitingAfter=${pending.size} " +
                "(est ${"%.0f".format(inFlightEstSeconds)}s)"
        )
        return batch
    }

    private suspend fun processBatch(gen: Int, batch: List<SentenceItem>) {
        val text = batch.joinToString(" ") { it.text }
        val voiceId = batch.first().voiceId
        val slot = batch.first().slot
        val hubUrl = hubUrlProvider()
        val ids = batch.map { it.id }
        publishStatus(force = true)

        // Submit with bounded retries: a PC that is off or a
        // Mimvox API that is off must be reported, not silently
        // swallow sentences, but one batch must not block the
        // queue forever either.
        var submit: MimvoxClient.SubmitResult? = null
        for (attempt in 1..SUBMIT_ATTEMPTS) {
            if (!running.get() || generation.get() != gen) return
            val result = MimvoxClient.submitTts(hubUrl, text, voiceId)
            Log.i(
                TAG,
                "FIX60 submit sentences=$ids slot=$slot voice=$voiceId chars=${text.length} maxLag=${maxLagMinutes}min " +
                    "attempt=$attempt status=${result.status} job=${result.jobId} " +
                    "queuePos=${result.queuePosition} estWait=${result.estimatedWaitS}s " +
                    "errorCode=${result.errorCode} error='${result.error}'"
            )
            if (result.status == MimvoxClient.Status.READY) {
                submit = result
                break
            }
            when (result.status) {
                MimvoxClient.Status.API_OFF -> setError(
                    "Mimvox chưa bật API nội bộ trên máy tính — giọng Mimvox đang chờ, bấm Giọng để chuyển về Gemini"
                )
                MimvoxClient.Status.HUB_UNREACHABLE -> setError(
                    "Không nối được tới máy tính/hub ($hubUrl) — giọng Mimvox đang chờ, bấm Giọng để chuyển về Gemini"
                )
                MimvoxClient.Status.BAD_URL -> setError(result.error)
                else -> setError("Hub báo lỗi khi gửi câu: ${result.error}")
            }
            if (result.errorCode == "BAD_REQUEST" || result.status == MimvoxClient.Status.BAD_URL) {
                Log.w(TAG, "FIX59 batch $ids dropped (not retryable): ${result.errorCode} ${result.error}")
                return
            }
            if (attempt < SUBMIT_ATTEMPTS) delay(SUBMIT_RETRY_DELAY_MS)
        }
        val jobId = submit?.jobId ?: run {
            Log.w(TAG, "FIX59 batch $ids dropped after $SUBMIT_ATTEMPTS submit attempts")
            onHardFailure("submit-failed")
            return
        }

        // Poll until done/error/timeout. A merged 300-char batch
        // can take several minutes, so the timeout scales with
        // the estimate and never goes below 10 minutes.
        val estSeconds = estimateSeconds(text.length)
        val timeoutMs = (maxOf(600.0, estSeconds * 3) * 1000).toLong()
            .coerceAtMost(20 * 60 * 1000L)
        val pollStartedAt = SystemClock.elapsedRealtime()
        var networkErrors = 0
        var audioUrl = ""
        var durationS = -1.0
        while (running.get() && generation.get() == gen) {
            delay(POLL_INTERVAL_MS)
            if (SystemClock.elapsedRealtime() - pollStartedAt > timeoutMs) {
                Log.w(TAG, "FIX59 job $jobId timed out after ${timeoutMs / 1000}s — batch $ids dropped")
                setError("Mimvox đọc quá lâu (quá ${timeoutMs / 60000} phút) — đã bỏ qua câu này")
                return
            }
            val poll = MimvoxClient.pollJob(hubUrl, jobId)
            when (poll.status) {
                MimvoxClient.Status.READY -> {
                    networkErrors = 0
                    when (poll.jobStatus) {
                        "done" -> {
                            audioUrl = poll.audioUrl
                            durationS = poll.durationS
                            Log.i(
                                TAG,
                                "FIX59 job $jobId DONE sentences=$ids duration=${durationS}s " +
                                    "audio=$audioUrl sha=${poll.audioSha256.take(12)} " +
                                    "synthTook=${(SystemClock.elapsedRealtime() - pollStartedAt) / 1000}s"
                            )
                            break
                        }
                        "error" -> {
                            Log.w(TAG, "FIX59 job $jobId ERROR ${poll.errorCode}: ${poll.error} — batch $ids dropped")
                            setError("Mimvox lỗi khi đọc câu (${poll.error.ifEmpty { poll.errorCode }}) — đã bỏ qua, hàng đợi đi tiếp")
                            return
                        }
                        else -> {
                            // queued / running: keep polling. The
                            // status line already shows the lag.
                        }
                    }
                }
                MimvoxClient.Status.API_OFF -> {
                    Log.w(TAG, "FIX59 job $jobId: Mimvox API off mid-job — batch $ids dropped")
                    setError("Mimvox tắt API giữa chừng — bấm Giọng để chuyển về Gemini")
                    onHardFailure("api-off")
                    return
                }
                MimvoxClient.Status.HUB_UNREACHABLE -> {
                    networkErrors++
                    Log.w(TAG, "FIX59 job $jobId poll unreachable ($networkErrors/$MAX_POLL_NETWORK_ERRORS): ${poll.error}")
                    if (networkErrors >= MAX_POLL_NETWORK_ERRORS) {
                        setError("Mất kết nối tới máy tính/hub ($hubUrl) — bấm Giọng để chuyển về Gemini")
                        onHardFailure("hub-unreachable")
                        return
                    }
                }
                else -> {
                    if (poll.errorCode == "JOB_NOT_FOUND") {
                        Log.w(TAG, "FIX59 job $jobId not found on hub — batch $ids dropped")
                        setError("Hub không còn giữ job đọc này — đã bỏ qua câu, hàng đợi đi tiếp")
                        return
                    }
                    networkErrors++
                    Log.w(TAG, "FIX59 job $jobId poll error ($networkErrors/$MAX_POLL_NETWORK_ERRORS): ${poll.errorCode} ${poll.error}")
                    if (networkErrors >= MAX_POLL_NETWORK_ERRORS) {
                        setError("Hub báo lỗi liên tục khi chờ Mimvox đọc — bấm Giọng để chuyển về Gemini")
                        onHardFailure("poll-error")
                        return
                    }
                }
            }
        }
        if (!running.get() || generation.get() != gen) return
        if (audioUrl.isEmpty()) {
            Log.w(TAG, "FIX59 job $jobId done but no audio_url — batch $ids dropped")
            setError("Mimvox đọc xong nhưng hub không trả file tiếng — đã bỏ qua câu này")
            return
        }

        var audioBytes = MimvoxClient.downloadAudio(hubUrl, audioUrl)
        if (audioBytes == null) {
            delay(3000L)
            if (!running.get() || generation.get() != gen) return
            audioBytes = MimvoxClient.downloadAudio(hubUrl, audioUrl)
        }
        if (audioBytes == null) {
            Log.w(TAG, "FIX59 job $jobId audio download failed twice — batch $ids dropped")
            setError("Không tải được file tiếng Mimvox từ hub — đã bỏ qua câu này")
            return
        }

        val pcm = MimvoxAudioDecoder.decodeToPcm24kMono(context, audioBytes)
        if (pcm == null) {
            Log.w(TAG, "FIX59 job $jobId decode failed — batch $ids dropped")
            setError("Không giải mã được file tiếng Mimvox — đã bỏ qua câu này")
            return
        }

        playPaced(gen, batch, pcm, durationS)
    }

    /**
     * Feed decoded PCM to AudioPlayerManager in order, paced so
     * its bounded channel never overflows. Because the chunks go
     * through playAudioData, isDubSounding() (pending bytes +
     * frames written vs playback head + 250 ms hangover) covers
     * the whole Mimvox utterance — the MIC echo gate stays
     * closed while Mimvox speaks, exactly as for Gemini.
     */
    private suspend fun playPaced(
        gen: Int,
        batch: List<SentenceItem>,
        pcm: ByteArray,
        durationS: Double
    ) {
        val ids = batch.map { it.id }
        val player = playerProvider()
        if (player == null) {
            Log.w(TAG, "FIX59 playback skipped for $ids: no audio player (subtitle-only mode?)")
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        Log.i(
            TAG,
            "FIX60 playing sentences=$ids pcmBytes=${pcm.size} " +
                "audioSeconds=${"%.1f".format(pcm.size / 48000.0)} hubDuration=${durationS}s " +
                "sentenceLagSeconds=${batch.map { (startedAt - it.enqueuedAtMs) / 1000 }} " +
                "maxLag=${maxLagMinutes}min"
        )
        var offset = 0
        while (offset < pcm.size) {
            if (!running.get() || generation.get() != gen) {
                Log.i(TAG, "FIX59 playback aborted for $ids at $offset/${pcm.size} bytes (mode switch/stop)")
                return
            }
            while (player.getPendingAudioMs() > PLAY_MAX_PENDING_MS) {
                if (!running.get() || generation.get() != gen) return
                delay(150L)
            }
            val end = minOf(offset + PLAY_CHUNK_BYTES, pcm.size)
            player.playAudioData(pcm.copyOfRange(offset, end))
            offset = end
        }
        playedCount.addAndGet(ids.size)
        Log.i(
            TAG,
            "FIX60 playback queued sentences=$ids in ${SystemClock.elapsedRealtime() - startedAt}ms " +
                "(queued total=${queuedCount.get()} played total=${playedCount.get()} " +
                "dropped total=${droppedCount.get()} maxLag=${maxLagMinutes}min)"
        )
        // A successful read clears the error banner.
        if (lastErrorText.isNotEmpty()) {
            lastErrorText = ""
            publishStatus(force = true)
        }
    }
}
