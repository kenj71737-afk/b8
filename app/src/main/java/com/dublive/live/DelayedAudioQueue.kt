package com.dublive.live

/**
 * v1.0.9 — port of ALDA FIX37's DelayedAudioQueue
 * (core/audio/DelayedAudioQueue.kt), with one addition for the dubbed
 * voice hold: a block can carry its own fixed due time.
 *
 * Two modes:
 *  - LIVE DELAY ([add] + [pollDue] with a delay): a block is due once
 *    (now − arrival) >= the current delay. The delay is read live on
 *    every poll, so a delay change takes effect on queued blocks
 *    immediately. Used by [DelayedBackgroundPlayer] for the original
 *    audio: when D moves, the already-captured audio follows at once.
 *  - FIXED HOLD ([add] with holdMs): the block is due at
 *    arrival + holdMs, whatever the delay is when it is polled. Used
 *    by [VoicePlayer] for the dubbed voice: each burst's hold is
 *    computed ONCE at its burst start (hold = D − latency of that
 *    burst), and every chunk of that burst waits exactly that long —
 *    a later burst's different hold must not retime chunks that are
 *    already queued.
 *
 * In both modes a block overdue by more than [staleMs] is dropped
 * instead of played, so the queue catches up after a delay decrease
 * instead of trailing behind forever. Bounded: the oldest blocks are
 * dropped past [maxBlocks] (26 s at 10 ms/block).
 *
 * v1.0.31 — optional jitter buffer ([jitterBufferMs] > 0, dub
 * voice only): a due head block is only released once at least
 * [jitterBufferMs] of audio is buffered behind it (or it is
 * [JITTER_WAIT_CAP_MS] past due), so a burst arriving over a
 * jittery 4G link re-times instead of playing a gap when the
 * next chunk is late. The stale check still runs first, so a
 * block waiting for followers is dropped rather than played
 * very late. [bytesPerMs] is the byte rate of the stream
 * (24 kHz mono 16-bit = 48 bytes/ms).
 *
 * Pure Kotlin, no Android dependencies, unit-testable. All methods are
 * synchronized (feed runs on the capture/socket thread, the playback
 * loop on another thread).
 */
class DelayedAudioQueue(
    private val maxBlocks: Int = 2600,
    private val staleMs: Long = 500L,
    private val jitterBufferMs: Long = 0L,
    private val bytesPerMs: Int = 48
) {
    companion object {
        /** v1.0.31 — a jitter-waiting block is released at most
         * this far past due (the last chunk of a burst has no
         * followers, so it must not wait forever). */
        const val JITTER_WAIT_CAP_MS = 120L
    }
    private data class Block(
        val arrivalMs: Long,
        /** Fixed due time (fixed-hold mode), or null (live-delay mode). */
        val dueMs: Long?,
        val data: ByteArray
    )

    private val queue = ArrayDeque<Block>()

    /** v1.0.21 (21d) — blocks dropped: overdue (>staleMs) at poll
     * time, or evicted when the queue exceeds [maxBlocks]. The
     * VoicePlayer exposes this as [droppedChunks] for the
     * diagnostics HUD. */
    private var droppedBlocksCount = 0
    val droppedBlocks: Int
        @Synchronized get() = droppedBlocksCount

    /** Live-delay mode: due once (now − arrival) >= delayMs at poll time. */
    @Synchronized
    fun add(arrivalMs: Long, data: ByteArray) {
        queue.addLast(Block(arrivalMs, null, data))
        while (queue.size > maxBlocks) {
            queue.removeFirst()
            droppedBlocksCount++
        }
    }

    /** Fixed-hold mode: due at arrivalMs + holdMs, whatever the live
     * delay is when the block is polled. */
    @Synchronized
    fun add(arrivalMs: Long, data: ByteArray, holdMs: Long) {
        queue.addLast(Block(arrivalMs, arrivalMs + holdMs.coerceAtLeast(0L), data))
        while (queue.size > maxBlocks) {
            queue.removeFirst()
            droppedBlocksCount++
        }
    }

    /**
     * Drops blocks overdue by more than [staleMs], then returns the
     * oldest due block, or null when nothing is due yet. For a
     * live-delay block the due time is arrival + [delayMs]; for a
     * fixed-hold block it is the due time stored at [add] time.
     */
    @Synchronized
    fun pollDue(nowMs: Long, delayMs: Long): ByteArray? =
        pollDueInfo(nowMs, delayMs)?.first

    /**
     * v1.0.19 — like [pollDue] but also returns the block's due
     * time (ms). The VoicePlayer needs it to measure the loop
     * lateness (take − due, which drives the time-stretch) and
     * the mid-burst pipeline sample (render − due).
     */
    @Synchronized
    fun pollDueInfo(nowMs: Long, delayMs: Long): Pair<ByteArray, Long>? {
        while (true) {
            val head = queue.firstOrNull() ?: return null
            val dueAt = head.dueMs ?: (head.arrivalMs + delayMs)
            val overdue = nowMs - dueAt
            if (overdue > staleMs) {
                queue.removeFirst()
                droppedBlocksCount++
                continue
            }
            if (overdue < 0) return null
            // v1.0.31 — jitter buffer (dub voice only): hold the
            // due head block until at least jitterBufferMs of
            // audio is buffered behind it, so a burst that
            // arrives over a jittery link re-times instead of
            // leaving a gap when the next chunk is late. The
            // cap releases the last chunk of a burst (no
            // followers) at most 120 ms past due.
            if (jitterBufferMs > 0L && overdue < JITTER_WAIT_CAP_MS) {
                var bufferedBehindMs = 0L
                for (i in 1 until queue.size) {
                    bufferedBehindMs += queue[i].data.size / bytesPerMs
                    if (bufferedBehindMs >= jitterBufferMs) break
                }
                if (bufferedBehindMs < jitterBufferMs) return null
            }
            queue.removeFirst()
            return head.data to dueAt
        }
    }

    @Synchronized
    fun size(): Int = queue.size

    @Synchronized
    fun clear() {
        queue.clear()
        // v1.0.21 — the drop count is per session (clear runs on
        // stop); a fresh session starts at 0.
        droppedBlocksCount = 0
    }
}
