package com.dublive.live.core.audio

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
 * FIX63: the sample fed here is now the measured segment lag
 * (phrase onset -> dubbed voice start, LagTracker), not the
 * source sentence duration. The old whole-sentence sampler fed
 * sentence duration + 1.5 s overhead and the burst sampler fed
 * time since sentence start, so a 6 s sentence produced a ~7.5 s
 * sample even though the voice arrived ~1.1 s after the last
 * phrase onset (user's phone browser log 09/12: sample median
 * 5.7 s, applied delay median 8.2 s, onset->voice median 1.1 s).
 * Sentence duration was counted twice: once in the sample and
 * again because the voice itself speaks the whole sentence
 * while the delayed picture replays it. Margin drops 2 s -> 1 s
 * and the floor 3 s -> 1.5 s so the target tracks the real
 * segment lag (~2-3 s typical); samples are capped at 8 s so a
 * single slow turn cannot drag the picture far behind, and the
 * seed is capped at 3 s (cold-start latency is not steady
 * state). Step cap + deadband from FIX62 unchanged.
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
 *
 * FIX64: deadband 500 -> 250 ms. FIX63 emulator verification
 * (12.5 min, MIC fallback): onset->voice median 1.57 s but
 * applied delay median 3.13 s — the 500 ms deadband plus EMA
 * lag left the picture ~0.5 s further behind than the
 * segment-lag + 1 s margin target. 250 ms still suppresses
 * per-phrase jitter (steps remain capped at 750 ms) while
 * tracking the target closer. The seed step is capped too
 * (see AudioDubbingForegroundService).
 */
class LatencyEma(
    private val marginMs: Long = 1000L,
    private val minDelayMs: Long = 1500L,
    private val maxDelayMs: Long = 20000L
) {
    private var emaMs: Long? = null

    /** Seed the estimate (the first translation's latency). */
    fun seed(latencyMs: Long) {
        emaMs = latencyMs.coerceIn(0L, MAX_SEED_MS)
    }

    /**
     * Feed one per-turn latency sample (first translated audio of a turn
     * minus the utterance's start). Returns the delay the app should use
     * now, or null when the change from [currentDelayMs] is below the
     * deadband (so the picture does not jitter on every turn).
     */
    fun sample(latencyMs: Long, currentDelayMs: Long, deadbandMs: Long = 250L): Int? {
        val sample = latencyMs.coerceIn(0L, MAX_SAMPLE_MS)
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
        // FIX63: one slow turn must not drag the picture far
        // behind; steady segment lag is ~1-2 s, p90 ~2-6 s.
        const val MAX_SAMPLE_MS = 8000L
        // FIX63: cold-start first latency is not steady state.
        const val MAX_SEED_MS = 3000L
    }
}
