package com.alad.app.core.audio

/**
 * FIX32: running estimate of the translation latency, used to keep the
 * automatic media delay matched to the real lag between the picture and
 * the dubbed voice. Mirrors the web dubbing script's DubSyncTracker
 * (EMA with 30% weight per sample + a 2 s safety margin, clamped to the
 * 3–20 s delay range).
 *
 * Before FIX32 the auto delay was measured exactly once — the very first
 * translated audio of the session — and then frozen; worse, that first
 * latency was clamped at 8 s, so the delay showed exactly 10 s (8 + 2)
 * on every video whenever the first translation took 8 s or more.
 *
 * Pure Kotlin, no Android dependencies, unit-testable.
 *
 * FIX62: rate-limit the applied delay change. The picture delay is
 * a canvas frame buffer (the shown frame is picked at
 * now - delay) and the original audio is a WebAudio DelayNode, so
 * every applied delay change makes the picture jump to a different
 * frame instantly and the DelayNode read offset jump with it.
 * With 30% EMA weight, whole-sentence samples (sentence duration
 * + overhead) swung the target by seconds between samples on the
 * user's phone (38 drops > 0.8 s in one browser session, e.g.
 * 16.1 -> 12.3 -> 11.2 -> 8.7 s in ~6 s) — each one a visible
 * picture jump. The dub voice itself is never held by the delay
 * (only the one-time initial hold), so the stutter is picture /
 * original-audio jumping plus the voice landing off-sync after
 * each jump, not voice being paused. Capping each applied change
 * at 750 ms keeps convergence (samples arrive per phrase) while
 * bounding every jump; the 500 ms deadband is unchanged.
 */
class LatencyEma(
    private val marginMs: Long = 2000L,
    private val minDelayMs: Long = 3000L,
    private val maxDelayMs: Long = 20000L
) {
    private var emaMs: Long? = null

    /** Seed the estimate (the first translation's latency). */
    fun seed(latencyMs: Long) {
        emaMs = latencyMs.coerceIn(0L, maxDelayMs - marginMs)
    }

    /**
     * Feed one per-turn latency sample (first translated audio of a turn
     * minus the utterance's start). Returns the delay the app should use
     * now, or null when the change from [currentDelayMs] is below the
     * deadband (so the picture does not jitter on every turn).
     */
    fun sample(latencyMs: Long, currentDelayMs: Long, deadbandMs: Long = 500L): Int? {
        val sample = latencyMs.coerceIn(0L, maxDelayMs - marginMs)
        emaMs = if (emaMs == null) sample else (emaMs!! * 7 + sample * 3) / 10
        val target = (emaMs!! + marginMs).coerceIn(minDelayMs, maxDelayMs)
        // FIX62: bound each applied step (see class doc).
        val newDelay = target.coerceIn(
            currentDelayMs - MAX_STEP_MS, currentDelayMs + MAX_STEP_MS
        ).coerceIn(minDelayMs, maxDelayMs)
        return if (kotlin.math.abs(newDelay - currentDelayMs) >= deadbandMs) {
            newDelay.toInt()
        } else {
            null
        }
    }

    fun ema(): Long? = emaMs

    companion object {
        // FIX62: largest applied delay change per sample.
        const val MAX_STEP_MS = 750L
    }
}
