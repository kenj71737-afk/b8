package com.dublive.live

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.google.mlkit.vision.common.InputImage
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
 * The crop band is the WebView's 62%..90% height (a 28% band): the
 * burned-in subtitle of a vertical short drama sits in the lower
 * part of the video, while DubLive's own Vietnamese subtitle overlay
 * (subtitleView) lives in the bottom ~10% — the band excludes it so
 * OCR never reads the dub it just spoke. When no WebView rect is
 * supplied the band is the full screen's 62%..90% height.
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
    /** WebView rect as fractions of the screen (left, top, right,
     * bottom, each 0..1), or null to use the full screen. */
    private val webRectF: FloatArray?,
    private val onText: (String) -> Unit,
    private val onError: (String) -> Unit,
    /** v1.0.41 — the VirtualDisplay is up but no frame has arrived
     * for a while: report once (status-only, the poll keeps
     * running — frames may still come). onFirstFrame fires when
     * the first frame finally arrives, so the caller can clear
     * the stall. Both default to no-op: the capture works
     * without them, only the diagnosis is poorer. */
    private val onStalled: (String) -> Unit = {},
    private val onFirstFrame: () -> Unit = {}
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
        /** Subtitle band inside the WebView rect (fractions of its
         * height). See the class doc for why the bottom 10% is cut. */
        private const val BAND_TOP_F = 0.62f
        private const val BAND_BOTTOM_F = 0.90f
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
    /** v1.0.41 — stall tracking (see STALL_MS / onStalled):
     * framesSeen counts frames that actually arrived; the poll
     * reports once when none has arrived for a while. */
    private var startMs = 0L
    private var framesSeen = 0
    private var stallReported = false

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

    /** One poll: grab the newest frame, crop the subtitle band, OCR it. */
    private fun pollOnce() {
        if (closed || ocrInFlight) return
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
        val crop = cropSubtitleBand(bitmap, imgW, imgH)
        if (crop == null) {
            try { bitmap.recycle() } catch (_: Exception) { }
            return
        }
        // v1.0.42 — runOcr takes OWNERSHIP of both bitmaps: they are
        // recycled exactly once in the ML Kit Task's completion
        // callback, NOT here. Recycling them in this method's
        // finally (as v1.0.39-41 did) freed the pixels before ML
        // Kit's async pipeline read them, so every detection failed.
        runOcr(crop, bitmap)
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

    /** Crop the subtitle band out of a full-screen bitmap.
     * [trueW]/[trueH] are the real frame size: the bitmap from
     * [imageToBitmap] is WIDER than the frame (it keeps the Image
     * row-stride padding columns on the right, so pixel (x, y) still
     * maps to image pixel (x, y) — see [imageToBitmap]). v1.0.42:
     * the band used to be computed against bitmap.width/height, so
     * with any row padding the crop was shifted right / too wide
     * and could include padding garbage. The band is now computed
     * against the true frame size; the crop rectangle always stays
     * inside the true image area. Returns null when the band is
     * degenerate. */
    private fun cropSubtitleBand(bitmap: Bitmap, trueW: Int, trueH: Int): Bitmap? {
        val capW = trueW
        val capH = trueH
        // WebView rect in capture pixels (fractions of the screen,
        // scaled by the capture size). Fall back to the full screen.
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
        val side = (viewW * BAND_SIDE_F).toInt()
        val x = (viewL + side).coerceIn(0, capW - 1)
        val y = (viewT + (viewH * BAND_TOP_F).toInt()).coerceIn(0, capH - 1)
        val w = (viewW - side * 2).coerceAtLeast(1)
        val h = (viewH * (BAND_BOTTOM_F - BAND_TOP_F)).toInt().coerceAtLeast(1)
        val cw = minOf(w, capW - x)
        val ch = minOf(h, capH - y)
        if (cw < 20 || ch < 10) return null
        return try {
            Bitmap.createBitmap(bitmap, x, y, cw, ch)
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
     * even if the result handler throws. */
    private fun runOcr(crop: Bitmap, bitmap: Bitmap) {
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
                            val text = task.result?.text
                            if (text != null) handleOcrResult(text)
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

    /** Clean + dedup an OCR result; report it only when it is a new
     * Chinese subtitle line. */
    private fun handleOcrResult(raw: String) {
        // ML Kit returns blocks in detection order, not reading
        // order — but we asked for one cropped band, so the text
        // is already one subtitle; just normalise whitespace.
        val text = raw.replace(Regex("\\s+"), " ").trim()
        if (text.length < 2) return
        // Drop pure numbers / timestamps / punctuation (e.g. a
        // "00:12" counter caught in the band): a real subtitle
        // always has letters.
        if (!text.any { it.isLetter() }) return
        // Drop text with no CJK character at all: that is the app's
        // own Vietnamese subtitle overlay or other Latin UI text in
        // the crop — translating it would echo the dub back into
        // itself (see class doc).
        if (!text.any { isCjk(it) }) return
        if (text == lastEmittedText) return
        lastEmittedText = text
        Log.i(TAG, "ocr text: $text")
        try {
            onText(text)
        } catch (e: Exception) {
            Log.w(TAG, "ocr onText failed", e)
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
