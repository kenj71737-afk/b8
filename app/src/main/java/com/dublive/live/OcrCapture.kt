package com.dublive.live

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.Executor

/**
 * v1.0.39 — "Chế độ đọc chữ từ hình (OCR)": reads burned-in subtitles
 * (Hồng Quả — the subtitle text is pixels in the picture, there is no
 * subtitle track) straight from the screen and calls [onText] with each
 * NEW subtitle line, so the service can translate + speak it like a
 * subtitle cue (same path as v1.0.38).
 *
 * How it works (mirrors the reference "Subtitle Translate" app, but
 * written from scratch for DubLive — no code copied from it):
 *  1. The MediaProjection token (granted by the user at session start)
 *     feeds a VirtualDisplay + ImageReader, so the frame feed comes
 *     from the SCREEN — the WebView canvas is never read, so CORS
 *     cannot block it (the v1.0.38 subtitle reader's blind spot).
 *  2. Every ~800 ms the latest frame is cropped to the subtitle band
 *     (bottom of the WebView, see [webRectF]) and run through ML Kit
 *     Text Recognition, Chinese script, BUNDLED model
 *     (com.google.mlkit:text-recognition-chinese — the model ships
 *     inside the APK, so OCR runs on-device and offline with NO
 *     Google Play services model download; a China-ROM phone without
 *     Play services still works).
 *  3. Only genuinely NEW text is reported: identical text is dropped
 *     (a subtitle line stays on screen for seconds), and text with
 *     no CJK character at all is dropped (that is the app's own
 *     Vietnamese subtitle overlay / UI text caught in the crop, not
 *     a Chinese subtitle — translating it would echo the dub back
 *     into itself).
 *
 * v1.0.43 — the band is measured against the <video> ELEMENT's
 * rect (reported by TapJs findTopVideo via MainActivity, fractions
 * of the screen), NOT the WebView: the burned-in subtitle lives
 * INSIDE the video frame, so a band computed against the whole
 * WebView lands on the player's UI bar ("本剧选集") and on the app's
 * own Vietnamese overlay whenever the video does not fill the
 * WebView. The band is also narrower now (70%..85% of the video
 * height) and ADAPTIVE: the first polls search a wider band
 * (60%..88%), and once a Chinese line is seen CHANGING (dialogue)
 * the crop locks onto that line's vertical slot (± margin) for
 * later polls; if the slot goes quiet the search re-opens. Two
 * more filters run per LINE (not per block): a line with no CJK
 * character is dropped (the app's own Vietnamese overlay /
 * Latin UI text, even when it shares a block with real Chinese),
 * and a line that stays byte-identical for >= 8 consecutive polls
 * (~6.4 s) is static UI, not dialogue, and is dropped.
 *
 * v1.0.44 — MANUAL REGION (the user draws the rectangle):
 * the automatic band + adaptive lock still guess, and on real
 * videos the guess is sometimes wrong (too wide, locked onto the
 * wrong line). "Chọn vùng phụ đề" on the main screen shows a
 * draggable/resizable frame over the video; when the user taps
 * "Xong" the frame is saved as screen fractions
 * ([manualRectF]) and OCR crops EXACTLY that rectangle — the
 * band and the lock are bypassed entirely, a video-rect update
 * never moves it, and it survives app restarts (Prefs). The
 * per-line filters (Latin, static, dedup) still run INSIDE the
 * hand-picked region, in case the frame is drawn a little wide.
 * Clearing the region (Settings) or toggling it off returns to
 * the automatic band + lock.
 *
 * v1.0.42 — ROOT CAUSE of every OCR failure so far: the bitmaps were
 * recycled before ML Kit read them. `TextRecognizer.process()` is
 * ASYNC (MobileVisionBase queues the detection on ML Kit's executor
 * and returns a Task immediately), and `InputImage.fromBitmap()`
 * holds the bitmap BY REFERENCE (no copy) — but `pollOnce()` recycled
 * both bitmaps in its `finally` microseconds after `process()`
 * returned, so the VisionKit pipeline always read a recycled bitmap
 * and every single detection failed with "Failed to run text
 * recognizer". The bitmaps now live until the Task completes (they
 * are recycled exactly once, in the completion callback). The crop
 * is also computed against the TRUE image size, not the padded
 * bitmap width (see [cropSubtitleBand]).
 *
 * Runs on its own HandlerThread ("DubLive-OCR"): the bitmap copy,
 * crop and the ML Kit Task callbacks all stay off the main thread.
 * The caller (DubbingService) owns the lifecycle: [start] once,
 * [close] once (idempotent). All public methods are safe from any
 * thread.
 */
class OcrCapture(
    private val projection: MediaProjection,
    private val densityDpi: Int,
    private val screenW: Int,
    private val screenH: Int,
    /** v1.0.43 — the OCR frame as fractions of the screen (left,
     * top, right, bottom, each 0..1), or null to use the full
     * screen. At session start this is the WebView rect (what
     * MainActivity measured); TapJs then reports the <video>
     * element's rect and [updateRect] replaces it — the burned-in
     * subtitle lives INSIDE the video, so the band must be measured
     * against the video, not the whole WebView. Volatile: the
     * service thread writes it (video-rect intent), the OCR thread
     * reads it in [cropSubtitleBand]. */
    @Volatile
    private var webRectF: FloatArray?,
    /** v1.0.44 — the HAND-PICKED subtitle region (screen fractions,
     * left/top/right/bottom, 0..1), or null to use the automatic
     * band + adaptive lock. The user drew this rectangle around
     * the exact subtitle line ("Chọn vùng phụ đề"), so it IS the
     * crop — no band fractions are applied inside it, the
     * adaptive lock never overrides it, and a video-rect update
     * never moves it. Volatile: the service thread writes it
     * (manual-rect intent), the OCR thread reads it in
     * [cropSubtitleBand]. */
    @Volatile
    var manualRectF: FloatArray? = null,
    private val onText: (String) -> Unit,
    private val onError: (String) -> Unit,
    /** v1.0.41 — the VirtualDisplay is up but no frame has arrived
     * for a while: report once (status-only, the poll keeps
     * running — frames may still come). onFirstFrame fires when
     * the first frame finally arrives, so the caller can clear
     * the stall. Both default to no-op: the capture works
     * without them, only the diagnosis is poorer. */
    private val onStalled: (String) -> Unit = {},
    private val onFirstFrame: () -> Unit = {},
    /** v1.0.46 — per-poll OCR report (raw lines ML Kit returned,
     * lines actually emitted after the filters). The service uses
     * it for the on-screen diagnosis: "reads nothing" (0,0) vs
     * "reads but filters everything" (N,0) vs "reads + emits".
     * Without it the service only hears about emitted lines, so
     * an empty crop / a filter eating every line looks identical
     * to "OCR is off". Fires on the OCR thread; the caller hops
     * to main. Default no-op: the capture works without it. */
    private val onPollResult: (rawLines: Int, emittedLines: Int) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "DubLive-OCR"
        /** Poll the latest frame this often. A subtitle line lasts
         * 2–5 s, so ~1.25 Hz catches every line with at most ~0.8 s
         * of OCR lag, while keeping the on-device recognizer cheap. */
        private const val POLL_MS = 800L
        /** Capture width cap: the VirtualDisplay renders the screen
         * at this width (height scaled). 960 px keeps subtitle text
         * (~30 px tall on a 1080p screen) legible for ML Kit while
         * the frame stays small enough to copy + OCR cheaply. */
        private const val CAPTURE_W = 960
        /** v1.0.47 — OCR image prep: the subtitle is ~30 px tall
         * in the 960-px capture (less when the video shrinks in
         * fullscreen), below what ML Kit reliably reads — v1.0.46
         * proved the pipeline sound (0 lines, not a filter or a
         * translate failure). Upscale 2x (bilinear) so glyphs are
         * ~60 px, contrast 1.4 to lift pale text off dark video,
         * then a 3x3 sharpen. The pixel cap only bites on a huge
         * hand-picked region (>1M px); a subtitle band is far
         * below it, so the band always gets the full 2x. */
        private const val OCR_UPSCALE = 2.0f
        private const val OCR_CONTRAST = 1.4f
        private const val OCR_MAX_UPSCALED_PX = 2_000_000
        /** v1.0.43 — subtitle band inside the VIDEO rect (fractions
         * of its height). The burned-in subtitle of a vertical short
         * drama sits at ~70%..85% of the video; the player's UI bar
         * ("本剧选集", episode picker) lives at ~90%+ and the app's
         * own Vietnamese overlay sits at the very bottom, so the
         * narrow band excludes both. This is the steady-state band
         * (used once the bootstrap search below gives up without a
         * lock); the adaptive lock (§ below) is narrower still.
         * WHY 70..85 and not the old 62..90: the old band was
         * measured against the whole WebView, so on a page where the
         * video does not fill the WebView it reached the UI bar and
         * the overlay — the user's 21:10 screenshot showed exactly
         * that ("OCR: 本剧选集rgn bo phim ngắn tuyển tập"). */
        private const val BAND_TOP_F = 0.70f
        private const val BAND_BOTTOM_F = 0.85f
        /** v1.0.43 — bootstrap/search band (fractions of the video
         * height): wider than the narrow band so the subtitle line
         * is found even when a site puts it a little higher/lower
         * than usual. Used for the first polls of a session (and
         * after an unlock) until the adaptive lock engages; the
         * bottom is capped at 0.88 so the ~90%+ UI bar stays out. */
        private const val SEARCH_TOP_F = 0.60f
        private const val SEARCH_BOTTOM_F = 0.88f
        /** v1.0.43 — a line that stays byte-identical across this
         * many consecutive polls (~6.4 s at 800 ms) is static UI,
         * not dialogue: a spoken subtitle line lasts ~2-4 s, UI
         * text stands still for tens of seconds. The line is
         * dropped from emission (it was already spoken once, on
         * first sight). The counter resets the moment the line
         * disappears, so a subtitle that legitimately repeats in
         * a later scene is NOT blocked — it is treated as new. */
        private const val STATIC_POLLS = 8
        /** v1.0.43 — polls spent in the SEARCH phase before falling
         * back to the narrow band when no subtitle line has been
         * found to lock onto. */
        private const val LOCK_BOOTSTRAP_POLLS = 8
        /** v1.0.43 — consecutive polls with zero emitted lines
         * while LOCKED before the lock is released (a real
         * subtitle gap / scene change). */
        private const val UNLOCK_EMPTY_POLLS = 8
        /** v1.0.43 — consecutive silent polls in the NARROW phase
         * before re-opening the SEARCH band (the subtitle slot
         * may have moved while there was nothing to read). */
        private const val NARROW_IDLE_POLLS = 20
        /** v1.0.43 — adaptive lock: margin added above/below the
         * locked line, as a fraction of the line's own height
         * (each side); the locked band is never shorter than
         * LOCK_MIN_BAND_F of the video height and never leaves
         * [LOCK_EDGE_MIN_F, LOCK_EDGE_MAX_F]. */
        private const val LOCK_MARGIN_F = 0.15f
        private const val LOCK_MIN_BAND_F = 0.06f
        private const val LOCK_EDGE_MIN_F = 0.30f
        private const val LOCK_EDGE_MAX_F = 0.95f
        /** v1.0.43 — two lines whose vertical centres are within
         * this far (fractions of the video height) are the same
         * subtitle slot; a text change at the same slot is the
         * signature of dialogue (vs. static UI). */
        private const val LOCK_CENTER_TOL_F = 0.12f
        /** v1.0.43 — a lock candidate must sit in the lower part
         * of the video (its centre at or below this fraction). */
        private const val LOCK_CANDIDATE_MIN_F = 0.40f
        /** v1.0.43 — a line already emitted this recently is not
         * emitted again (the subtitle stays on screen for
         * seconds; the service would otherwise re-translate it).
         * 5 polls x 800 ms = 4 s: a subtitle may legitimately
         * repeat in a later scene, but never identically for 4 s
         * straight without changing. */
        private const val DEDUP_WINDOW_POLLS = 5
        /** Horizontal inset of the band (fractions of its width):
         * avoids edge UI / letterbox borders. */
        private const val BAND_SIDE_F = 0.03f
        /** v1.0.41 — no frame at all for this long after start
         * means the VirtualDisplay is not producing (the token
         * worked, the feed did not): report the stall once
         * instead of waiting silently forever. A frame or two of
         * delay at start is normal (a vsync), so the threshold
         * is far above that. */
        private const val STALL_MS = 10_000L
        /** v1.0.43 — adaptive-lock phases (see [phase]). Only one
         * companion object is allowed per class, so these live
         * here with the other constants. */
        private const val PHASE_SEARCH = 0
        private const val PHASE_NARROW = 1
        private const val PHASE_LOCKED = 2
    }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recognizer: TextRecognizer? = null
    @Volatile private var closed = false
    @Volatile private var ocrInFlight = false
    @Volatile private var lastEmittedText: String? = null
    private var ocrFailedReported = false
    /** v1.0.42 — the bitmaps of the in-flight OCR Task. They MUST stay
     * alive until ML Kit finishes reading them (process() is async),
     * so they are recycled exactly once in the Task's completion
     * callback — never in pollOnce()'s finally. Kept in a field so
     * [close] can still free them if the callback never runs (the
     * OCR thread was quit while a Task was in flight). */
    @Volatile private var pendingBitmaps: Array<Bitmap>? = null
    /** v1.0.42 — consecutive recognizer failures. A single failure no
     * longer kills OCR for the session: the poll keeps running and
     * the recognizer is recreated once after 2 consecutive failures
     * (transient first-run model loading). Only after 3 consecutive
     * failures following a recreate is the error reported + polling
     * stopped. */
    private var ocrFailures = 0
    private var ocrRecognizerRecreated = false
    /** v1.0.45 — log the manual crop's pixel rect once per set
     * (see [cropSubtitleBand]): the frame the user sees and the
     * crop OCR uses must be the same rectangle, and the only way
     * to prove it on a phone is a log line with the real numbers.
     * Reset in [setManualRect]; only the OCR thread writes it
     * (setManualRect posts the reset there too — see below). */
    @Volatile private var manualCropLogged = false
    /** v1.0.47 — one-time enhance proof, for the on-screen diag
     * ("Xem lỗi Live" — DubbingService reads it) + log: the crop
     * size before/after the 2x upscale, so a screenshot proves
     * the upscale ran. Written on the OCR thread, read on the
     * main thread (translateDiagPart). Reset with the crop log
     * when the region changes / session starts. */
    @Volatile var enhanceInfoText: String = ""
    @Volatile private var lastEnhanceLogKey: String? = null
    /** v1.0.41 — stall tracking (see STALL_MS / onStalled):
     * framesSeen counts frames that actually arrived; the poll
     * reports once when none has arrived for a while. */
    private var startMs = 0L
    private var framesSeen = 0
    private var stallReported = false

    /** v1.0.43 — per-line subtitle tracking (all touched only on
     * the OCR thread, except [updateRect] which posts the lock
     * reset to it — see below). */
    private data class OcrLine(val text: String, val topF: Float, val bottomF: Float) {
        val centerF: Float get() = (topF + bottomF) / 2f
    }
    private data class CropResult(val bitmap: Bitmap, val bandTopF: Float, val bandBottomF: Float)
    /** Poll counter (one per successful OCR result). */
    private var pollIndex = 0
    /** Adaptive-lock phase machine: SEARCH (wide band, looking for
     * the subtitle slot) -> LOCKED (crop = the locked slot) or
     * NARROW (fixed 70%..85% band when no slot was found). */
    private var phase = PHASE_SEARCH
    private var phasePolls = 0
    /** Consecutive polls with zero emitted lines (unlock timer). */
    private var emptyPolls = 0
    /** Consecutive silent polls while NARROW (re-search timer). */
    private var narrowIdlePolls = 0
    /** Locked subtitle slot (fractions of the video height). */
    private var lockTopF = 0f
    private var lockBottomF = 0f
    /** Candidate CJK lines of the previous poll (for the lock
     * evidence: a text change at the same slot = dialogue). */
    private var prevCandidates: List<OcrLine> = emptyList()
    /** text -> consecutive polls it has been present (static-UI
     * detection). An entry is removed the moment its line is
     * absent from a poll, so a repeated subtitle is never
     * blocked by an earlier sighting. ConcurrentHashMap: close()
     * (service thread) may clear these while a Task completion
     * is still running on the OCR thread — a plain HashMap
     * would throw ConcurrentModificationException. */
    private val lineTracks = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** text -> poll index it was last emitted (dedup window). */
    private val emittedLinePolls = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** v1.0.44 — the user picked / cleared a manual subtitle
     * region mid-session (or the service applies the saved one):
     * replace the manual crop rect and drop the adaptive lock —
     * the hand-picked rect is the source of truth, the lock must
     * never fight it. A null rect returns to the automatic band
     * + lock. The lock reset is posted to the OCR thread so it
     * cannot race the next crop; the rect itself is volatile, so
     * the next crop already uses it. Safe to call any time. */
    fun setManualRect(rect: FloatArray?) {
        if (rect != null && (rect.size != 4 || rect[2] <= rect[0] || rect[3] <= rect[1])) return
        manualRectF = rect
        // v1.0.45 — a new crop deserves a fresh one-time crop log
        // (the pixel rect proves the frame and the crop agree).
        manualCropLogged = false
        // v1.0.47 — same for the enhance proof (new geometry =
        // new crop size, log it once again).
        lastEnhanceLogKey = null
        // v1.0.46 — a re-picked region is a FRESH view: the lock
        // reset below is not enough. A subtitle line already on
        // screen when the user re-picks was tracked in the OLD
        // crop — its static counter (and dedup entry) carry over,
        // so the line is dropped as "static UI" on first sight in
        // the NEW crop and stays dropped until it leaves the screen
        // entirely. That is exactly "framed the line, no
        // translation". The line tracking belongs to the old crop
        // geometry, so it is cleared with the lock.
        val h = handler
        if (h != null) {
            try {
                h.post { resetLockState(); lineTracks.clear(); emittedLinePolls.clear() }
            } catch (_: Exception) {
                resetLockState(); lineTracks.clear(); emittedLinePolls.clear()
            }
        } else {
            resetLockState(); lineTracks.clear(); emittedLinePolls.clear()
        }
        Log.i(TAG, if (rect == null) "ocr manual rect cleared (back to auto)" else "ocr manual rect set: ${rect.joinToString(",")}")
    }

    /** v1.0.51 — one-shot subtitle-region auto-detect ("🔍 Tự tìm phụ đề"):
     * grabs the latest VirtualDisplay frame, runs ML Kit on the FULL
     * frame (no crop), and finds the subtitle band (see
     * findSubtitleBand): lines with CJK characters, preferred in the
     * lower half, anchored on the line with the most CJK characters
     * and grown to adjacent lines. The band is padded and returned
     * as [left, top, right, bottom] fractions of the frame — the same
     * convention as the manual rect, so the caller can save it in
     * Prefs and apply it via setManualRect exactly like a hand-pick.
     * Runs on the OCR thread; the result callback fires on the OCR
     * thread too (the service hops to the main thread). No CJK line
     * at all -> onResult(null, <user-facing reason>) and the old
     * region is left untouched. While detecting, the regular poll is
     * paused (see pollOnce) so the two recognitions do not fight. */
    @Volatile private var detecting = false

    fun detectSubtitleRegion(onResult: (rect: FloatArray?, error: String?) -> Unit) {
        val h = handler
        if (h == null || closed || recognizer == null) {
            onResult(null, "Chưa có phiên OCR — hãy bấm 'Bắt đầu lồng tiếng' trước, rồi bấm '🔍 Tự tìm phụ đề'.")
            return
        }
        try { h.post { detectOnce(onResult) } } catch (_: Exception) {
            onResult(null, "Không chạy được tìm vùng (lỗi nội bộ).")
        }
    }

    private fun detectOnce(onResult: (FloatArray?, String?) -> Unit) {
        if (closed || detecting) {
            onResult(null, "Đang tìm phụ đề — chờ một lát rồi bấm lại.")
            return
        }
        detecting = true
        val reader = imageReader
        if (reader == null) {
            detecting = false
            onResult(null, "Không lấy được khung hình — kiểm tra video có đang phát không.")
            return
        }
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
        if (image == null) {
            detecting = false
            onResult(null, "Không lấy được khung hình — kiểm tra video có đang phát không.")
            return
        }
        val bitmap = try { imageToBitmap(image) } finally {
            try { image.close() } catch (_: Exception) { }
        }
        if (bitmap == null) {
            detecting = false
            onResult(null, "Không lấy được khung hình — kiểm tra video có đang phát không.")
            return
        }
        val rec = recognizer
        if (rec == null) {
            detecting = false
            try { bitmap.recycle() } catch (_: Exception) { }
            onResult(null, "Bộ đọc chữ chưa sẵn sàng.")
            return
        }
        // Reuse the v1.0.47 prep (upscale capped at 2M px + contrast +
        // sharpen). For a full frame the scale lands ~1.0, so the box
        // fractions below still map 1:1 onto the screen.
        val ocrBitmap = enhanceForOcr(bitmap)
        val exec = Executor { cmd -> handler?.post(cmd) }
        try {
            rec.process(InputImage.fromBitmap(ocrBitmap, 0)).addOnCompleteListener(exec) { task ->
                try {
                    if (!task.isSuccessful) {
                        onResult(null, "Đọc chữ lỗi (${causeChain(task.exception)}).")
                        return@addOnCompleteListener
                    }
                    val rect = findSubtitleBand(task.result, ocrBitmap.width, ocrBitmap.height)
                    if (rect == null) {
                        onResult(null, "Không tìm thấy chữ Trung trên màn hình — hãy mở video toàn màn hình lúc phụ đề đang hiện rồi bấm lại.")
                    } else {
                        Log.i(TAG, "ocr auto-detect: band ${rect.joinToString(",")} (frame ${ocrBitmap.width}x${ocrBitmap.height})")
                        onResult(rect, null)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "ocr auto-detect failed", e)
                    onResult(null, "Tìm vùng lỗi (${e.message}).")
                } finally {
                    detecting = false
                    try { ocrBitmap.recycle() } catch (_: Exception) { }
                }
            }
        } catch (e: Exception) {
            detecting = false
            try { ocrBitmap.recycle() } catch (_: Exception) { }
            onResult(null, "Tìm vùng lỗi (${e.message}).")
        }
    }

    /** v1.0.51 — find the subtitle band in a full-frame ML Kit result.
     * Returns the band as [left, top, right, bottom] fractions of the
     * frame, or null when no CJK line exists. */
    private data class DetectLine(val text: String, val left: Float, val top: Float,
                                  val right: Float, val bottom: Float,
                                  /** CJK count, computed by the caller
                                   * (a nested class cannot see the outer
                                   * class's isCjk). */
                                  val cjkCount: Int) {
        val centerY: Float get() = (top + bottom) / 2f
    }

    private fun findSubtitleBand(result: Text?, bmpW: Int, bmpH: Int): FloatArray? {
        val lines = ArrayList<DetectLine>()
        val blocks = result?.textBlocks
        if (!blocks.isNullOrEmpty()) {
            for (block in blocks) for (line in block.lines) {
                val t = (line.text ?: "").replace(Regex("\\s+"), " ").trim()
                if (t.length < 2 || !t.any { it.isLetter() } || !t.any { isCjk(it) }) continue
                val box = line.boundingBox
                val l = ((box?.left ?: 0).toFloat() / bmpW).coerceIn(0f, 1f)
                val r = ((box?.right ?: bmpW).toFloat() / bmpW).coerceIn(0f, 1f)
                val tp = ((box?.top ?: 0).toFloat() / bmpH).coerceIn(0f, 1f)
                val b = ((box?.bottom ?: bmpH).toFloat() / bmpH).coerceIn(0f, 1f)
                if (r <= l || b <= tp) continue
                lines.add(DetectLine(t, l, tp, r, b, t.count { isCjk(it) }))
            }
        }
        if (lines.isEmpty()) return null
        // Subtitle lives low: prefer lines whose centre is in the lower
        // half; fall back to the whole frame if nothing is low.
        val low = lines.filter { it.centerY >= 0.50f }
        val pool = if (low.isNotEmpty()) low else lines
        // Anchor on the line with the most CJK characters (the subtitle
        // sentence beats short UI labels); tie-break by larger area,
        // then by lower position.
        val anchor = pool.maxWithOrNull(compareBy(
            { it.cjkCount },
            { (it.right - it.left) * (it.bottom - it.top) },
            { it.centerY }
        )) ?: return null
        // Grow the band from the anchor: only lines that sit right next
        // to the growing band (gap <= 3% of the height) and in the same
        // slot (centre within 15% of the anchor) — a second subtitle
        // line merges, a far-away UI bar does not. Even if a UI bar
        // does merge, the v1.0.46 static-line filter still drops its
        // never-changing text from the translation stream.
        val band = mutableListOf(anchor)
        var bandTop = anchor.top
        var bandBottom = anchor.bottom
        for (line in pool.sortedBy { it.top }) {
            if (line === anchor) continue
            if (kotlin.math.abs(line.centerY - anchor.centerY) > 0.15f) continue
            if (line.top - bandBottom <= 0.03f && line.bottom - bandTop >= -0.03f) {
                band.add(line)
                bandTop = minOf(bandTop, line.top)
                bandBottom = maxOf(bandBottom, line.bottom)
            }
        }
        // Sanity: a band taller than 25% of the screen has swallowed
        // UI — fall back to the anchor line alone.
        if (bandBottom - bandTop > 0.25f) {
            band.clear(); band.add(anchor)
            bandTop = anchor.top; bandBottom = anchor.bottom
        }
        var l = band.minOf { it.left } - 0.04f
        var r = band.maxOf { it.right } + 0.04f
        var t = bandTop - 0.015f
        var b = bandBottom + 0.015f
        // A single thin line still needs a usable crop height.
        if (b - t < 0.03f) { val mid = (t + b) / 2f; t = mid - 0.015f; b = mid + 0.015f }
        l = l.coerceIn(0f, 1f); r = r.coerceIn(0f, 1f)
        t = t.coerceIn(0f, 1f); b = b.coerceIn(0f, 1f)
        if (r - l < 0.02f || b - t < 0.01f) return null
        return floatArrayOf(l, t, r, b)
    }

    /** v1.0.43 — the <video> element moved / changed size (scroll,
     * fullscreen, episode change): replace the OCR frame and drop
     * the adaptive lock — the locked subtitle slot belongs to the
     * old frame. The lock reset is posted to the OCR thread so it
     * cannot race the next crop; the rect itself is volatile, so
     * the next crop already uses it. Safe to call any time (also
     * before start(): then the reset runs directly). */
    fun updateRect(rect: FloatArray) {
        if (rect.size != 4 || rect[2] <= rect[0] || rect[3] <= rect[1]) return
        webRectF = rect
        val h = handler
        if (h != null) {
            try {
                h.post { resetLockState() }
            } catch (_: Exception) {
                resetLockState()
            }
        } else {
            resetLockState()
        }
        Log.i(TAG, "ocr rect updated (video): ${rect.joinToString(",")}")
    }

    /** Drop the adaptive lock + restart the search (the frame
     * moved, or the slot went quiet). Line tracks / dedup are
     * kept: a rect change does not change which TEXT is a
     * subtitle vs UI. Runs on the OCR thread. */
    private fun resetLockState() {
        phase = PHASE_SEARCH
        phasePolls = 0
        emptyPolls = 0
        narrowIdlePolls = 0
        lockTopF = 0f
        lockBottomF = 0f
        prevCandidates = emptyList()
    }

    /** Reset all per-line / lock state (session start / close). */
    private fun resetOcrState() {
        resetLockState()
        pollIndex = 0
        lineTracks.clear()
        emittedLinePolls.clear()
        lastEmittedText = null
        // v1.0.47 — fresh session = fresh enhance proof.
        lastEnhanceLogKey = null
        enhanceInfoText = ""
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (closed) return
            try {
                pollOnce()
            } catch (e: Exception) {
                Log.w(TAG, "ocr poll failed", e)
            }
            handler?.postDelayed(this, POLL_MS)
        }
    }

    /** Start the frame feed + the poll loop. Safe to call once. */
    fun start() {
        if (closed) return
        startMs = System.currentTimeMillis()
        framesSeen = 0
        stallReported = false
        ocrFailures = 0
        ocrRecognizerRecreated = false
        pendingBitmaps = null
        resetOcrState()
        try {
            thread = HandlerThread("DubLive-OCR").apply { start() }
            handler = Handler(thread!!.looper)
            val capW = minOf(screenW, CAPTURE_W).coerceAtLeast(320)
            val capH = (capW.toDouble() * screenH / screenW).toInt().coerceAtLeast(240)
            imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
            virtualDisplay = projection.createVirtualDisplay(
                "DubLive-OCR", capW, capH, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader!!.surface, null, null
            )
            if (virtualDisplay == null) {
                onError("OCR: không tạo được màn hình ảo để chụp hình")
                return
            }
            // The bundled Chinese recognizer: model ships in the APK.
            recognizer = TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            )
            handler?.postDelayed(pollRunnable, 400L)
            Log.i(TAG, "ocr started: capture ${capW}x$capH, screen ${screenW}x$screenH, rect=${webRectF?.joinToString(",")}")
        } catch (e: Exception) {
            Log.e(TAG, "ocr start failed", e)
            onError("OCR: không khởi động được (${e.message})")
        }
    }

    /** One poll: grab the newest frame, crop the subtitle band, OCR it.
     * v1.0.51 — while an auto-detect is in flight (detecting) the poll is
     * paused so the two recognitions do not fight over the reader. */
    private fun pollOnce() {
        if (closed || ocrInFlight || detecting) return
        val reader = imageReader ?: return
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (image == null) {
            // v1.0.41 — no frame yet: at start this is normal for a
            // vsync or two, but no frame at all for >10 s means the
            // VirtualDisplay is not producing (the token worked, the
            // feed did not). Report once so the status says so;
            // keep polling — frames may still arrive (video was
            // paused, display was off).
            if (!stallReported && framesSeen == 0 &&
                System.currentTimeMillis() - startMs > STALL_MS
            ) {
                stallReported = true
                Log.w(TAG, "ocr stalled: no frame in ${STALL_MS / 1000}s")
                try {
                    onStalled("OCR: đã có quyền nhưng chưa đọc được khung hình nào (sau ${STALL_MS / 1000} s) — kiểm tra video có đang phát không")
                } catch (_: Exception) { }
            }
            return
        }
        if (framesSeen == 0) {
            try { onFirstFrame() } catch (_: Exception) { }
        }
        framesSeen++
        // v1.0.42 — the true frame size (the bitmap from imageToBitmap
        // is wider: it includes the Image row-stride padding, see
        // below). The crop is computed against the TRUE size.
        val imgW = image.width
        val imgH = image.height
        val bitmap = try {
            imageToBitmap(image)
        } finally {
            try { image.close() } catch (_: Exception) { }
        } ?: return
        val cropped = cropSubtitleBand(bitmap, imgW, imgH)
        if (cropped == null) {
            try { bitmap.recycle() } catch (_: Exception) { }
            return
        }
        // v1.0.42 — runOcr takes OWNERSHIP of both bitmaps: they are
        // recycled exactly once in the ML Kit Task's completion
        // callback, NOT here. Recycling them in this method's
        // finally (as v1.0.39-41 did) freed the pixels before ML
        // Kit's async pipeline read them, so every detection failed.
        // v1.0.43 — the band fractions travel with the crop so the
        // ML Kit line boxes can be mapped back to video-height
        // fractions (adaptive lock).
        // v1.0.47 — enhance the crop BEFORE ML Kit reads it: 2x
        // upscale + contrast + sharpen (see enhanceForOcr). The
        // enhanced bitmap replaces the raw crop as the one runOcr
        // owns (lives until the Task completes, v1.0.42 rule);
        // the mapping in extractLines is fraction-based
        // (box / crop height), so the 2x scale does not move it.
        val ocrBitmap = enhanceForOcr(cropped.bitmap)
        runOcr(ocrBitmap, bitmap, cropped.bandTopF, cropped.bandBottomF)
    }

    /** v1.0.47 — prepare the crop for ML Kit: upscale 2x +
     * boost contrast + sharpen, BEFORE the recognizer reads it.
     * WHY: v1.0.46's diagnosis proved the pipeline sound but ML
     * Kit returns 0 lines — the subtitle is ~30 px tall in the
     * 960-px capture (less when the video shrinks in fullscreen),
     * below what the recognizer reliably sees. 2x bilinear
     * upscale makes the glyphs ~60 px; contrast 1.4 lifts pale
     * text off a dark background; a 3x3 sharpen restores the
     * edge crispness the bilinear pass softened. Takes OWNERSHIP
     * of [crop] (recycles it once the upscaled copy exists) and
     * returns the enhanced bitmap; on ANY failure it returns
     * [crop] itself, un-recycled, so the poll still runs on the
     * raw crop instead of dying. The returned bitmap is the one
     * runOcr owns — it lives until the ML Kit Task completes,
     * exactly like the raw crop did (v1.0.42 rule). */
    private fun enhanceForOcr(crop: Bitmap): Bitmap {
        var up: Bitmap? = null
        return try {
            val srcW = crop.width
            val srcH = crop.height
            // 2x, but cap the total pixels: a huge hand-picked
            // region must not blow up memory or the recognizer
            // input (the cap only bites on regions > ~1M px,
            // far above a subtitle band).
            var scale = OCR_UPSCALE
            val upPx = (srcW * scale).toDouble() * (srcH * scale).toDouble()
            if (upPx > OCR_MAX_UPSCALED_PX) {
                scale = kotlin.math.sqrt(OCR_MAX_UPSCALED_PX.toDouble() / (srcW.toDouble() * srcH)).toFloat()
            }
            val dstW = (srcW * scale).toInt().coerceAtLeast(1)
            val dstH = (srcH * scale).toInt().coerceAtLeast(1)
            up = Bitmap.createScaledBitmap(crop, dstW, dstH, true)
            // createScaledBitmap allocates new pixels whenever
            // the size changes, so the source crop is now
            // unreferenced — free it (never when it returned
            // the same object, i.e. scale exactly 1.0).
            if (up !== crop) {
                try { crop.recycle() } catch (_: Exception) { }
            }
            // Contrast pass: draw the upscaled bitmap through a
            // contrast ColorMatrix onto a fresh bitmap.
            val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(contrastMatrix()) }
            canvas.drawBitmap(up, 0f, 0f, paint)
            try { up.recycle() } catch (_: Exception) { }
            up = null
            // Sharpen pass (in place; never throws — see below).
            sharpenInPlace(out)
            // One-time proof (per crop geometry): the exact sizes,
            // so a later screenshot/log shows the upscale ran.
            val key = "${srcW}x${srcH}->${dstW}x${dstH}"
            if (key != lastEnhanceLogKey) {
                lastEnhanceLogKey = key
                val scaleStr = String.format(java.util.Locale.US, "%.1f", scale)
                enhanceInfoText = "${dstW}x${dstH} (gốc ${srcW}x${srcH}, x$scaleStr)"
                Log.i(TAG, "ocr enhance: crop ${srcW}x${srcH} -> ${dstW}x${dstH} (x$scaleStr + contrast $OCR_CONTRAST + sharpen)")
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "ocr enhance failed, using raw crop", e)
            try { up?.let { if (it !== crop) it.recycle() } } catch (_: Exception) { }
            crop
        }
    }

    /** v1.0.47 — contrast lift for the OCR crop (pivot mid-grey):
     * scale 1.4 around 128, so pale subtitle text stands out
     * from a dark video background without blowing out whites. */
    private fun contrastMatrix(): ColorMatrix {
        val s = OCR_CONTRAST
        val t = 128f * (1f - s)
        return ColorMatrix(floatArrayOf(
            s, 0f, 0f, 0f, t,
            0f, s, 0f, 0f, t,
            0f, 0f, s, 0f, t,
            0f, 0f, 0f, 1f, 0f
        ))
    }

    /** v1.0.47 — 3x3 sharpen ([0,-1,0;-1,5,-1;0,-1,0]) in place:
     * restores the edge crispness the bilinear upscale softened,
     * so ML Kit sees hard glyph edges instead of grey mush.
     * No library, no extra bitmap (one IntArray pass over the
     * pixels). Never throws: any failure leaves the bitmap
     * as-is (upscale + contrast already applied). */
    private fun sharpenInPlace(bmp: Bitmap) {
        try {
            val w = bmp.width
            val h = bmp.height
            if (w < 3 || h < 3) return
            val src = IntArray(w * h)
            bmp.getPixels(src, 0, w, 0, 0, w, h)
            val dst = IntArray(w * h)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val i = row + x
                    if (x == 0 || y == 0 || x == w - 1 || y == h - 1) {
                        dst[i] = src[i]
                        continue
                    }
                    val c = src[i]
                    val l = src[i - 1]
                    val r = src[i + 1]
                    val u = src[i - w]
                    val d = src[i + w]
                    var rr = 5 * ((c shr 16) and 0xFF) - ((l shr 16) and 0xFF) - ((r shr 16) and 0xFF) - ((u shr 16) and 0xFF) - ((d shr 16) and 0xFF)
                    var gg = 5 * ((c shr 8) and 0xFF) - ((l shr 8) and 0xFF) - ((r shr 8) and 0xFF) - ((u shr 8) and 0xFF) - ((d shr 8) and 0xFF)
                    var bb = 5 * (c and 0xFF) - (l and 0xFF) - (r and 0xFF) - (u and 0xFF) - (d and 0xFF)
                    if (rr < 0) rr = 0 else if (rr > 255) rr = 255
                    if (gg < 0) gg = 0 else if (gg > 255) gg = 255
                    if (bb < 0) bb = 0 else if (bb > 255) bb = 255
                    dst[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
            }
            bmp.setPixels(dst, 0, w, 0, 0, w, h)
        } catch (e: Exception) {
            Log.w(TAG, "ocr sharpen failed (kept upscale+contrast)", e)
        }
    }

    /** Convert an RGBA_8888 Image to a Bitmap (handles row stride
     * padding the standard way: the bitmap is created at the padded
     * width, so pixel (x, y) still maps to image pixel (x, y)). */
    private fun imageToBitmap(image: android.media.Image): Bitmap? {
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val bmpW = image.width + rowPadding / pixelStride
            val bitmap = Bitmap.createBitmap(bmpW, image.height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            bitmap
        } catch (e: Exception) {
            Log.w(TAG, "imageToBitmap failed", e)
            null
        }
    }

    /** The band (top, bottom) to crop this poll, as fractions of
     * the video height — depends on the adaptive-lock phase:
     * SEARCH = wide bootstrap band, LOCKED = the locked subtitle
     * slot, NARROW = the fixed 70%..85% band. */
    private fun currentBand(): Pair<Float, Float> {
        return when (phase) {
            PHASE_LOCKED -> lockTopF to lockBottomF
            PHASE_SEARCH -> SEARCH_TOP_F to SEARCH_BOTTOM_F
            else -> BAND_TOP_F to BAND_BOTTOM_F
        }
    }

    /** Crop the subtitle band out of a full-screen bitmap.
     * [trueW]/[trueH] are the real frame size: the bitmap from
     * [imageToBitmap] is WIDER than the frame (it keeps the Image
     * row-stride padding columns on the right, so pixel (x, y) still
     * maps to image pixel (x, y) — see [imageToBitmap]). v1.0.42:
     * the band used to be computed against bitmap.width/height, so
     * with any row padding the crop was shifted right / too wide
     * and could include padding garbage. The band is now computed
     * against the true frame size; the crop rectangle always stays
     * inside the true image area. v1.0.43: the band comes from
     * [currentBand] (search / locked / narrow) and the rect is the
     * <video> element's rect when TapJs has reported it (see
     * [updateRect]); the returned [CropResult] also carries the
     * band fractions so ML Kit line boxes can be mapped back to
     * video-height fractions. Returns null when the band is
     * degenerate. */
    private fun cropSubtitleBand(bitmap: Bitmap, trueW: Int, trueH: Int): CropResult? {
        val capW = trueW
        val capH = trueH
        // v1.0.44 — HAND-PICKED region: the user drew this rectangle
        // around the exact subtitle line, so it IS the crop — no
        // band fractions, no adaptive lock, no video-rect math.
        // The rect is screen fractions and the capture is the full
        // screen, so it maps straight onto capture pixels. No side
        // inset: the user already framed the line precisely, and an
        // inset could cut edge characters. The band fractions are
        // still computed (relative to the video rect) so ML Kit
        // line boxes map to video-height fractions the same way
        // as the automatic path (only used for line tracking).
        val m = manualRectF
        if (m != null && m.size == 4 && m[2] > m[0] && m[3] > m[1]) {
            val x = (m[0] * capW).toInt().coerceIn(0, capW - 1)
            val y = (m[1] * capH).toInt().coerceIn(0, capH - 1)
            val w = ((m[2] - m[0]) * capW).toInt().coerceAtLeast(1)
            val h = ((m[3] - m[1]) * capH).toInt().coerceAtLeast(1)
            val cw = minOf(w, capW - x)
            val ch = minOf(h, capH - y)
            if (cw < 20 || ch < 10) return null
            // v1.0.45 — one-time proof log: the crop OCR actually
            // uses, in capture pixels (the frame the user drew is
            // fractions; this is what those fractions become — if
            // the frame and the crop disagree, this line shows it).
            if (!manualCropLogged) {
                manualCropLogged = true
                Log.i(TAG, "ocr manual crop: ${cw}x${ch} @ ($x,$y) of ${capW}x${capH} (fractions ${m.joinToString(",")})")
            }
            val r = webRectF
            val (bandTopF, bandBottomF) =
                if (r != null && r.size == 4 && r[3] > r[1]) {
                    ((m[1] - r[1]) / (r[3] - r[1])).coerceIn(0f, 1f) to
                        ((m[3] - r[1]) / (r[3] - r[1])).coerceIn(0f, 1f)
                } else {
                    m[1] to m[3]
                }
            return try {
                CropResult(Bitmap.createBitmap(bitmap, x, y, cw, ch), bandTopF, bandBottomF)
            } catch (e: Exception) {
                Log.w(TAG, "manual crop failed", e)
                null
            }
        }
        // Video rect in capture pixels (fractions of the screen,
        // scaled by the capture size). Fall back to the full screen
        // (the WebView rect, or the whole screen when nothing was
        // supplied) until TapJs reports the <video> rect.
        val r = webRectF
        val (leftF, topF, rightF, bottomF) = if (r != null && r.size == 4 &&
            r[2] > r[0] && r[3] > r[1]
        ) {
            arrayOf(r[0], r[1], r[2], r[3])
        } else {
            arrayOf(0f, 0f, 1f, 1f)
        }
        val viewL = (leftF * capW).toInt()
        val viewT = (topF * capH).toInt()
        val viewR = (rightF * capW).toInt()
        val viewB = (bottomF * capH).toInt()
        val viewW = (viewR - viewL).coerceAtLeast(1)
        val viewH = (viewB - viewT).coerceAtLeast(1)
        val (bandTopF, bandBottomF) = currentBand()
        val side = (viewW * BAND_SIDE_F).toInt()
        val x = (viewL + side).coerceIn(0, capW - 1)
        val y = (viewT + (viewH * bandTopF).toInt()).coerceIn(0, capH - 1)
        val w = (viewW - side * 2).coerceAtLeast(1)
        val h = (viewH * (bandBottomF - bandTopF)).toInt().coerceAtLeast(1)
        val cw = minOf(w, capW - x)
        val ch = minOf(h, capH - y)
        if (cw < 20 || ch < 10) return null
        return try {
            CropResult(Bitmap.createBitmap(bitmap, x, y, cw, ch), bandTopF, bandBottomF)
        } catch (e: Exception) {
            Log.w(TAG, "crop failed", e)
            null
        }
    }

    /** Run the Chinese recognizer on the cropped subtitle band.
     * Takes OWNERSHIP of [crop] and [bitmap]: they are recycled
     * exactly once, in the Task's completion callback.
     *
     * v1.0.42 — WHY: `TextRecognizer.process()` is ASYNC
     * (MobileVisionBase queues the detection on ML Kit's executor
     * and returns a Task immediately) and `InputImage.fromBitmap()`
     * holds the bitmap BY REFERENCE (no copy). v1.0.39-41 recycled
     * both bitmaps in `pollOnce()`'s `finally` microseconds after
     * `process()` returned — before ML Kit's pipeline ever read the
     * pixels — so EVERY detection failed with "Failed to run text
     * recognizer". The bitmaps now stay alive until the Task
     * completes; the completion callback recycles them in its own
     * `finally`, so they are freed on success, on failure, and
     * even if the result handler throws.
     * v1.0.43 — [bandTopF]/[bandBottomF] travel with the crop so
     * the ML Kit line boxes can be mapped to video-height
     * fractions (adaptive lock). */
    private fun runOcr(crop: Bitmap, bitmap: Bitmap, bandTopF: Float, bandBottomF: Float) {
        val rec = recognizer
        if (rec == null) {
            recyclePair(crop, bitmap)
            return
        }
        ocrInFlight = true
        pendingBitmaps = arrayOf(crop, bitmap)
        val input = InputImage.fromBitmap(crop, 0)
        val exec = Executor { cmd -> handler?.post(cmd) }
        try {
            rec.process(input).addOnCompleteListener(exec) { task ->
            ocrInFlight = false
            try {
                if (task.isSuccessful) {
                    ocrFailures = 0
                    if (!closed) {
                        try {
                            // v1.0.43 — structured lines (with boxes)
                            // instead of one flat string, so each line
                            // can be filtered / tracked / locked on its
                            // own (a Latin overlay line no longer
                            // poisons a block that also holds Chinese).
                            val lines = extractLines(task.result, crop, bandTopF, bandBottomF)
                            if (lines.isEmpty()) handleOcrEmpty() else handleOcrLines(lines)
                        } catch (e: Exception) {
                            Log.w(TAG, "ocr result failed", e)
                        }
                    }
                } else {
                    val e = task.exception
                    ocrFailures++
                    Log.w(TAG, "ocr recognizer failed (attempt $ocrFailures)", e)
                    if (closed) {
                        // Session ended while the Task was in flight:
                        // just free the bitmaps (below), no reporting.
                    } else if (ocrFailures == 2 && !ocrRecognizerRecreated) {
                        // Transient first-run failure (model still
                        // loading): rebuild the recognizer once and
                        // keep polling — do not report yet.
                        ocrRecognizerRecreated = true
                        ocrFailures = 0
                        recreateRecognizer()
                        Log.i(TAG, "ocr recognizer recreated after failures, retrying")
                    } else if (ocrFailures >= 3) {
                        // Still failing after a recreate: this is a
                        // real, repeatable failure — report it (with
                        // the full cause chain, so the status says
                        // WHY, not just "Failed to run") and stop
                        // polling instead of spamming the log.
                        if (!ocrFailedReported) {
                            ocrFailedReported = true
                            onError("OCR: đọc chữ lỗi (${causeChain(e)})")
                            try { handler?.removeCallbacks(pollRunnable) } catch (_: Exception) { }
                        }
                    }
                    // 1st failure (or after a recreate): keep
                    // polling — the next frame retries silently.
                }
            } finally {
                // The bitmaps die here, AFTER ML Kit has read them.
                pendingBitmaps = null
                recyclePair(crop, bitmap)
            }
            }
        } catch (e: Exception) {
            // process() itself threw synchronously (should not
            // happen — it returns a Task): free the bitmaps and
            // let the next poll retry.
            Log.w(TAG, "ocr process call failed", e)
            ocrInFlight = false
            pendingBitmaps = null
            recyclePair(crop, bitmap)
        }
    }

    /** Recycle both bitmaps of one OCR attempt. Safe to call twice
     * (Bitmap.recycle() is idempotent) — the completion callback
     * and [close] may both reach for the same pair. */
    private fun recyclePair(crop: Bitmap, bitmap: Bitmap) {
        try { if (crop !== bitmap) crop.recycle() } catch (_: Exception) { }
        try { bitmap.recycle() } catch (_: Exception) { }
    }

    /** Rebuild the recognizer (called on the OCR thread, with no Task
     * in flight). Used once per session after consecutive failures,
     * in case the first recognizer instance is stuck in a bad state
     * (e.g. its native pipeline failed to initialise). */
    private fun recreateRecognizer() {
        try { recognizer?.close() } catch (_: Exception) { }
        recognizer = null
        try {
            recognizer = TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            )
        } catch (e: Exception) {
            Log.w(TAG, "ocr recognizer recreate failed", e)
            recognizer = null
        }
    }

    /** The exception message plus its cause chain (up to 3 levels),
     * so the status shows the REAL reason: e.g. "Failed to run text
     * recognizer text-recognition-chinese ← VisionKit pipeline
     * returns empty result." instead of only the top line. */
    private fun causeChain(e: Throwable?): String {
        val parts = ArrayList<String>()
        var t = e
        var depth = 0
        while (t != null && depth < 3) {
            val m = t.message
            if (!m.isNullOrBlank() && (parts.isEmpty() || parts.last() != m)) {
                parts.add(m)
            }
            t = t.cause
            depth++
        }
        return if (parts.isEmpty()) (e?.toString() ?: "không rõ lý do") else parts.joinToString(" ← ")
    }

    /** v1.0.43 — pull the ML Kit result apart into lines with
     * their vertical position (fractions of the video height).
     * ML Kit returns blocks in detection order, not reading order,
     * so the lines are sorted top-to-bottom. A line box is in
     * crop-bitmap pixels; it is mapped through the band fractions
     * (the crop covers bandTopF..bandBottomF of the video). A line
     * without a box (or an empty block list) falls back to the
     * whole band. */
    private fun extractLines(
        result: com.google.mlkit.vision.text.Text?,
        crop: Bitmap,
        bandTopF: Float,
        bandBottomF: Float
    ): List<OcrLine> {
        val out = ArrayList<OcrLine>()
        val bandH = (bandBottomF - bandTopF).coerceAtLeast(0.01f)
        val cropH = crop.height.coerceAtLeast(1).toFloat()
        fun mapBox(top: Int?, bottom: Int?): Pair<Float, Float> {
            if (top == null || bottom == null || bottom <= top) {
                return bandTopF to bandBottomF
            }
            val t = bandTopF + (top / cropH) * bandH
            val b = bandTopF + (bottom / cropH) * bandH
            return t.coerceIn(0f, 1f) to b.coerceIn(0f, 1f)
        }
        val blocks = result?.textBlocks
        if (blocks.isNullOrEmpty()) {
            val flat = result?.text
            if (!flat.isNullOrBlank()) {
                flat.split('\n').forEach { raw ->
                    val t = raw.replace(Regex("\\s+"), " ").trim()
                    if (t.isNotEmpty()) out.add(OcrLine(t, bandTopF, bandBottomF))
                }
            }
        } else {
            for (block in blocks) {
                for (line in block.lines) {
                    val t = (line.text ?: "").replace(Regex("\\s+"), " ").trim()
                    if (t.isEmpty()) continue
                    val box = line.boundingBox
                    val (lt, lb) = mapBox(box?.top, box?.bottom)
                    out.add(OcrLine(t, lt, lb))
                }
            }
        }
        out.sortBy { it.topF }
        return out
    }

    /** v1.0.43 — clean + dedup + filter ONE poll's OCR lines and
     * emit the surviving subtitle lines, one [onText] call each
     * (top-to-bottom). Three filters run per LINE (the old code
     * filtered the whole block, so one Latin overlay line poisoned
     * a block that also held real Chinese — the user's 21:10
     * screenshot: "OCR: 本剧选集rgn bo phim ngắn tuyển tập"):
     *  1. Latin filter: a line with no CJK character is the app's
     *     own Vietnamese overlay / Latin UI text — dropped, even
     *     when it shares the crop with Chinese lines.
     *  2. Static-UI filter: a line byte-identical across
     *     STATIC_POLLS consecutive polls is player UI, not
     *     dialogue — dropped (its counter resets the moment it
     *     disappears, so a repeated subtitle is never blocked).
     *  3. Dedup window: a line emitted within the last
     *     DEDUP_WINDOW_POLLS polls is not re-emitted.
     * After filtering, the surviving lines feed the adaptive lock
     * (a text change at the same vertical slot = dialogue) and
     * the phase machine (unlock / narrow fallback). Runs on the
     * OCR thread; never throws (a bug here must not kill the
     * poll loop). */
    private fun handleOcrLines(lines: List<OcrLine>) {
        pollIndex++
        phasePolls++
        try {
            // 1. Normalise, drop junk, drop Latin lines; update
            // the static tracker for the surviving CJK lines.
            val seenNow = HashSet<String>()
            val cjkLines = ArrayList<OcrLine>()
            for (line in lines) {
                val t = line.text
                if (t.length < 2) continue
                if (!t.any { it.isLetter() }) continue
                if (!t.any { isCjk(it) }) continue  // Latin filter
                seenNow.add(t)
                val n = (lineTracks[t] ?: 0) + 1
                lineTracks[t] = n
                if (n >= STATIC_POLLS) continue  // static UI
                cjkLines.add(OcrLine(t, line.topF, line.bottomF))
            }
            // Lines absent from this poll stop being tracked (their
            // static counter restarts if they reappear later).
            val tit = lineTracks.keys.iterator()
            while (tit.hasNext()) {
                if (!seenNow.contains(tit.next())) tit.remove()
            }
            // Prune stale dedup entries (bound the map).
            val dit = emittedLinePolls.entries.iterator()
            while (dit.hasNext()) {
                if (pollIndex - dit.next().value > 10) dit.remove()
            }
            // 2. Dedup + emit, top-to-bottom.
            val emitted = ArrayList<OcrLine>()
            for (line in cjkLines) {
                val lastAt = emittedLinePolls[line.text]
                if (lastAt != null && pollIndex - lastAt <= DEDUP_WINDOW_POLLS) continue
                emittedLinePolls[line.text] = pollIndex
                lastEmittedText = line.text
                emitted.add(line)
                Log.i(TAG, "ocr text: ${line.text}")
                try {
                    onText(line.text)
                } catch (e: Exception) {
                    Log.w(TAG, "ocr onText failed", e)
                }
            }
            // 3. Adaptive lock evidence + phase machine.
            advanceLock(cjkLines, emitted)
            // v1.0.46 — per-poll report for the on-screen diagnosis
            // (raw lines ML Kit returned vs lines actually emitted).
            try { onPollResult(lines.size, emitted.size) } catch (_: Exception) { }
        } catch (e: Exception) {
            Log.w(TAG, "ocr handle lines failed", e)
        }
    }

    /** A poll whose recognizer result held no lines at all. Counts
     * as an empty poll for the unlock / narrow timers, and clears
     * the static tracker (nothing was present). */
    private fun handleOcrEmpty() {
        pollIndex++
        phasePolls++
        try {
            lineTracks.clear()
            prevCandidates = emptyList()
            advancePhase(emittedAny = false)
            // v1.0.46 — the recognizer saw nothing at all: report
            // it, so the diagnosis can say "reads nothing" instead
            // of staying silent (an empty crop / a dead recognizer
            // looks identical to "no subtitle on screen" otherwise).
            try { onPollResult(0, 0) } catch (_: Exception) { }
        } catch (e: Exception) {
            Log.w(TAG, "ocr handle empty failed", e)
        }
    }

    /** v1.0.43 — adaptive-lock evidence + phase machine.
     * [cjkLines] are this poll's CJK lines (post-Latin,
     * post-static filters); [emitted] the lines actually sent
     * for translation. Lock evidence: a line whose text CHANGED
     * at (nearly) the same vertical slot as a line from the
     * previous poll — that is a subtitle line being replaced by
     * the next line of dialogue, not UI (UI never changes). On
     * lock, the crop narrows to the two lines' union ± margin. */
    private fun advanceLock(cjkLines: List<OcrLine>, emitted: List<OcrLine>) {
        // v1.0.44 — manual region: the hand-picked rect IS the crop,
        // so the adaptive lock has nothing to do — it must never
        // engage, release or move the crop. Only the candidate list
        // is refreshed (harmless bookkeeping).
        if (manualRectF != null) {
            prevCandidates = cjkLines.filter { it.centerF >= LOCK_CANDIDATE_MIN_F }
            return
        }
        // Candidates for the lock: CJK lines in the lower part of
        // the video (a subtitle never sits at the top).
        val candidates = cjkLines.filter { it.centerF >= LOCK_CANDIDATE_MIN_F }
        if (phase == PHASE_LOCKED) {
            // The subtitle slot moved if a line now touches the
            // locked band's edge (clipped by it): release the lock
            // and re-search instead of reading a cut-off line.
            val clipped = candidates.any { line ->
                line.topF <= lockTopF + 0.01f || line.bottomF >= lockBottomF - 0.01f
            }
            if (clipped) {
                Log.i(TAG, "ocr lock released: line touches band edge (slot moved)")
                resetLockState()
                prevCandidates = candidates
                advancePhase(emitted.isNotEmpty())
                return
            }
        } else {
            var lockTo: Pair<Float, Float>? = null
            outer@ for (cur in candidates) {
                for (prev in prevCandidates) {
                    if (prev.text != cur.text &&
                        kotlin.math.abs(prev.centerF - cur.centerF) <= LOCK_CENTER_TOL_F
                    ) {
                        // The slot changed text: dialogue. Lock to
                        // the union of the two lines (± margin); if
                        // the union is implausibly tall, the newest
                        // line alone is the live subtitle slot.
                        var top = minOf(prev.topF, cur.topF)
                        var bottom = maxOf(prev.bottomF, cur.bottomF)
                        if (bottom - top > 0.20f) {
                            top = cur.topF
                            bottom = cur.bottomF
                        }
                        val lineH = (bottom - top).coerceAtLeast(0.01f)
                        val margin = maxOf(LOCK_MARGIN_F * lineH, 0.015f)
                        top = (top - margin).coerceIn(LOCK_EDGE_MIN_F, LOCK_EDGE_MAX_F)
                        bottom = (bottom + margin).coerceIn(LOCK_EDGE_MIN_F, LOCK_EDGE_MAX_F)
                        if (bottom - top < LOCK_MIN_BAND_F) {
                            val mid = (top + bottom) / 2f
                            top = (mid - LOCK_MIN_BAND_F / 2f).coerceIn(LOCK_EDGE_MIN_F, LOCK_EDGE_MAX_F)
                            bottom = (mid + LOCK_MIN_BAND_F / 2f).coerceIn(LOCK_EDGE_MIN_F, LOCK_EDGE_MAX_F)
                        }
                        lockTo = top to bottom
                        break@outer
                    }
                }
            }
            if (lockTo != null) {
                lockTopF = lockTo.first
                lockBottomF = lockTo.second
                phase = PHASE_LOCKED
                phasePolls = 0
                emptyPolls = 0
                Log.i(TAG, "ocr lock engaged: band $lockTopF..$lockBottomF")
            }
        }
        prevCandidates = candidates
        advancePhase(emitted.isNotEmpty())
    }

    /** Phase timers. [emittedAny] = this poll sent at least one line
     * for translation. */
    private fun advancePhase(emittedAny: Boolean) {
        if (emittedAny) {
            emptyPolls = 0
            narrowIdlePolls = 0
        } else {
            emptyPolls++
            if (phase == PHASE_NARROW) narrowIdlePolls++
        }
        when (phase) {
            PHASE_LOCKED -> {
                if (emptyPolls >= UNLOCK_EMPTY_POLLS) {
                    Log.i(TAG, "ocr lock released: no subtitle for $UNLOCK_EMPTY_POLLS polls")
                    resetLockState()
                }
            }
            PHASE_SEARCH -> {
                if (phasePolls >= LOCK_BOOTSTRAP_POLLS) {
                    phase = PHASE_NARROW
                    phasePolls = 0
                }
            }
            PHASE_NARROW -> {
                if (narrowIdlePolls >= NARROW_IDLE_POLLS) {
                    // Silent for a while: the subtitle slot may have
                    // moved — re-open the search band.
                    phase = PHASE_SEARCH
                    phasePolls = 0
                    narrowIdlePolls = 0
                }
            }
        }
    }

    private fun isCjk(c: Char): Boolean {
        return (c in '\u4E00'..'\u9FFF') || (c in '\u3400'..'\u4DBF') ||
            (c in '\uF900'..'\uFAFF') || (c in '\u3040'..'\u30FF') ||
            (c in '\uAC00'..'\uD7AF')
    }

    /** Stop the poll loop and release the VirtualDisplay, the
     * ImageReader and the recognizer. Idempotent; safe from any
     * thread. Must be called BEFORE mediaProjection.stop(). */
    fun close() {
        if (closed) return
        closed = true
        try { handler?.removeCallbacks(pollRunnable) } catch (_: Exception) { }
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) { }
        imageReader = null
        try { recognizer?.close() } catch (_: Exception) { }
        recognizer = null
        resetOcrState()
        // v1.0.42 — a Task may still be in flight (its completion
        // callback may never run once the thread is quit): free its
        // bitmaps here too. recycle() is idempotent, so a race with
        // the callback is harmless.
        try {
            val p = pendingBitmaps
            pendingBitmaps = null
            if (p != null && p.size == 2) recyclePair(p[0], p[1])
        } catch (_: Exception) { }
        try { thread?.quitSafely() } catch (_: Exception) { }
        thread = null
        handler = null
    }
}
