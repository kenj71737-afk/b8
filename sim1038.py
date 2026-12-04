#!/usr/bin/env python3
"""sim1038.py — v1.0.24 DEVICE REPRODUCTION: reproduce the two
28/11 device photos (15:33 capture-fallback, 15:42 tap) with the
ABCD ship tracker (sim1031.NewTracker31ABCD: cap 1.35 + B/C3/D/TB).

DEVICE EVIDENCE (verbatim from the photos):
  P1 15:33 capture (site blocks audio -> USAGE_VOICE_COMMUNICATION
    + LoudnessEnhancer): D 4.9 s, last sample 3.2 s, 73 samples/60 s,
    pairs 6/60 s, hold 0.8 s, drop 24 slices/0 samples, valve 6000 ms,
    lech hinh +2187 ms, play ~305 ms (TB 174 ms, wait 365 ms),
    r=1.21x, frame --, burst 41 ok 8 no-mk 29 cons 4 fb 1, markers 12,
    stall 0, SPEED 1.35x (real 0.78x CHENH!), lech max/p90 2187 (n=8),
    slice-play max 11260/p90 9115 (n=158), end-burst max 10293/p90
    7353 (n=42), D pinned 0%, first-60s pairs 6, first sync 43 s,
    tx ok 25/no-mk 41/cons 0/agree 5 asr 507 ms, choose-D 6,
    sb 2 tries/0 accepted, VAD turns 11/60 s, speech 51560 ms/60 s,
    gate rejects 178 frames/60 s, dropped voice chunks 4. 0 Live errors.
  P2 15:42 tap (site does NOT block audio -> USAGE_MEDIA): D 4.5 s,
    last sample 6.7 s (4 s ago), 31 samples/60 s, pairs 3/60 s,
    hold 1.2 s, drop 24 slices/0 samples, valve 6000 ms,
    lech hinh +1001 ms, play ~404 ms (TB 404 ms, wait 500 ms),
    r=1.41x (OVER the 1.40 hard cap), frame +4121 ms, burst 52
    ok 29 no-mk 15 cons 8 fb 1, split 4, markers 12, stall 1,
    SPEED 1.35x (real 1.02x CHENH!), lech max 4806/p90 2630 (n=29),
    slice-play max 17133/p90 5287 (n=60), end-burst max 17133/p90
    6528 (n=29), D pinned 0%, first-60s pairs 3, first sync 9 s,
    tx ok 13/no-mk 40/cons 32/agree 5 asr 482 ms, choose-D 22,
    sb 3 tries/0 accepted, VAD turns 2/60 s (~25 s turns),
    speech 49340 ms/60 s, gate rejects 27 frames/60 s,
    dropped voice chunks 6. 0 Live errors.
    USER 15:49 (tap site): "moi gan khop voi moi" — lips NEARLY
    match. Calibrates to lech hinh +1001 ms, NOT to end-burst p90
    6528 ms.

QUESTIONS:
  Q1. At the MEASURED (r, real speed) pairs — (1.21, 0.78) and
      (1.41, 1.02) — does the sim reproduce end-burst p90 ~7.3 s /
      ~6.5 s and slice-play p90 ~9.1 s / ~5.3 s?
  Q2. Is the HUD's "that x" a real render rate or a duty-diluted
      slope? (Kotlin-style trailing-2 s playhead slope series,
      carried forward like the HUD.)
  Q3. Does the v1.0.24 clamp (divide dub offsets by
      clamp(measured, 1.0, 2.0)) inflate the HUD's end-burst /
      slice-play AND the Fix-D valve input? The sim tracker
      divides by max(1.0, TARGET) — the device divides by
      clamp(MEASURED). NewTracker38 replicates the DEVICE divisor.
  Q4. Route dependence: the player code is route-independent
      (same buffer formula, same write loop, same sampler; only
      AudioAttributes usage + LoudnessEnhancer differ, and the
      app sets NO audio mode). The speed gap (0.78 vs 1.02) is
      confounded with content (11 vs 2 turns/60 s, r 1.21 vs
      1.41) — the sim tests matched worlds per photo.

KEY CODE FACTS (read, not guessed):
  - VoicePlayer.samplePlayheadForSpeed: trailing 2 s window of
    (wall, framePosition) sampled every loop tick; slope =
    (dFrames/dWall)/24000. It samples DURING IDLE TOO (called at
    the top of every loop iteration, before the due check), so a
    window mixing render + idle returns stretch x duty — NOT
    the stretch speed. It returns null ONLY when the whole 2 s
    window is idle (dFrames == 0). Comment "khi track dung yen
    thi dFrames = 0 -> null" is TRUE only for a fully-idle window.
  - DubDelayTracker.onBurstPlayed: playSpeed =
    clamp(lastMeasuredSpeed ?: target, 1.0, 2.0). With measured
    0.78 -> 1.0; with measured 1.02 -> 1.02. The clamp was built
    for stretch >= 1.0 and never considered sub-1.0 render.
  - Fix D (_fxd_completed_end) on device uses fxdLastPlaySpeed =
    the same clamped value. The sim (sim1031) uses
    max(1.0, target) = 1.35. DIVERGENCE: on the device the Fix-D
    input is inflated by (1/1.0 - 1/1.35) x dubOffset vs the sim
    (~0.26 x off; ~9 s on a 35 s dub burst).
  - stop() resets EVERYTHING (txOk, burst counters, valve,
    droppedSlices, sync/slice/end histories). txOk 25 -> 13
    between the photos PROVES a stop/start happened (new
    session). Valve 6000 ms + 24 slices identical in both
    sessions is then a coincidence of similar sessions (both
    ~12 valve firings x 500 ms; droppedSlices counts valve-
    dropped chunks 1:1, so 24 slices ~= 12 firings x 2 chunks).
  - No MODE_IN_COMMUNICATION / setMode anywhere in the app.

Usage: python3 sim1038.py [probe|main] (default main)
Output: sim1038_run.txt
"""
import bisect
import random
import sys
import time

sys.path.insert(0, '.')
import sim1026 as s26
import sim1025 as s25
import sim1022 as s22
import sim1021 as s21
import sim1020 as s20
import sim1019 as s19
import sim1029 as s29
import sim1031 as s31

LONG_MS = s22.LONG_MS
SEED = 20261128


# ----------------------------------------------------------------
# Device-regime worlds (parameterised copy of build_world22).
# ----------------------------------------------------------------
def build_world_dev(seed=SEED, ulen_lo=4000, ulen_hi=6000,
                    short_p=0.85, pause_short=(500, 900),
                    pause_long=(1500, 2500), music_p=0.5,
                    tonal_p=0.95, soft_frac=0.8,
                    total_ms=LONG_MS):
    rng = random.Random(seed)
    frames = []
    line_start, line_ulen = {}, {}
    t = 0
    line_id = 0

    def add_frames(t0, dur_ms, fn, lid):
        tt = t0
        rem = dur_ms
        while rem > 0:
            step = min(20, rem)
            rms, gate = fn()
            frames.append((tt, rms, lid, gate))
            tt += step
            rem -= step

    def speech_fn(ulen):
        segs = []
        rem = ulen
        while rem > 0:
            seg = min(rng.randint(100, 300), rem)
            rms = (rng.uniform(300, 550)
                   if rng.random() < soft_frac
                   else rng.uniform(1200, 2500))
            segs.append((seg, rms))
            rem -= seg
        idx = [0]
        pos = [0]

        def fn():
            seg, rms = segs[idx[0]]
            pos[0] += 20
            if pos[0] >= seg and idx[0] + 1 < len(segs):
                idx[0] += 1
                pos[0] = 0
            gate = rng.random() < s20.GATE_SPEECH_P
            return rms * s20.LEVEL_SCALE * rng.uniform(0.9, 1.1), gate
        return fn

    def music_fn():
        tonal = rng.random() < tonal_p
        if tonal:
            level = rng.uniform(*s21.MUSIC_TONAL_LEVEL)
            gp = s21.MUSIC_TONAL_GATE
        else:
            level = rng.uniform(*s21.MUSIC_ATONAL_LEVEL)
            gp = s21.MUSIC_ATONAL_GATE

        def fn():
            gate = rng.random() < gp
            return level * s20.LEVEL_SCALE * rng.uniform(0.95, 1.05), gate
        return fn

    while t < total_ms:
        ulen = rng.randint(ulen_lo, ulen_hi)
        if rng.random() < short_p:
            pause = rng.randint(*pause_short)
        else:
            pause = rng.randint(*pause_long)
        ulen = min(ulen, total_ms - t)
        if ulen <= 0:
            break
        line_start[line_id] = t
        line_ulen[line_id] = ulen
        add_frames(t, ulen, speech_fn(ulen), line_id)
        if pause > 0:
            if rng.random() < music_p:
                add_frames(t + ulen, pause, music_fn(), -1)
            else:
                add_frames(t + ulen, pause, lambda: (30.0, False), -1)
        line_id += 1
        t = t + ulen + pause
    frames.sort(key=lambda x: x[0])
    return frames, line_start, line_ulen


def _build_world_dev(**w):
    frames, ls, lu = build_world_dev(**w)
    vad, sent, vs = s21.run_vad21(frames, start_need=4, start_tol=2,
                                  total_ms=LONG_MS)
    txin, txsrc = s21.build_tx21(frames, sent, ls, lu)
    return (frames, ls, lu, vad, sent, vs, txin, txsrc)


def world_stats_dev(tag, world):
    (frames, ls, lu, vad, sent, vs, txin, txsrc) = world
    speech_ms = sum(lu.values())
    turns = vs.get('turns', 0)
    print("WORLD-DEV %-8s: %d lines, %d VAD turns (%.1f/60s),"
          " speech %.1f s/60s, turns60(last) %s fed60(last) %s"
          % (tag, len(ls), turns, turns / 10.0, speech_ms / 10000.0,
             vs.get('turns60'), vs.get('fed60')))
    return turns / 10.0, speech_ms / 10000.0


# ----------------------------------------------------------------
# Applied-speed player + Kotlin-style playhead-slope measurement.
# ----------------------------------------------------------------
APPLIED38 = [1.35]    # applied render speed (audio-ms per wall-ms)
MIN_BUF38 = [16384]   # minBuf for the TrackSim buffer cap
DIVISOR38 = ['meas']  # 'meas' = Kotlin v1.0.24 (clamp measured),
                      # 'target' = sim1031 (max(1.0, target))
R_START = []  # render interval starts (wall ms), non-decreasing
R_END = []    # render interval ends (wall ms)
R_SPD = []    # applied speed during the interval
R_PRE = []    # audio-ms rendered before interval i
TS38 = [None]


def _playhead_at(t):
    """Audio-ms rendered by wall time t (Kotlin getTimestamp
    framePosition equivalent)."""
    if not R_START:
        return 0.0
    k = bisect.bisect_right(R_START, t) - 1
    if k < 0:
        return 0.0
    base = R_PRE[k]
    cur = R_SPD[k] * max(0.0, min(t, R_END[k]) - R_START[k])
    return base + cur


def slope_at(t):
    """Kotlin samplePlayheadForSpeed at wall t: trailing-2 s
    playhead slope, None when the window rendered nothing
    (Kotlin sets measuredSpeedValue = null then)."""
    a = _playhead_at(t - 2000)
    b = _playhead_at(t)
    d = b - a
    if d <= 0:
        return None
    return d / 2000.0


def hud_series(step_ms=1000):
    """Kotlin HUD 'that x': slope sampled every 1 s (the service
    ticker), carried forward across idle windows (the tracker
    keeps lastMeasuredSpeed until a new non-null sample)."""
    vals = []
    idle = 0
    last = None
    t = 1000
    while t <= LONG_MS:
        s = slope_at(t)
        if s is None:
            idle += 1
        else:
            last = s
        if last is not None:
            vals.append(last)
        t += step_ms
    return vals, idle


class TrackSim19Applied(s19.TrackSim19):
    """TrackSim19 with a FORCED applied speed (the Sonic reality),
    independent of the tracker's target. Records every rendered
    chunk's interval for the playhead-slope measurement."""

    def __init__(self, min_buf_bytes):
        super().__init__(MIN_BUF38[0])
        TS38[0] = self

    def feed(self, due, size_ms, is_burst_first):
        self.speed = APPLIED38[0]
        render, obs, backlog = super().feed(due, size_ms,
                                            is_burst_first)
        if render is not None:
            R_START.append(render)
            R_END.append(render + size_ms / self.speed)
            R_SPD.append(self.speed)
            R_PRE.append((R_PRE[-1] if R_PRE else 0.0) + size_ms)
        return render, obs, backlog


class NewTracker38(s31.NewTracker31ABCD):
    """ABCD ship tracker, but the dub-offset divisor replicates
    the DEVICE (Kotlin v1.0.24): clamp(MEASURED playhead slope,
    1.0, 2.0) instead of the sim's max(1.0, target). DIVISOR38
    'target' restores the sim1031 behaviour for the control."""

    def __init__(self, *a, **kw):
        super().__init__(*a, **kw)
        self._meas_now = None
        self._meas_samples = []

    def _divisor(self):
        if DIVISOR38[0] == 'target':
            return max(1.0, self.target_speed)
        m = self._meas_now
        sp = m if m is not None else self.target_speed
        return min(2.0, max(1.0, sp))

    def _compute_vb_end_lag(self, seq, play_wall):
        # Copy of s22.NewTracker22._compute_vb_end_lag with the
        # DEVICE divisor (see module docstring Q3).
        self._vb_play_seq = seq
        entries = [e for e in self.pairing_log if e[2] == seq]
        if not entries:
            self._vb_end_lag = 0
            self._vb_end_lag_kot = 0
            return
        rec = self.burst_records.get(seq)
        if rec is None:
            self._vb_end_lag = 0
            self._vb_end_lag_kot = 0
            return
        start_cum = rec['start_cum']
        last = max(entries, key=lambda e: e[0])
        dub_cum, src_wall = last[0], last[1]
        off = dub_cum - start_cum
        if off < 0:
            off = 0
            self._vb_end_lag_clamps += 1
        speed = self._divisor()
        self._vb_end_lag_kot = (play_wall + off - src_wall) \
            - self.delay
        self._vb_end_lag = (play_wall + off / speed - src_wall) \
            - self.delay

    def on_burst_played(self, seq, play_wall, pipeline,
                        backlog=0):
        # Measured speed at play time (trailing-2 s slope), like
        # the VoicePlayer's samplePlayheadForSpeed + the 1 s
        # service ticker that pushes it into the tracker.
        self._meas_now = slope_at(play_wall)
        super().on_burst_played(seq, play_wall, pipeline, backlog)
        if self._meas_now is not None:
            self._meas_samples.append(self._meas_now)
        # Fix-D stores its own speed: the DEVICE stores the
        # clamped measured speed here, not the target.
        if seq in self._fxd_play:
            pw, _sp, d = self._fxd_play[seq]
            self._fxd_play[seq] = (pw, self._divisor(), d)


# ----------------------------------------------------------------
# Run + metrics.
# ----------------------------------------------------------------
def _p90a(vals):
    return s21._p90_abs(vals) if vals else None


def _meda(vals):
    return s26._medv(vals) if vals else None


def run38(label, world, ratio, lag0, dub_speed, applied,
          min_buf=16384, divisor='meas', film='A'):
    APPLIED38[0] = applied
    MIN_BUF38[0] = min_buf
    DIVISOR38[0] = divisor
    del R_START[:], R_END[:], R_SPD[:], R_PRE[:]
    TS38[0] = None
    orig_ts = s19.TrackSim19
    s19.TrackSim19 = TrackSim19Applied
    try:
        res, d26 = s26.run26(label, NewTracker38, world, ratio,
                             lag0, film=film, dub_speed=dub_speed,
                             **dict(s29.spec29()))
    finally:
        s19.TrackSim19 = orig_ts
    tr = s26._TRACKER26_LAST[0]
    dub = s26._DUB26.get('dub', [])
    extra = {'burst_play': dict(getattr(tr, 'burst_play_wall', {})),
             'burst_start_cum': dict(getattr(
                 tr, 'burst_start_cum_d', {})),
             'burst_D': dict(getattr(tr, 'burst_D_at_play', {}))}
    kot = s22.kotlin_vs_true(tr, extra, dub, ratio_true=1.0 / ratio)
    # --- KOT slice-play (all-session): the HUD's lat-phat, i.e.
    # playWall + dubOffset (1.0x) - srcWall - D, per pairing entry.
    play = extra['burst_play']
    sc = extra['burst_start_cum']
    bD = extra['burst_D']
    kot_slices = []
    per_burst = {}
    for (render, src_wall, dub_cum, bseq, d_at) in \
            getattr(tr, 'slice_raw', []):
        if bseq not in play or bseq not in sc:
            continue
        ks = (play[bseq] + (dub_cum - sc[bseq]) - src_wall) \
            - bD.get(bseq, d_at)
        kot_slices.append(ks)
        per_burst.setdefault(bseq, []).append(
            (dub_cum - sc[bseq], ks))
    # --- TRUE end + KOT end per burst, with dub length (tests
    # hypothesis (a): is the p90 just the long-turn tails?).
    true_by_burst = {}
    for (render, arr, tsw, off, bseq, d_at, spd) in \
            getattr(tr, 'chunk_raw', []):
        if off is None:
            continue
        true_by_burst.setdefault(bseq, []).append(
            (off, (render - tsw) - d_at))
    rows = []
    for bseq, entries in true_by_burst.items():
        last = max(entries, key=lambda e: e[0])
        ldub, te = last
        ke = None
        if bseq in per_burst:
            ke = max(per_burst[bseq], key=lambda e: e[0])[1]
        rows.append((ldub, te, ke))
    buckets = {'<5s': [], '5-15s': [], '>15s': []}
    for (ldub, te, ke) in rows:
        b = '<5s' if ldub < 5000 else ('5-15s' if ldub < 15000
                                      else '>15s')
        buckets[b].append((te, ke))
    buck_str = ' | '.join(
        "%s n=%d trueMed %s kotMed %s" % (
            b, len(v),
            ('%.0f' % _meda([x[0] for x in v])) if v else '-',
            ('%.0f' % _meda([x[1] for x in v if x[1] is not None]))
            if [x for x in v if x[1] is not None] else '-')
        for b, v in buckets.items())
    # --- burst-start sync (all-session) = the device's lech hinh.
    sync_all = list(getattr(tr, 'sync_errs', []))
    sync_t60 = [e for (e, t) in zip(getattr(tr, 'sync_errs', []),
                                    getattr(tr, 'sync_times', []))
                if t > 60000]
    first_sync = (min(getattr(tr, 'sync_times', []) or [None])
                  if getattr(tr, 'sync_times', None) else None)
    pwins = s22.per_window_stats(tr, LONG_MS)
    pairs_w = [w['pairs'] for w in pwins]
    tp_first60 = len([x for x in getattr(tr, 'turn_pair_times', [])
                      if x <= 60000])
    ts = TS38[0]
    hud_vals, hud_idle = hud_series()
    hud_at_300 = None
    last = None
    t = 1000
    while t <= 300000:
        s = slope_at(t)
        if s is not None:
            last = s
        t += 1000
    hud_at_300 = last
    m = {
        'label': label,
        'true_end_p90': _p90a(kot['true_end']),
        'true_end_p90_t60': d26.get('end_p90_t60'),
        'kot_end_p90': _p90a(kot['kot_full']),
        'kot_end_med': _meda(kot['kot_full']),
        'true_slc_p90': _p90a(kot['true_all']),
        'kot_slc_p90': _p90a(kot_slices),
        'kot_slc_med': _meda(kot_slices),
        'sync_max': _p90a(sync_all) and max(
            abs(v) for v in sync_all) if sync_all else None,
        'sync_p90': _p90a(sync_all),
        'sync_med': _meda([abs(v) for v in sync_all]),
        'sync_p90_t60': _p90a(sync_t60),
        'first_sync_s': (first_sync / 1000.0
                         if first_sync is not None else None),
        'pairs_mean': sum(pairs_w) / len(pairs_w) if pairs_w else 0,
        'pairs_min': min(pairs_w) if pairs_w else 0,
        'pairs_first60': tp_first60,
        'burst_ok': getattr(tr, 'burst_ok', None),
        'burst_recv': getattr(tr, 'burst_recv', None),
        'valve_fires': getattr(tr, 'tail_valve_fires', 0),
        'valve_ms': getattr(tr, 'tail_valve_drop_ms', 0),
        'stale_ms': getattr(tr, 'dropped_audio_ms', 0),
        'stale_chunks': (ts.dropped_chunks if ts else None),
        'drop_steady': res.get('drop_steady'),
        'd_end_err': res.get('d_end_err'),
        'd_pin': res.get('d_pinned_steady'),
        'hud_med': _meda(hud_vals),
        'hud_p90': _p90a(hud_vals),
        'hud_300': hud_at_300,
        'hud_idle_frac': hud_idle / 600.0,
        'meas_n': len(getattr(tr, '_meas_samples', [])),
        'buckets': buck_str,
        'n_bursts': len(rows),
    }
    print("SUM38 %-16s TRUEend p90 %6.0f (t60 %6.0f) KOTend p90"
          " %6.0f med %6.0f | TRUEslc p90 %6.0f KOTslc p90 %6.0f"
          " med %6.0f | sync max %6.0f p90 %6.0f med %6.0f"
          " (t60 p90 %6.0f) firstSync %5.1fs | pairs mean %.1f"
          " min %d first60 %d | valve %d/%d ms stale %d ms/%s chk"
          " drop %.1f%% | D-endErr %s Dpin %s | HUDmed %.2f p90"
          " %.2f @300s %s idle %.0f%%"
          % (label, m['true_end_p90'] or -1,
             m['true_end_p90_t60'] or -1, m['kot_end_p90'] or -1,
             m['kot_end_med'] or -1, m['true_slc_p90'] or -1,
             m['kot_slc_p90'] or -1, m['kot_slc_med'] or -1,
             m['sync_max'] or -1, m['sync_p90'] or -1,
             m['sync_med'] or -1, m['sync_p90_t60'] or -1,
             m['first_sync_s'] if m['first_sync_s'] is not None
             else -1, m['pairs_mean'], m['pairs_min'],
             m['pairs_first60'], m['valve_fires'], m['valve_ms'],
             m['stale_ms'], m['stale_chunks'],
             m['drop_steady'] if m['drop_steady'] is not None
             else -1, m['d_end_err'], m['d_pin'],
             m['hud_med'] if m['hud_med'] is not None else -1,
             m['hud_p90'] if m['hud_p90'] is not None else -1,
             ('%.2f' % m['hud_300']) if m['hud_300'] is not None
             else '-',
             100.0 * m['hud_idle_frac']))
    print("      end-vs-length: %s" % m['buckets'])
    print()
    return m


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else 'main'
    t0 = time.time()
    s26.s20.GATE_SPEECH_P = 0.70
    s26.s20.check_clock_fix()
    print("sim1038 DEVICE REPRODUCTION: ABCD tracker, (r, applied"
          " speed) = device-measured pairs. Bars are REPRODUCTION"
          " against the photos, not the sim gate.")
    print()
    # --- probe worlds ---
    wP1 = _build_world_dev(seed=SEED, ulen_lo=3000, ulen_hi=5000,
                           short_p=0.85, pause_short=(900, 1400),
                           pause_long=(2000, 3000), music_p=0.25)
    wP2 = _build_world_dev(seed=SEED, ulen_lo=2000, ulen_hi=3000,
                           short_p=0.95, pause_short=(100, 300),
                           pause_long=(5000, 9000), music_p=0.5)
    t1, s1 = world_stats_dev("P1-photo1", wP1)
    t2, s2 = world_stats_dev("P2-photo2", wP2)
    print("TARGETS: P1 11.0 turns/60s, 51.6 s speech/60s;"
          " P2 2.0 turns/60s, 49.3 s speech/60s.")
    print()
    if mode == 'probe':
        print("TOTAL runtime %.1f s" % (time.time() - t0))
        return
    print("PHOTO TARGETS: P1 KOTend p90 7353 KOTslc p90 9115"
          " syncMax 2187 pairs 6/60s firstSync 43s burst 8/41"
          " valve 6000ms staleChk 4 HUD 0.78 | P2 KOTend p90 6528"
          " KOTslc p90 5287 syncMax 4806 p90 2630 pairs 3/60s"
          " firstSync 9s burst 29/52 valve 6000ms staleChk 6"
          " HUD 1.02 (user: moi gan khop).")
    print()
    # --- P1: r=1.21, lag0 4600 ---
    run38("P1-CTRL-meas", wP1, 1.21, 4600, 1.5, 1.35,
          divisor='meas', film='A')
    run38("P1-CTRL-tgt", wP1, 1.21, 4600, 1.5, 1.35,
          divisor='target', film='A')
    run38("P1-A078", wP1, 1.21, 4600, 1.5, 0.78,
          divisor='meas', film='A')
    run38("P1-A078-B32", wP1, 1.21, 4600, 1.5, 0.78,
          min_buf=32768, divisor='meas', film='A')
    run38("P1-G121", wP1, 1.21, 4600, 1.21, 1.35,
          divisor='meas', film='A')
    run38("P1-A100", wP1, 1.21, 4600, 1.5, 1.0,
          divisor='meas', film='A')
    # --- P2: r=1.41, lag0 4600 ---
    run38("P2-CTRL-meas", wP2, 1.41, 4600, 1.5, 1.35,
          divisor='meas', film='B')
    run38("P2-A102", wP2, 1.41, 4600, 1.5, 1.02,
          divisor='meas', film='B')
    run38("P2-A102-B32", wP2, 1.41, 4600, 1.5, 1.02,
          min_buf=32768, divisor='meas', film='B')
    run38("P2-G141", wP2, 1.41, 4600, 1.41, 1.35,
          divisor='meas', film='B')
    print("TOTAL runtime %.1f s" % (time.time() - t0))


if __name__ == '__main__':
    main()
