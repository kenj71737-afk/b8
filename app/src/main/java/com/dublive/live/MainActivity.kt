package com.dublive.live

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.RectF
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Main screen: address bar + WebView for web films and YouTube, dub controls,
 * Vietnamese subtitle overlay and a one-line delay HUD.
 *
 * Audio (v1.0.11): the film sound is taken straight from the page
 * through a WebAudio tap (TapJs) when the page allows it, so the dub
 * voice can play on the MEDIA stream (loud) with no re-capture echo.
 * Pages that block the tap (CORS/DRM — NetShort) fall back to system
 * capture (MediaProjection) with the dub on the call stream, as before.
 *
 * v1.0.1 crash fixes (target device: iQOO Z9 Turbo, OriginOS 6, Android 16):
 *  - RECORD_AUDIO (+ POST_NOTIFICATIONS on Android 13+) is requested at
 *    runtime BEFORE the screen-capture dialog. AudioPlaybackCapture throws
 *    SecurityException without RECORD_AUDIO; v1.0.0 never asked for it.
 *  - startForegroundService() is wrapped in try/catch with one delayed
 *    retry: on Android 16 the ActivityResult callback can run while the
 *    activity is not resumed yet, and the call throws
 *    ForegroundServiceStartNotAllowedException. Any failure falls back to
 *    mic mode instead of crashing the app.
 *  - A tip dialog is shown before the system dialog: Android 16 defaults
 *    the capture scope to "share a single app", and picking DubLive itself
 *    yields no film audio (and killed v1.0.0 on the user's phone).
 *  - A "mic dub" button starts the service without any MediaProjection
 *    token (ACTION_START_MIC), so dubbing still works when screen capture
 *    is blocked by the OS/OEM.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "DubLive-Main"
    }

    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private lateinit var subtitleView: TextView
    private lateinit var hudView: TextView
    /** v1.0.7 — the HUD row: delay text + "Trễ −1s / +1s" buttons. */
    private lateinit var hudRow: View
    /** v1.0.10 — delay diagnostics line under the HUD delay number. */
    private lateinit var diagView: TextView
    private lateinit var delayMinusButton: Button
    private lateinit var delayPlusButton: Button
    private lateinit var fsDelayMinusButton: Button
    private lateinit var fsDelayPlusButton: Button
    private lateinit var statusView: TextView
    private lateinit var volumeHintView: TextView
    private lateinit var levelBar: android.widget.ProgressBar
    private lateinit var levelValue: TextView
    private lateinit var delayToggleButton: Button
    private lateinit var subtitleToggleButton: Button
    private lateinit var expandButton: Button
    private lateinit var collapseButton: Button
    private lateinit var fsDelayToggleButton: Button
    private lateinit var fullscreenBar: View
    /** v1.0.48 — "Ẩn thanh trên": hide ALL top chrome so the video
     * fills the screen (bigger subtitle, easier region pick). The
     * floating "☰ Hiện thanh" button restores it. Not saved in
     * Prefs — bars come back on every fresh start. */
    private lateinit var hideBarsButton: Button
    private lateinit var showBarsButton: Button
    private var barsHidden = false
    /** v1.0.49 — floating "Chọn vùng" button: sits immediately
     * right of "☰ Hiện thanh" in the same floating row
     * (top-left), visible only while the bars are hidden; opens
     * the region picker without bringing the bars back. */
    private lateinit var floatingTopRow: View
    private lateinit var pickRegionFloatButton: Button
    /** v1.0.49 — the region pick was started from bars-hidden:
     * after "Xong"/"Hủy" the session returns to bars-hidden
     * (leave the auto-entered fullscreen, re-hide the bars)
     * instead of staying in fullscreen. */
    private var regionSelectFromBarsHidden = false
    /** v1.0.49 — skip the "region picked in fullscreen may miss"
     * hint once: returning to bars-hidden keeps the video
     * full-screen-sized, so the region still fits. */
    private var suppressFsExitHintOnce = false
    /** v1.0.51 — "🔍 Tự tìm phụ đề": the auto-detect button on the main
     * screen (next to "Chọn vùng phụ đề"), in the floating row while
     * the bars are hidden, and in the app-fullscreen bar — so the
     * user can tap it the moment a subtitle is on screen, in any
     * viewing mode. */
    private lateinit var autoDetectRegionButton: Button
    private lateinit var autoDetectFloatButton: Button
    private lateinit var fsAutoDetectButton: Button
    /** v1.0.51 — true while an auto-detect round-trip is in flight
     * (service call + result broadcast); the three buttons stay
     * disabled until the result arrives or the 20 s safety timeout
     * fires. */
    private var autoDetecting = false
    /** v1.0.50 — layout-guard retry counter (see
     * installTopChromeLayoutGuard): how many forced re-layouts
     * have been posted for the current collapsed episode. Reset
     * whenever the row measures healthy again. */
    private var topChromeRelayoutTries = 0
    /** v1.0.48 — translation status mirrored into the HUD (inside
     * hudRow, so it travels into both fullscreen modes while
     * statusRow is hidden). See updateHudStatusView(). */
    private lateinit var hudStatusView: TextView
    private lateinit var urlRow: View
    private lateinit var dubRow: View
    private lateinit var fileRow: View
    private lateinit var micRow: View
    private lateinit var errorsRow: View
    private lateinit var statusRow: View
    /** v1.0.44 — manual subtitle-region picker ("Chọn vùng phụ đề"):
     * the row under the dub button (button + status line), the
     * FrameLayout that holds the WebView (the frame is drawn over
     * it), the draggable frame itself, and its Done/Cancel bar.
     * The frame is drawn INSIDE the app (a plain View on top of
     * the WebView) — no SYSTEM_ALERT_WINDOW permission, no overlay
     * service. */
    private lateinit var ocrRegionRow: LinearLayout
    private lateinit var ocrRegionButton: Button
    private lateinit var ocrRegionStatus: TextView
    /** v1.0.52 — Hub PC mode indicator row (mode + hub URL, and a
     * shortcut to Settings): visible only when Hub PC mode is on.
     * Refreshed in onCreate and onResume (the mode may have been
     * changed in Settings while this activity was away). */
    private lateinit var hubPcRow: LinearLayout
    private lateinit var hubPcStatus: TextView
    private lateinit var hubPcSettingsButton: Button
    private lateinit var videoFrame: FrameLayout
    private lateinit var regionSelectView: RegionSelectView
    private lateinit var regionSelectBar: LinearLayout
    private lateinit var regionDoneButton: Button
    private lateinit var regionCancelButton: Button
    /** v1.0.44 — true while the region picker is open. */
    private var selectingRegion = false
    /** v1.0.45 — this pick session auto-entered app fullscreen
     * ("Chọn vùng phụ đề" grows the video first, so the frame is
     * drawn on the BIG subtitle): cancelling the pick leaves
     * fullscreen again, saving keeps it (the region is only exact
     * in the mode it was picked in). */
    private var regionSelectAutoFullscreen = false
    /** v1.0.45 — the auto-entered fullscreen layout has not settled
     * yet; the picker is shown once it has (see runAfterNextLayout). */
    private var regionSelectPendingFs = false
    /** v1.0.6 — true while the app's own fullscreen ("Phóng to") is on:
     * only the WebView + subtitle + HUD + fullscreen bar stay visible,
     * the delay canvas keeps running inside the WebView, so picture and
     * dub voice stay in sync (unlike the web page's own fullscreen). */
    private var appFullscreen = false
    private var delayOn = true
    /** v1.0.6 — delay (ms) last pushed to the WebView canvas via
     * DubLiveSetDelay. Starts at the 5000 ms seed set in onPageFinished;
     * TYPE_HUD updates it whenever the measured delay moves > 200 ms. */
    private var lastAppliedDelayMs = 5000L
    /** v1.0.5 — user can hide subtitles and listen to the dub only. */
    private var subtitlesVisible = true
    private var dubbing = false
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    /** v1.0.6 — fullscreen: saved parents so subtitleView/hudView can be
     * moved onto decorView while fullscreen and restored on hide (see
     * moveOverlayToDecor/restoreOverlay below). */
    private var subtitleSavedParent: Triple<ViewGroup, Int, ViewGroup.LayoutParams>? = null
    private var hudSavedParent: Triple<ViewGroup, Int, ViewGroup.LayoutParams>? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    /** v1.0.4 — full Live error history (last 8), shown by "Xem lỗi Live". */
    private var liveErrorHistoryText = ""
    /** v1.0.10 — last delay-diagnostics line (also shown in that dialog). */
    private var lastDiagText = ""

    /** True when the pending permission request was started by the mic button. */
    private var pendingMicAfterPermission = false
    /**
     * v1.0.11 — WebAudio tap mode: true while the session takes the film
     * sound from the page (TapJs) instead of system capture. While it
     * is on, the original-audio volume goes to the tap's DelayNode gain
     * (DubLiveTapSetDuck) instead of the canvas (DubLiveSetVolume), and
     * the delay goes to both the canvas and the tap (DubLiveTapSetDelay).
     */
    private var tapMode = false
    /** v1.0.11 — the tap has attached and sent PCM at least once. */
    private var tapActive = false
    /** v1.0.11 — startDub was pressed but we are waiting for the
     * service to report running before starting the page tap. */
    private var pendingTapStart = false
    /** v1.0.11 — the tap died and the projection dialog is out: the
     * result is a tap -> capture fallback, not a fresh start. */
    private var fallbackPending = false
    /** v1.0.39 — OCR mode is on and the projection dialog is out for
     * the OCR frame feed (NOT a capture fallback): the result starts
     * a TAP session carrying the token + the WebView rect, so the
     * service can feed video frames to OCR. If the user denies, the
     * session still starts as a plain tap, but OCR cannot capture
     * (v1.0.40 — OCR is exclusive, there is NO audio fallback:
     * the service waits on "OCR: …" and translates nothing until
     * the user restarts and allows screen recording). */
    private var ocrProjectionPending = false
    /** v1.0.11 — last audio-route label from the service, shown on the
     * status line next to the status text. */
    private var lastAudioRouteLabel = ""
    /** v1.0.11 — "media" | "call" | "mic" (see DubbingService). */
    private var currentAudioMode = "" 

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.RECORD_AUDIO] == true || hasRecordAudio()
        val wantMic = pendingMicAfterPermission
        pendingMicAfterPermission = false
        if (granted) {
            // v1.0.11 — the normal start is tap-first now (no capture
            // dialog); the capture dialog only appears as a fallback
            // when the tap dies.
            if (wantMic) startMicService() else startTapDub()
        } else {
            // Mic is the only capture path left, and it needs the same
            // permission — but the app must NOT crash here. Tell the user
            // clearly, then try mic mode: the service checks the permission
            // itself, reports the missing permission, and stops cleanly.
            Toast.makeText(this, R.string.need_mic_permission, Toast.LENGTH_LONG).show()
            if (!wantMic) {
                Toast.makeText(this, R.string.mic_denied, Toast.LENGTH_LONG).show()
                startMicService()
            }
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            // v1.0.39 — OCR start: the token is for the OCR frame
            // feed, NOT a capture session. Start a TAP session
            // carrying the token + the WebView rect (the service
            // creates the VirtualDisplay for OcrCapture; the film
            // audio still comes from the WebAudio tap).
            if (ocrProjectionPending) {
                ocrProjectionPending = false
                val intent = Intent(this, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_START_TAP
                    putExtra(DubbingService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(DubbingService.EXTRA_RESULT_DATA, result.data)
                    putExtra(DubbingService.EXTRA_OCR_RECT, webViewRectFractions())
                }
                startTapDubInternal(intent)
            } else {
                val intent = Intent(this, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_START
                    putExtra(DubbingService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(DubbingService.EXTRA_RESULT_DATA, result.data)
                    // v1.0.11 — this token is a tap -> capture fallback:
                    // the service switches in place (keeps Live + D).
                    putExtra(DubbingService.EXTRA_FALLBACK, fallbackPending)
                    putExtra(DubbingService.EXTRA_SOURCE, DubbingService.SOURCE_WEB)
                }
                fallbackPending = false
                if (tapMode) {
                    // The capture path replays the original audio itself
                    // (DelayedBackgroundPlayer), so the tap's delayed audio
                    // must go quiet — bypass its DelayNode at once.
                    try {
                        webView.evaluateJavascript("window.DubLiveTapStop()", null)
                    } catch (_: Exception) {
                    }
                    tapMode = false
                    tapActive = false
                }
                startProjectionService(intent, isRetry = false)
            }
        } else {
            // v1.0.39 — the user denied the capture dialog for an
            // OCR start: do NOT switch to mic (the film is already
            // playing in the WebView). Start a plain tap session
            // instead — the service arms OCR, finds no token, and
            // (v1.0.40) waits without translating (NO audio
            // fallback): the user must stop, restart and allow
            // screen recording for OCR to work.
            if (ocrProjectionPending) {
                ocrProjectionPending = false
                Toast.makeText(this, "Chế độ đọc chữ từ hình cần cho phép ghi màn hình — Dừng rồi Bắt đầu lại và chọn \"Toàn bộ màn hình\"", Toast.LENGTH_LONG).show()
                startTapDub()
            } else if (fallbackPending) {
                // v1.0.11 — the user denied the capture dialog during a
                // tap fallback: dub through the microphone instead of
                // dying. The tap's delayed audio goes quiet first (the
                // phone's speakers now play the film directly).
                fallbackPending = false
                try {
                    webView.evaluateJavascript("window.DubLiveTapStop()", null)
                } catch (_: Exception) {
                }
                tapMode = false
                tapActive = false
                Toast.makeText(this, "Không ghi được màn hình — chuyển sang nghe bằng micro, để điện thoại gần loa", Toast.LENGTH_LONG).show()
                try {
                    val intent = Intent(this, DubbingService::class.java).apply {
                        action = DubbingService.ACTION_FALLBACK_MIC
                    }
                    startService(intent)
                } catch (e: Exception) {
                    Log.w(TAG, "ACTION_FALLBACK_MIC failed", e)
                }
            } else {
                Toast.makeText(this, "Cần cho phép ghi màn hình để lấy tiếng hệ thống", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * v1.0.11 — the page-side end of the WebAudio tap (TapJs). The JS
     * calls these on the WebView thread, so every call just forwards to
     * the service (or the queue) and returns immediately — no work is
     * done here. onPcm decodes the base64 PCM16 and offers it to
     * TapAudioQueue; the service's tap feeder drains it into the VAD.
     */
    private inner class DubLiveAudioBridge {
        @JavascriptInterface
        fun onPcm(base64: String?) {
            if (base64.isNullOrEmpty()) return
            try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                if (bytes.isNotEmpty()) {
                    TapAudioQueue.offerMono16k(bytes)
                }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun onTapAlive() {
            tapActive = true
            try {
                val intent = Intent(this@MainActivity, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_TAP_ALIVE
                }
                startService(intent)
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun onTapFailed(reason: String?) {
            tapActive = false
            try {
                val intent = Intent(this@MainActivity, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_TAP_FAILED
                    putExtra(DubbingService.EXTRA_MESSAGE, reason.orEmpty())
                }
                startService(intent)
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun onTapBlocked(reason: String?) {
            tapActive = false
            try {
                val intent = Intent(this@MainActivity, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_TAP_BLOCKED
                    putExtra(DubbingService.EXTRA_MESSAGE, reason.orEmpty())
                }
                startService(intent)
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun onTapStatus(status: String?) {
            if (status.isNullOrBlank()) return
            Log.i(TAG, "tap status: $status")
        }

        /** v1.0.43 — the <video> element's rect from TapJs
         * (viewport fractions, 0..1). Converted to screen
         * fractions (the OCR frame) via the WebView's on-screen
         * rect and forwarded to the service, which swaps the OCR
         * crop from the WebView rect to the video rect. Throttled:
         * only forwarded when it moved by >= 1% in any component
         * (the JS already throttles to 1%; this is the second gate
         * for float noise). Runs on the WebView thread, so the
         * conversion (getLocationOnScreen) hops to the UI thread. */
        @JavascriptInterface
        fun onVideoRect(left: Double, top: Double, right: Double, bottom: Double) {
            try {
                runOnUiThread {
                    val screenRect = videoRectScreenFractions(
                        left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()
                    ) ?: return@runOnUiThread
                    val prev = lastVideoRectSent
                    if (prev != null && (0..3).all { i ->
                            kotlin.math.abs(prev[i] - screenRect[i]) < 0.01f
                        }
                    ) return@runOnUiThread
                    lastVideoRectSent = screenRect
                    try {
                        val intent = Intent(this@MainActivity, DubbingService::class.java).apply {
                            action = DubbingService.ACTION_VIDEO_RECT
                            putExtra(DubbingService.EXTRA_VIDEO_RECT, screenRect)
                        }
                        startService(intent)
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }

        /** v1.0.38 — subtitle mode (SubtitleJs): one new cue from
         * the video's textTracks. Forwarded to the service, which
         * merges, translates and speaks it. */
        @JavascriptInterface
        fun onSubtitleCue(text: String?, startSec: Double, endSec: Double, source: String?) {
            if (text.isNullOrBlank()) return
            try {
                val intent = Intent(this@MainActivity, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_SUBTITLE_CUE
                    putExtra(DubbingService.EXTRA_SUB_TEXT, text)
                    putExtra(DubbingService.EXTRA_SUB_START, startSec)
                    putExtra(DubbingService.EXTRA_SUB_END, endSec)
                    putExtra(DubbingService.EXTRA_SUB_SOURCE, source.orEmpty())
                }
                startService(intent)
            } catch (_: Exception) {
            }
        }

        /** v1.0.38 — subtitle mode (SubtitleJs): a whole cue list
         * fetched in-page (YouTube timedtext / Bilibili subtitle
         * JSON). The JSON is an array of {text, start, end}. */
        @JavascriptInterface
        fun onSubtitleList(source: String?, json: String?) {
            if (json.isNullOrBlank()) return
            try {
                val intent = Intent(this@MainActivity, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_SUBTITLE_LIST
                    putExtra(DubbingService.EXTRA_SUB_SOURCE, source.orEmpty())
                    putExtra(DubbingService.EXTRA_SUB_JSON, json)
                }
                startService(intent)
            } catch (_: Exception) {
            }
        }

        /** v1.0.38 — subtitle mode (SubtitleJs): the video's clock
         * (every ~0.5 s while it moves) + page info, so the service
         * can schedule a fetched cue list and tell a page with a
         * subtitle track apart from one without (fallback timing). */
        @JavascriptInterface
        fun onSubtitleTime(timeSec: Double, paused: Boolean, url: String?, hasTrack: Boolean, source: String?) {
            try {
                val intent = Intent(this@MainActivity, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_SUBTITLE_TIME
                    putExtra(DubbingService.EXTRA_SUB_TIME_SEC, timeSec)
                    putExtra(DubbingService.EXTRA_SUB_PAUSED, paused)
                    putExtra(DubbingService.EXTRA_SUB_URL, url.orEmpty())
                    putExtra(DubbingService.EXTRA_SUB_HAS_TRACK, hasTrack)
                    putExtra(DubbingService.EXTRA_SUB_SOURCE, source.orEmpty())
                }
                startService(intent)
            } catch (_: Exception) {
            }
        }

        /** v1.0.13 — the delay canvas could not capture frames
         * (page blocks frame capture): the picture delay is off,
         * the original video is shown instead, so tell the user
         * plainly instead of leaving a live picture unexplained. */
        @JavascriptInterface
        fun onDelayFailed(reason: String?) {
            if (reason.isNullOrBlank()) return
            try {
                runOnUiThread {
                    statusView.text = "Trạng thái: $reason"
                    // v1.0.48 — mirror into the HUD status line (visible
                    // in fullscreen while statusRow is hidden).
                    updateHudStatusView()
                    Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                }
            } catch (_: Exception) {
            }
        }
    }

    private val dubReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DubbingService.ACTION_DUB_EVENT) return
            when (intent.getStringExtra(DubbingService.EXTRA_TYPE)) {
                DubbingService.TYPE_SUBTITLE -> {
                    val text = intent.getStringExtra(DubbingService.EXTRA_TEXT).orEmpty()
                    if (text.isBlank() || !subtitlesVisible) {
                        subtitleView.visibility = View.GONE
                    } else {
                        subtitleView.text = text
                        subtitleView.visibility = View.VISIBLE
                    }
                }
                DubbingService.TYPE_HUD -> {
                    val ms = intent.getLongExtra(DubbingService.EXTRA_DELAY_MS, 0L)
                    hudView.text = "Trễ hình: %.1f s".format(ms / 1000.0)
                    hudRow.visibility = View.VISIBLE
                    // v1.0.6 — the main bug: until now this branch only
                    // updated the HUD TEXT and never told the WebView the
                    // new delay, so the canvas always delayed exactly the
                    // 5000 ms seed from onPageFinished while the HUD showed
                    // 7 s / 12 s / 19,4 s — the dub voice (7–15 s behind
                    // the real speech) always lagged the picture. Apply
                    // the measured delay to the canvas whenever it moved
                    // more than 200 ms (avoids spamming JS on every tick).
                    if (ms > 0 && kotlin.math.abs(ms - lastAppliedDelayMs) > 200) {
                        lastAppliedDelayMs = ms
                        try {
                            webView.evaluateJavascript(
                                "window.DubLiveSetDelay($ms)", null
                            )
                        } catch (_: Exception) {
                        }
                        // v1.0.11 — the same D drives the tap's DelayNode
                        // (the delayed original audio), so the sound
                        // follows the picture whenever D moves.
                        if (tapMode) {
                            try {
                                webView.evaluateJavascript(
                                    "window.DubLiveTapSetDelay(${ms / 1000.0})", null
                                )
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                DubbingService.TYPE_AUDIO_ROUTE -> {
                    // v1.0.11 — which stream the dub voice is on now.
                    // Shown on the status line so the user always knows
                    // whether the dub is loud (media) or on the call
                    // stream (a page that blocks the tap).
                    val mode = intent.getStringExtra(DubbingService.EXTRA_AUDIO_MODE).orEmpty()
                    val label = intent.getStringExtra(DubbingService.EXTRA_MESSAGE).orEmpty()
                    if (mode.isNotBlank()) currentAudioMode = mode
                    if (label.isNotBlank()) lastAudioRouteLabel = label
                    updateStatusLine()
                }
                DubbingService.TYPE_TAP_RESUME -> {
                    // v1.0.49 — the service restarted the session in
                    // place (mid-session mode change): re-arm the
                    // page-side WebAudio tap (DubLiveTapResume
                    // re-connects the graph on the same state; the
                    // activity only resumes it on RUNNING when
                    // pendingTapStart is set, which a service-side
                    // restart never sets).
                    try {
                        webView.evaluateJavascript("window.DubLiveTapResume()", null)
                    } catch (_: Exception) { }
                }
                DubbingService.TYPE_NEED_PROJECTION -> {
                    // v1.0.11 — the tap died (CORS/DRM probe or a
                    // blocked video): ask for the screen-capture token
                    // so the service can fall back to system capture.
                    // No user tap needed to START the fallback — the
                    // dialog itself is the only thing Android requires.
                    val reason = intent.getStringExtra(DubbingService.EXTRA_MESSAGE).orEmpty()
                    Log.i(TAG, "tap needs projection fallback: $reason")
                    statusView.text = "Trạng thái: Trang chặn lấy tiếng, đang xin quyền ghi màn hình để chuyển sang đường cuộc gọi…"
                    updateHudStatusView() // v1.0.48 — mirror into HUD (fullscreen).
                    fallbackPending = true
                    showShareTipThenProjection()
                }
                DubbingService.TYPE_DIAG -> {
                    // v1.0.10 — delay diagnostics, refreshed every
                    // second by the service: D, last sample + age,
                    // samples/60 s, queued slices, voice hold, VAD
                    // state. Lives under the HUD delay number (inside
                    // hudRow, so it follows it to decorView in
                    // fullscreen) and is kept for the "Xem lỗi Live"
                    // dialog below.
                    val msg = intent.getStringExtra(DubbingService.EXTRA_MESSAGE).orEmpty()
                    if (msg.isNotBlank()) {
                        lastDiagText = msg
                        diagView.text = msg
                    }
                }
                DubbingService.TYPE_VIDEO_TIME_REQUEST -> {
                    // v1.0.17 — frame check: the service wants the
                    // MAIN video's currentTime belonging to one event
                    // wall (a turn marker or a burst play). Read it
                    // from the page (TapJs best video, else the
                    // largest visible video) and answer the service
                    // with ACTION_VIDEO_TIME. The JS returns
                    // "seconds|paused(0/1)"; "-1|0" means no video.
                    val purpose = intent.getStringExtra(DubbingService.EXTRA_VIDEO_PURPOSE).orEmpty()
                    val seq = intent.getLongExtra(DubbingService.EXTRA_VIDEO_SEQ, 0L)
                    val eventWall = intent.getLongExtra(DubbingService.EXTRA_EVENT_WALL_MS, 0L)
                    try {
                        webView.evaluateJavascript(
                            """(function(){var v=window.__dubLiveTapBest;if(!v||!document.contains(v)){var best=null,bs=-1;document.querySelectorAll('video').forEach(function(x){try{var r=x.getBoundingClientRect();if(r.width<100||r.height<60)return;if(x.readyState<2||!isFinite(x.duration)||x.duration<=0)return;var s=r.width*r.height;if(!x.paused&&!x.ended)s*=10;if(s>bs){bs=s;best=x;}}catch(e){}});v=best;}if(!v)return '-1|0';return v.currentTime+'|'+(v.paused?1:0);})()"""
                        ) { value ->
                            try {
                                val raw = value?.trim()?.trim('"')?.replace("\\\"", "\"") ?: "-1|0"
                                val parts = raw.split("|")
                                val timeSec = parts.getOrNull(0)?.toDoubleOrNull() ?: -1.0
                                val paused = parts.getOrNull(1) == "1"
                                val reply = Intent(this@MainActivity, DubbingService::class.java).apply {
                                    action = DubbingService.ACTION_VIDEO_TIME
                                    putExtra(DubbingService.EXTRA_VIDEO_TIME_SEC, timeSec)
                                    putExtra(DubbingService.EXTRA_VIDEO_PAUSED, paused)
                                    putExtra(DubbingService.EXTRA_VIDEO_PURPOSE, purpose)
                                    putExtra(DubbingService.EXTRA_VIDEO_SEQ, seq)
                                    putExtra(DubbingService.EXTRA_EVENT_WALL_MS, eventWall)
                                }
                                startService(reply)
                            } catch (_: Exception) {
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                DubbingService.TYPE_STATE -> {
                    val state = intent.getStringExtra(DubbingService.EXTRA_STATE)
                    if (state == DubbingService.STATE_RUNNING) {
                        // v1.0.11 — the service is up: start the page
                        // tap now (it needs the service's VAD running
                        // before the first PCM arrives).
                        if (pendingTapStart) {
                            pendingTapStart = false
                            try {
                                webView.evaluateJavascript("window.DubLiveTapResume()", null)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (state == DubbingService.STATE_STOPPED) {
                        dubbing = false
                        pendingTapStart = false
                        fallbackPending = false
                        // v1.0.11 — bypass the tap delay so the video's
                        // own audio returns to normal at once, and
                        // forget the route (next session re-detects it).
                        try {
                            webView.evaluateJavascript("window.DubLiveTapStop()", null)
                        } catch (_: Exception) {
                        }
                        tapMode = false
                        tapActive = false
                        currentAudioMode = ""
                        lastAudioRouteLabel = ""
                        updateVolumeHint()
                        subtitleView.visibility = View.GONE
                        hudRow.visibility = View.GONE
                        diagView.text = ""
                        levelBar.progress = 0
                        levelValue.text = "0"
                        setOriginalVolume(1.0f)
                        // v1.0.48 — session stopped: hide the HUD status line too.
                        updateHudStatusView()
                        // v1.0.50 — re-measure with the settled window
                        // size (see postTopChromeRelayout).
                        postTopChromeRelayout()
                    }
                }
                DubbingService.TYPE_STATUS -> {
                    // Persistent status line: the last error/status stays
                    // on screen (v1.0.1 only Toasted errors, so the user
                    // saw nothing after the Toast vanished).
                    val msg = intent.getStringExtra(DubbingService.EXTRA_MESSAGE).orEmpty()
                    if (msg.isNotBlank()) statusView.text = "Trạng thái: $msg"
                    // v1.0.48 — the OCR diag / status also drives the
                    // HUD status line in fullscreen.
                    updateHudStatusView()
                    // v1.0.11 — keep the route label beside it.
                    updateStatusLine()
                }
                DubbingService.TYPE_OCR_REGION_FOUND -> {
                    // v1.0.51 — auto-detect result ("🔍 Tự tìm phụ đề"):
                    // the service already saved the rect + fullscreen
                    // flag, applied it to the live capture, and set
                    // the status line (via TYPE_STATUS just before
                    // this broadcast) — here just re-enable the buttons,
                    // show the message, and refresh the "Vùng phụ đề: …"
                    // line so it shows the new manual region.
                    autoDetecting = false
                    updateAutoDetectButtons()
                    val msg = intent.getStringExtra(DubbingService.EXTRA_MESSAGE).orEmpty()
                    if (msg.isNotBlank()) {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                    updateOcrRegionStatus()
                }
                DubbingService.TYPE_LEVEL -> {
                    val level = intent.getIntExtra(DubbingService.EXTRA_LEVEL, 0)
                    // v1.0.4 — log scale (0..1000) + raw RMS beside it, so a
                    // loud scene no longer reads as a flat 1000 with no
                    // clue how loud it really was.
                    val rms = intent.getDoubleExtra(DubbingService.EXTRA_RMS, 0.0)
                    levelBar.progress = level
                    levelValue.text = "$level (RMS ${rms.toInt()})"
                }
                DubbingService.TYPE_LIVE_ERRORS -> {
                    // v1.0.4 — keep the full error history for the dialog.
                    // The status line only shows the LAST error; the first
                    // failure is usually the one that matters.
                    liveErrorHistoryText =
                        intent.getStringExtra(DubbingService.EXTRA_MESSAGE).orEmpty()
                }
                DubbingService.TYPE_ERROR -> {
                    val msg = intent.getStringExtra(DubbingService.EXTRA_MESSAGE).orEmpty()
                    if (msg.isNotBlank()) {
                        statusView.text = "Lỗi: $msg"
                        updateHudStatusView() // v1.0.48 — mirror into HUD (fullscreen).
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                DubbingService.TYPE_FALLBACK -> {
                    val msg = intent.getStringExtra(DubbingService.EXTRA_MESSAGE).orEmpty()
                    if (msg.isNotBlank()) {
                        statusView.text = "Trạng thái: $msg"
                        updateHudStatusView() // v1.0.48 — mirror into HUD (fullscreen).
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                DubbingService.TYPE_DUCK -> {
                    intent.getStringExtra(DubbingService.EXTRA_MESSAGE)?.toFloatOrNull()?.let {
                        setOriginalVolume(it)
                    }
                }
            }
        }
    }

    /**
     * v1.0.12 — the volume hint under the buttons must name the stream
     * the dub voice is REALLY on: MEDIA while the tap works (the
     * phone's volume buttons then move dub + original together, and
     * the Settings slider sets their ratio), CALL/MIC after a
     * capture/mic fallback (the buttons move the dub voice alone).
     * The v1.0.11 build left the static call-stream hint on screen
     * even in tap mode, telling the user to raise the call volume
     * for a voice that was on media.
     */
    private fun updateVolumeHint() {
        try {
            volumeHintView.setText(
                if (currentAudioMode == DubbingService.AUDIO_MODE_MEDIA) {
                    R.string.media_volume_hint
                } else {
                    R.string.call_volume_hint
                }
            )
        } catch (_: Exception) { }
    }

    /**
     * v1.0.11 — the status line carries the audio route next to the
     * status text, e.g. "Trạng thái: … | Âm thanh: phương tiện", so the
     * user can see at a glance whether the dub is on the loud media
     * stream or fell back to the call stream.
     */
    private fun updateStatusLine() {
        if (lastAudioRouteLabel.isBlank()) return
        val cur = statusView.text.toString()
        val base = cur.substringBefore(" | Âm thanh:").ifBlank { cur }
        statusView.text = "$base | $lastAudioRouteLabel"
        updateVolumeHint()
        updateHudStatusView() // v1.0.48 — the route suffix changes the status text too.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)
        urlInput = findViewById(R.id.urlInput)
        subtitleView = findViewById(R.id.subtitleView)
        hudView = findViewById(R.id.hudView)
        diagView = findViewById(R.id.diagView)
        hudRow = findViewById(R.id.hudRow)
        delayMinusButton = findViewById(R.id.delayMinusButton)
        delayPlusButton = findViewById(R.id.delayPlusButton)
        fsDelayMinusButton = findViewById(R.id.fsDelayMinusButton)
        fsDelayPlusButton = findViewById(R.id.fsDelayPlusButton)
        // v1.0.7 — the canvas seed is the Settings base delay, not a
        // hard-coded 5000 ms any more.
        lastAppliedDelayMs = try { Prefs.baseDelayMs(this) } catch (_: Exception) { 5000L }
        statusView = findViewById(R.id.statusView)
        volumeHintView = findViewById(R.id.callVolumeHint)
        levelBar = findViewById(R.id.levelBar)
        levelValue = findViewById(R.id.levelValue)
        delayToggleButton = findViewById(R.id.delayToggleButton)
        subtitleToggleButton = findViewById(R.id.subtitleToggleButton)
        expandButton = findViewById(R.id.expandButton)
        collapseButton = findViewById(R.id.collapseButton)
        // v1.0.45 — pick the subtitle region while already in the
        // app's fullscreen (the "Chọn vùng phụ đề" row is hidden
        // there, so this button in the fullscreen bar is the way in).
        findViewById<Button>(R.id.fsRegionButton).setOnClickListener { enterRegionSelect() }
        // v1.0.51 — auto-detect the subtitle region while already in
        // the app's fullscreen (same reason as fsRegionButton above).
        fsAutoDetectButton = findViewById(R.id.fsAutoDetectButton)
        fsAutoDetectButton.setOnClickListener {
            if (selectingRegion) return@setOnClickListener
            requestAutoDetectRegion()
        }
        fsDelayToggleButton = findViewById(R.id.fsDelayToggleButton)
        fullscreenBar = findViewById(R.id.fullscreenBar)
        // v1.0.48 — "Ẩn thanh trên" button + floating restore button
        // + HUD status mirror (see updateHudStatusView).
        hideBarsButton = findViewById(R.id.hideBarsButton)
        showBarsButton = findViewById(R.id.showBarsButton)
        // v1.0.49 — floating row ("☰ Hiện thanh" + "Chọn vùng").
        floatingTopRow = findViewById(R.id.floatingTopRow)
        pickRegionFloatButton = findViewById(R.id.pickRegionFloatButton)
        autoDetectFloatButton = findViewById(R.id.autoDetectFloatButton)
        hudStatusView = findViewById(R.id.hudStatusView)
        urlRow = findViewById(R.id.urlRow)
        dubRow = findViewById(R.id.dubRow)
        fileRow = findViewById(R.id.fileRow)
        // v1.0.50 — layout guard: re-layout the top chrome if the
        // weighted fileRow buttons ever measure collapsed (see
        // installTopChromeLayoutGuard).
        installTopChromeLayoutGuard()
        micRow = findViewById(R.id.micRow)
        errorsRow = findViewById(R.id.errorsRow)
        statusRow = findViewById(R.id.statusRow)
        // v1.0.44 — manual subtitle-region picker.
        videoFrame = findViewById(R.id.videoFrame)
        ocrRegionRow = findViewById(R.id.ocrRegionRow)
        ocrRegionButton = findViewById(R.id.ocrRegionButton)
        autoDetectRegionButton = findViewById(R.id.autoDetectRegionButton)
        ocrRegionStatus = findViewById(R.id.ocrRegionStatus)
        regionSelectView = findViewById(R.id.regionSelectView)
        regionSelectBar = findViewById(R.id.regionSelectBar)
        regionDoneButton = findViewById(R.id.regionDoneButton)
        regionCancelButton = findViewById(R.id.regionCancelButton)
        ocrRegionButton.setOnClickListener { enterRegionSelect() }
        // v1.0.51 — auto-detect the subtitle region on the current frame.
        autoDetectRegionButton.setOnClickListener { requestAutoDetectRegion() }
        // v1.0.52 — Hub PC mode indicator + shortcut to Settings.
        hubPcRow = findViewById(R.id.hubPcRow)
        hubPcStatus = findViewById(R.id.hubPcStatus)
        hubPcSettingsButton = findViewById(R.id.hubPcSettingsButton)
        hubPcSettingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        updateHubPcRow()
        regionDoneButton.setOnClickListener { exitRegionSelect(save = true) }
        regionCancelButton.setOnClickListener { exitRegionSelect(save = false) }
        updateOcrRegionStatus()

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.loadWithOverviewMode = true
        // v1.0.11 — the page-side end of the WebAudio tap. Must be
        // added before any page loads, so TapJs can call back from
        // the first video it attaches to.
        webView.addJavascriptInterface(DubLiveAudioBridge(), "DubLiveAudio")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(DelayJs.INJECT, null)
                // v1.0.11 — inject the tap too. A fresh page means a
                // fresh AudioContext + video element; the tap's own
                // scan re-attaches automatically, so nothing else is
                // needed here (the service keeps running through a
                // reload — only the page side restarts).
                view?.evaluateJavascript(TapJs.INJECT, null)
                // v1.0.38 — inject the subtitle reader too (it only
                // SENDS cues/time while __dubLiveSubActive is true,
                // set below when a subtitle-mode session starts).
                view?.evaluateJavascript(SubtitleJs.INJECT, null)
                // v1.0.38 — if a subtitle-mode session is already
                // running (e.g. the user started it on a blank page
                // and only now opened a film URL), arm the subtitle
                // reader on the new page.
                if (dubbing && tapMode && Prefs.subtitleModeEnabled(this@MainActivity)) {
                    view?.evaluateJavascript("window.__dubLiveSubActive = true;", null)
                }
                // v1.0.11 — if dubbing already runs in tap mode (e.g.
                // the user started it on a blank page and only now
                // opened a film URL), wake the tap on the new page:
                // without this the scan never runs and the session
                // sits silent with no PCM and no fallback.
                if (dubbing && tapMode) {
                    view?.evaluateJavascript("window.DubLiveTapResume()", null)
                }
                applyBaseDelayToWebView()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url != null) view?.loadUrl(url)
                return true
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                // v1.0.6 (bổ sung) — LÝ DO THẬT khiến "không xem full màn
                // hình được": khi trễ hình bật, DelayJs đặt thẻ video thật
                // opacity 0 và chỉ hiện canvas trễ đè lên TRONG TRANG.
                // Bấm toàn màn hình thì trình duyệt đưa THẺ VIDEO (đang
                // opacity 0) lên surface toàn màn hình, canvas ở lại
                // trong trang — toàn màn hình chỉ thấy MÀN ĐEN. Vì vậy
                // TRƯỚC khi hiện toàn màn hình phải TẮT trễ hình để
                // video trở lại opacity 1 (canvas ẩn): video xem được
                // bình thường, chỉ là lúc này giọng dịch đi sau hình
                // (đã có Toast cảnh báo bên dưới). delayOn KHÔNG đổi ở
                // đây — nó là lựa chọn của user, để onHide bật lại đúng
                // theo nó.
                try {
                    webView.evaluateJavascript(
                        "window.DubLiveSetEnabled(false)", null
                    )
                } catch (_: Exception) {
                }
                // v1.0.9 — site fullscreen shows the LIVE video: the
                // delayed original audio and the voice hold must go
                // live too (restored on exit, see onHideCustomView).
                setServiceDelayEnabled(false)
                // v1.0.11 — the tap's DelayNode follows the picture:
                // live picture => live original audio (delay 0).
                if (tapMode) {
                    try {
                        webView.evaluateJavascript("window.DubLiveTapSetDelay(0)" /* seconds */, null)
                    } catch (_: Exception) {
                    }
                }
                (window.decorView as ViewGroup).addView(
                    view, ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                hudRow.visibility = if (dubbing) View.VISIBLE else View.GONE
                // v1.0.6 — fullscreen: the custom view is added to
                // decorView, ON TOP of the activity layout, so the delay
                // canvas stays behind in the page and the Android subtitle
                // + HUD (children of the activity layout) would be covered
                // — bringToFront() alone cannot help, it only reorders
                // inside their own parent. Move both overlays onto
                // decorView itself (subtitle at the bottom, HUD at the
                // top) so they stay visible over the fullscreen video,
                // and warn plainly that the video delay does NOT run in
                // fullscreen: the dub voice will lag the picture there.
                // (No canvas is drawn into fullscreen in this version.)
                subtitleSavedParent = moveOverlayToDecor(
                    subtitleView, android.view.Gravity.BOTTOM
                )
                // v1.0.7 — the whole HUD row (delay text + ±1s buttons)
                // moves together, so the manual buttons stay usable over
                // the web page's fullscreen too.
                hudSavedParent = moveOverlayToDecor(
                    hudRow, android.view.Gravity.TOP
                )
                subtitleView.bringToFront()
                hudRow.bringToFront()
                // v1.0.48 — the HUD status line (translation status)
                // travels with hudRow onto decorView; show it now
                // that statusRow is covered by the custom view.
                updateHudStatusView()
                Toast.makeText(
                    this@MainActivity,
                    "Xem toàn màn hình thì trễ hình không chạy, giọng dịch sẽ đi sau hình — xem ở chế độ thường để hình khớp giọng. Muốn hình khớp giọng ở màn hình lớn, bấm nút Phóng to của app thay vì nút toàn màn hình của trang web",
                    Toast.LENGTH_LONG
                ).show()
            }

            override fun onHideCustomView() {
                (window.decorView as ViewGroup).removeView(customView)
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                // v1.0.6 — put the overlays back where they belong.
                restoreOverlay(subtitleSavedParent, subtitleView)
                subtitleSavedParent = null
                restoreOverlay(hudSavedParent, hudRow)
                hudSavedParent = null
                // v1.0.48 — back in the normal layout: the HUD status
                // line is hidden again (statusRow shows it).
                updateHudStatusView()
                // v1.0.6 (bổ sung) — bật trễ hình TRỞ LẠI sau khi thoát
                // toàn màn hình, nhưng CHỈ khi user chưa tự tắt nó bằng
                // nút "Tắt trễ hình" (delayOn vẫn là lựa chọn của user,
                // không bị toàn màn hình làm lệch). Đồng bộ lại chữ nút
                // cho đúng trạng thái thật.
                try {
                    webView.evaluateJavascript(
                        "window.DubLiveSetEnabled($delayOn)", null
                    )
                } catch (_: Exception) {
                }
                // v1.0.9 — delay back on (if the user did not turn it
                // off): the delayed original audio and the voice hold
                // resume with it.
                setServiceDelayEnabled(delayOn)
                // v1.0.11 — the tap's DelayNode follows: back to D
                // (or 0 when the user turned the delay off).
                if (tapMode) {
                    val ms = if (delayOn) lastAppliedDelayMs else 0L
                    try {
                        webView.evaluateJavascript("window.DubLiveTapSetDelay(${ms / 1000.0})", null)
                    } catch (_: Exception) {
                    }
                }
                updateDelayButtons()
            }
        }

        findViewById<Button>(R.id.openButton).setOnClickListener { openUrl() }
        findViewById<Button>(R.id.startDubButton).setOnClickListener { startDub() }
        findViewById<Button>(R.id.stopDubButton).setOnClickListener { stopDub() }
        findViewById<Button>(R.id.micDubButton).setOnClickListener { startMicDub() }
        findViewById<Button>(R.id.liveErrorsButton).setOnClickListener { showLiveErrors() }
        findViewById<Button>(R.id.localFileButton).setOnClickListener {
            startActivity(Intent(this, LocalPlayerActivity::class.java))
        }
        findViewById<Button>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        delayToggleButton.setOnClickListener { toggleDelay() }
        fsDelayToggleButton.setOnClickListener { toggleDelay() }
        expandButton.setOnClickListener { enterAppFullscreen() }
        collapseButton.setOnClickListener { exitAppFullscreen() }
        // v1.0.48 — hide / restore the top bars.
        hideBarsButton.setOnClickListener { hideTopBars() }
        showBarsButton.setOnClickListener { showTopBars() }
        // v1.0.49 — floating "Chọn vùng" next to "☰ Hiện thanh".
        pickRegionFloatButton.setOnClickListener {
            // No-op unless the bars are actually hidden and no
            // fullscreen/picker is in the way (the row is only
            // visible in bars-hidden anyway; the guards make the
            // no-op explicit and survive a stale layout).
            if (!barsHidden || appFullscreen || customView != null || selectingRegion) return@setOnClickListener
            enterRegionSelect()
        }
        // v1.0.51 — floating "🔍 Tự tìm" next to "☰ Hiện thanh" /
        // "Chọn vùng" (same visibility + guards as the picker).
        autoDetectFloatButton.setOnClickListener {
            if (!barsHidden || appFullscreen || customView != null || selectingRegion) return@setOnClickListener
            requestAutoDetectRegion()
        }
        // v1.0.7 — manual delay nudge, normal screen and app fullscreen.
        delayMinusButton.setOnClickListener { adjustDelay(-1000L) }
        delayPlusButton.setOnClickListener { adjustDelay(1000L) }
        fsDelayMinusButton.setOnClickListener { adjustDelay(-1000L) }
        fsDelayPlusButton.setOnClickListener { adjustDelay(1000L) }
        // v1.0.5 — hide/show subtitles; the service keeps sending them,
        // the view just stays hidden while the flag is off.
        subtitleToggleButton.setOnClickListener {
            subtitlesVisible = !subtitlesVisible
            if (!subtitlesVisible) subtitleView.visibility = View.GONE
            subtitleToggleButton.setText(
                if (subtitlesVisible) R.string.subtitle_hide else R.string.subtitle_show
            )
        }
    }

    /** v1.0.6 — one delay toggle shared by the normal "Tắt trễ hình"
     * button and the fullscreen bar's copy; both labels stay in sync. */
    private fun toggleDelay() {
        delayOn = !delayOn
        webView.evaluateJavascript("window.DubLiveSetEnabled($delayOn)", null)
        // v1.0.9 — the service must follow: picture live => sound
        // live too (delayed original audio + voice hold both to 0),
        // or the sound would lag the live picture by D.
        setServiceDelayEnabled(delayOn)
        // v1.0.11 — the tap's DelayNode follows the same switch.
        if (tapMode) {
            val ms = if (delayOn) lastAppliedDelayMs else 0L
            try {
                webView.evaluateJavascript("window.DubLiveTapSetDelay(${ms / 1000.0})", null)
            } catch (_: Exception) {
            }
        }
        updateDelayButtons()
    }

    /**
     * v1.0.9 — tell the service the picture delay went on/off, so the
     * delayed original audio and the voice hold follow: when the
     * picture is live (delay off / site fullscreen), the sound must
     * be live too, or it would lag the live picture by D.
     */
    private fun setServiceDelayEnabled(enabled: Boolean) {
        try {
            val intent = Intent(this, DubbingService::class.java).apply {
                action = DubbingService.ACTION_SET_DELAY_ENABLED
                putExtra(DubbingService.EXTRA_ENABLED, enabled)
            }
            startService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "setServiceDelayEnabled failed", e)
        }
    }

    private fun updateDelayButtons() {
        val res = if (delayOn) R.string.delay_off else R.string.delay_on
        delayToggleButton.setText(res)
        fsDelayToggleButton.setText(res)
    }

    /**
     * v1.0.7 — push the Settings base delay ("Trễ hình cơ bản") into
     * the WebView canvas. Used on page load and when dubbing starts, so
     * the canvas never sits on a stale seed while the tracker is still
     * waiting for its first FIFO sample.
     * v1.0.36 — while a session runs, re-push the CURRENT delay
     * (lastAppliedDelayMs), not the seed: a page reload mid-session
     * used to reset the canvas to the 5 s seed while the tracker
     * kept its (larger) D, and the canvas only caught up on the
     * next D change. Before any session (and at startDub, where
     * lastAppliedDelayMs IS the seed) this is identical to before.
     */
    private fun applyBaseDelayToWebView() {
        val ms = if (dubbing) lastAppliedDelayMs
            else try { Prefs.baseDelayMs(this) } catch (_: Exception) { 5000L }
        lastAppliedDelayMs = ms
        hudView.text = "Trễ hình: %.1f s".format(ms / 1000.0)
        try {
            webView.evaluateJavascript("window.DubLiveSetDelay($ms)", null)
        } catch (_: Exception) {
        }
        // v1.0.11 — the same seed drives the tap's DelayNode, so the
        // delayed original audio matches the canvas from the start.
        if (tapMode) {
            try {
                webView.evaluateJavascript("window.DubLiveTapSetDelay(${ms / 1000.0})", null)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * v1.0.7 — manual delay nudge from the "Trễ −1s / +1s" buttons.
     * While dubbing: the service's tracker shifts its EMA by the delta
     * and broadcasts TYPE_HUD — the HUD branch forwards it to the
     * canvas, and later automatic samples keep EMA-ing from this manual
     * value instead of pulling it back. While NOT dubbing: nudge the
     * base seed itself (Settings "Trễ hình cơ bản") and apply it to the
     * canvas at once, so the next session starts from the tuned value.
     */
    private fun adjustDelay(deltaMs: Long) {
        if (dubbing) {
            try {
                val intent = Intent(this, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_ADJUST_DELAY
                    putExtra(DubbingService.EXTRA_DELAY_DELTA_MS, deltaMs)
                }
                startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "adjustDelay failed", e)
            }
        } else {
            val sec = ((Prefs.baseDelayMs(this) / 1000).toInt() +
                (deltaMs / 1000).toInt()).coerceIn(3, 20)
            Prefs.setBaseDelaySec(this, sec)
            val ms = sec * 1000L
            lastAppliedDelayMs = ms
            try {
                webView.evaluateJavascript("window.DubLiveSetDelay($ms)", null)
            } catch (_: Exception) {
            }
            if (tapMode) {
                try {
                    webView.evaluateJavascript("window.DubLiveTapSetDelay(${ms / 1000.0})", null)
                } catch (_: Exception) {
                }
            }
            hudView.text = "Trễ hình: %.1f s".format(ms / 1000.0)
            hudRow.visibility = View.VISIBLE
            Toast.makeText(this, getString(R.string.base_delay_set, sec), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * v1.0.6 — toàn màn hình CỦA APP ("Phóng to"). The web page's own
     * fullscreen button moves the <video> onto a native surface and
     * leaves the delay canvas behind in the page, so picture and dub
     * can NEVER match there — an Android WebView limit, not fixable by
     * drawing more. This mode instead hides only the app's chrome
     * (address bar, buttons, status, level meter); the WebView stays
     * in the page, so its delay canvas keeps running and the picture
     * stays in sync with the dub voice. Immersive sticky hides the
     * system status/navigation bars too.
     */
    private fun enterAppFullscreen() {
        if (appFullscreen || customView != null) return
        // v1.0.48 — bars-hidden and app fullscreen are two ways to
        // hide the same chrome: leaving bars-hidden first keeps
        // one source of truth (this also restores the rows, which
        // are hidden again below as fullscreen).
        if (barsHidden) showTopBars()
        // v1.0.45 — the picker STAYS open across fullscreen now: its
        // frame is re-derived from screen fractions after the new
        // layout (preserveRegionFrameAcrossLayout). v1.0.44 closed
        // it here (cancel, region lost) because the Done/Cancel bar
        // was thought hidden — it is not: it is a child of
        // videoFrame, which fills the screen in fullscreen, so it
        // stays visible and usable.
        if (selectingRegion) preserveRegionFrameAcrossLayout()
        appFullscreen = true
        urlRow.visibility = View.GONE
        dubRow.visibility = View.GONE
        hubPcRow.visibility = View.GONE
        ocrRegionRow.visibility = View.GONE
        fileRow.visibility = View.GONE
        micRow.visibility = View.GONE
        errorsRow.visibility = View.GONE
        statusRow.visibility = View.GONE
        // v1.0.48 — the volume hint is top chrome too: it stayed
        // visible above the video in app fullscreen until now.
        volumeHintView.visibility = View.GONE
        fullscreenBar.visibility = View.VISIBLE
        try { supportActionBar?.hide() } catch (_: Exception) { }
        applyImmersiveFlags()
        // v1.0.48 — the HUD status line (translation status) shows
        // now that statusRow is hidden.
        updateHudStatusView()
        // v1.0.45 — a region picked in the small window sits at a
        // different screen spot in fullscreen (the subtitle moves
        // with the video), so it may miss — warn, unless this entry
        // is the auto-enter for a fresh pick (the user is about to
        // re-pick) or a pick is already open.
        if (!regionSelectAutoFullscreen && !selectingRegion &&
            Prefs.ocrManualRectUse(this) && !Prefs.ocrManualRectFullscreen(this)
        ) {
            Toast.makeText(this, R.string.ocr_region_fs_enter_hint, Toast.LENGTH_LONG).show()
        }
        // v1.0.50 — re-measure with the settled window size (see
        // postTopChromeRelayout).
        postTopChromeRelayout()
    }

    /** v1.0.6 — leave the app's fullscreen: chrome comes back, the
     * video delay is untouched (it kept running the whole time). */
    private fun exitAppFullscreen() {
        if (!appFullscreen) return
        // v1.0.45 — keep the picker open across the change (frame
        // re-derived after the layout); the auto-enter flag dies
        // with the fullscreen it entered for.
        if (selectingRegion) preserveRegionFrameAcrossLayout()
        regionSelectAutoFullscreen = false
        regionSelectPendingFs = false
        appFullscreen = false
        urlRow.visibility = View.VISIBLE
        dubRow.visibility = View.VISIBLE
        updateHubPcRow()
        ocrRegionRow.visibility = View.VISIBLE
        fileRow.visibility = View.VISIBLE
        micRow.visibility = View.VISIBLE
        errorsRow.visibility = View.VISIBLE
        statusRow.visibility = View.VISIBLE
        // v1.0.48 — restore the volume hint hidden on entry.
        volumeHintView.visibility = View.VISIBLE
        fullscreenBar.visibility = View.GONE
        try { supportActionBar?.show() } catch (_: Exception) { }
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        // v1.0.45 — a region picked in fullscreen sits at a different
        // screen spot in the small window (the subtitle moves with
        // the video), so it may miss — warn once, so the user knows
        // to re-pick instead of wondering why subtitles stopped.
        // v1.0.49 — no hint when leaving fullscreen only to return
        // to bars-hidden: the video stays full-screen-sized there,
        // so the region still fits.
        if (!suppressFsExitHintOnce && Prefs.ocrManualRectUse(this) && Prefs.ocrManualRectFullscreen(this)) {
            Toast.makeText(this, R.string.ocr_region_fs_exit_hint, Toast.LENGTH_LONG).show()
        }
        suppressFsExitHintOnce = false
        updateHudStatusView()
        // v1.0.50 — re-measure with the settled window size (see
        // postTopChromeRelayout).
        postTopChromeRelayout()
    }

    /**
     * v1.0.48 — "Ẩn thanh trên": hide EVERY top control row (URL,
     * dub, region, file, mic, errors, status, volume hint) so the
     * WebView/video fills the screen — the subtitle is big and
     * the region frame is easy to draw. Only the video + the
     * Vietnamese subtitle overlay + the HUD stay, plus a small
     * floating "☰ Hiện thanh" button to bring the bars back.
     * MediaProjection / OCR / dubbing keep running — only Views
     * are hidden, the service is untouched. No-op in app
     * fullscreen (bars are already gone there), in site
     * fullscreen (its custom view covers the layout), or while
     * the region picker is open. The state is NOT saved in
     * Prefs: bars come back on every fresh start.
     */
    private fun hideTopBars() {
        if (barsHidden || appFullscreen || customView != null || selectingRegion) return
        barsHidden = true
        urlRow.visibility = View.GONE
        dubRow.visibility = View.GONE
        hubPcRow.visibility = View.GONE
        ocrRegionRow.visibility = View.GONE
        fileRow.visibility = View.GONE
        micRow.visibility = View.GONE
        errorsRow.visibility = View.GONE
        statusRow.visibility = View.GONE
        volumeHintView.visibility = View.GONE
        // v1.0.49 — the floating row ("☰ Hiện thanh" + "Chọn vùng"
        // side by side) comes up as one unit.
        floatingTopRow.visibility = View.VISIBLE
        floatingTopRow.bringToFront()
        applyImmersiveFlags()
        updateHudStatusView()
        // v1.0.50 — re-measure with the settled window size (see
        // postTopChromeRelayout).
        postTopChromeRelayout()
    }

    /** v1.0.48 — bring the top bars back (see hideTopBars). */
    private fun showTopBars() {
        if (!barsHidden) return
        barsHidden = false
        urlRow.visibility = View.VISIBLE
        dubRow.visibility = View.VISIBLE
        updateHubPcRow()
        ocrRegionRow.visibility = View.VISIBLE
        fileRow.visibility = View.VISIBLE
        micRow.visibility = View.VISIBLE
        errorsRow.visibility = View.VISIBLE
        statusRow.visibility = View.VISIBLE
        volumeHintView.visibility = View.VISIBLE
        // v1.0.49 — the floating row goes away as one unit.
        floatingTopRow.visibility = View.GONE
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        updateHudStatusView()
        // v1.0.50 — re-measure with the settled window size (see
        // postTopChromeRelayout).
        postTopChromeRelayout()
    }

    /**
     * v1.0.50 — layout guard for the top chrome (fileRow).
     *
     * The six fileRow buttons are `0dp` + `layout_weight="1"`, so
     * a layout pass that runs while the window is transiently
     * narrow measures them ~0 wide — and the collapsed row can
     * STICK: the buttons render as tall 1-character-wide vertical
     * pills instead of the normal horizontal pill row. No code
     * mutates fileRow's params or orientation (only visibility
     * toggles + text changes); the trigger is any state change
     * that re-lays the chrome while the window is mid-transition
     * — Hide/Show bars (immersive-flag change), app fullscreen
     * enter/exit, Start/Stop dubbing (screen-capture dialog on
     * Start, HUD/status churn on Stop). The params are correct,
     * only the measure is stale, so a deferred re-layout after
     * the transition settles restores the row.
     *
     * This listener detects the collapsed state directly (the row
     * is wide but a button is far narrower than its equal share)
     * and forces a deferred re-layout, bounded to 5 tries per
     * episode so it can never loop; the counter resets as soon
     * as the row measures healthy again.
     */
    private fun installTopChromeLayoutGuard() {
        fileRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            try {
                val rowW = fileRow.width
                if (rowW <= 0) {
                    topChromeRelayoutTries = 0
                    return@addOnLayoutChangeListener
                }
                // fileRow is declared as View — its children need
                // the ViewGroup view of it.
                val group = fileRow as? ViewGroup
                    ?: return@addOnLayoutChangeListener
                val count = group.childCount.coerceAtLeast(1)
                val expected =
                    (rowW - fileRow.paddingLeft - fileRow.paddingRight) / count
                // v1.0.53 — check EVERY button, not just the first:
                // a relayout mid-transition can leave some children
                // measured and others collapsed, and the first child
                // alone no longer proves the row is healthy.
                var collapsed = false
                var minW = Int.MAX_VALUE
                for (i in 0 until group.childCount) {
                    val w = group.getChildAt(i)?.width ?: 0
                    if (w > 0 && w < minW) minW = w
                    if (w > 0 && expected > 0 && w * 2 < expected) collapsed = true
                }
                if (collapsed) {
                    // Collapsed: a button at less than half its
                    // equal share (in a correct layout every button
                    // is exactly its share, within 1 px).
                    if (topChromeRelayoutTries < 5) {
                        topChromeRelayoutTries++
                        Log.w(TAG, "top chrome collapsed (min button ${if (minW == Int.MAX_VALUE) 0 else minW}px vs expected ${expected}px), re-layout #$topChromeRelayoutTries")
                        postTopChromeRelayout()
                        // v1.0.53 — the collapse often happens while
                        // a window transition is still settling, so
                        // one immediate relayout is not enough: post
                        // a second one after ~250 ms, when the window
                        // size is final.
                        postTopChromeRelayoutDelayed(250L)
                    }
                } else {
                    topChromeRelayoutTries = 0
                }
            } catch (_: Exception) {
            }
        }
    }

    /** v1.0.50 — force one deferred re-layout of the top chrome
     * after a state change (Hide/Show bars, app fullscreen,
     * Start/Stop dubbing). Posted, so it runs after the current
     * traversal and any window/inset transition settles,
     * re-measuring the weighted fileRow buttons with the final
     * window size. Harmless when the layout is already correct. */
    private fun postTopChromeRelayout() {
        try {
            fileRow.post {
                fileRow.requestLayout()
                // v1.0.53 — also re-layout the parent: the collapse
                // is a LinearLayout weight pass, and re-measuring
                // only the row can leave the parent's cached pass
                // in place.
                (fileRow.parent as? View)?.requestLayout()
            }
        } catch (_: Exception) {
        }
    }

    /** v1.0.53 — a second deferred re-layout, for when the
     * collapse happens mid window-transition (see the guard). */
    private fun postTopChromeRelayoutDelayed(delayMs: Long) {
        try {
            fileRow.postDelayed({
                fileRow.requestLayout()
                (fileRow.parent as? View)?.requestLayout()
            }, delayMs)
        } catch (_: Exception) {
        }
    }

    /**
     * v1.0.48 — mirror the translation status ("Đang dịch OCR…",
     * the OCR diag line, errors) into the HUD status line, which
     * lives INSIDE hudRow — so it follows hudRow into BOTH
     * fullscreen modes (it stays in videoFrame in app fullscreen
     * and moves to decorView in site fullscreen) while statusRow
     * is hidden. Shown only while a session is running in a
     * fullscreen mode (app fullscreen, site fullscreen, or bars
     * hidden); in the normal layout statusRow already shows it.
     * The activity's `dubbing` flag is lost on recreation, so the
     * service (DubbingService.isRunning) is the source of truth.
     */
    private fun updateHudStatusView() {
        val running = dubbing || DubbingService.isRunning
        val inFs = appFullscreen || customView != null || barsHidden
        val text = try {
            statusView.text.toString()
                .removePrefix("Trạng thái: ").trim()
        } catch (_: Exception) { "" }
        try {
            hudStatusView.text = text
            hudStatusView.visibility =
                if (running && inFs && text.isNotBlank()) View.VISIBLE else View.GONE
        } catch (_: Exception) { }
    }

    /**
     * v1.0.44 — manual subtitle-region picker ("Chọn vùng phụ đề").
     *
     * The user draws a rectangle around the exact subtitle line
     * while the video plays; OCR then crops ONLY that rectangle
     * (band + adaptive lock bypassed, see OcrCapture). The frame
     * is a plain View drawn INSIDE the app on top of the WebView —
     * no SYSTEM_ALERT_WINDOW permission, no overlay service.
     *
     * Works any time (video playing or not, dubbing or not): the
     * region is saved to Prefs immediately on "Xong" and, when a
     * session is running, pushed to the live capture at once
     * (ACTION_OCR_MANUAL_RECT) so the effect is visible without
     * restarting. "Hủy" keeps the previously saved region.
     *
     * The initial frame: the saved manual region when one exists
     * (the user is adjusting it), else the current automatic band
     * (70..85% of the <video> rect when known, else of the
     * WebView) so the frame already sits near the subtitle line.
     *
     * v1.0.45 — pick in FULLSCREEN. In the normal layout the video
     * is a small strip at the bottom (the subtitle line is ~30 px
     * tall), so the frame can never be drawn precisely there — the
     * user thought it wrapped the line and it did not (22:29).
     * Tapping "Chọn vùng phụ đề" now enters the app's fullscreen
     * FIRST (the video + subtitle grow to fill the screen) and
     * shows the picker over the big picture; the button in the
     * fullscreen bar does the same when already fullscreen. A site
     * fullscreen (the web page's own button) is left first — its
     * custom view sits on decorView above this layout, so the
     * picker would be hidden behind it.
     */
    private fun enterRegionSelect() {
        // v1.0.53 — defence in depth for the Hub PC lock: the
        // buttons are disabled, but never trust a tap to reach
        // here anyway (e.g. a stale click queued before the mode
        // changed). Hub PC does ASR, not OCR — region picking
        // has no meaning there.
        if (Prefs.hubPcModeEnabled(this)) {
            Toast.makeText(this, "Chế độ Hub PC dùng nhận diện giọng nói, không cần chọn vùng phụ đề", Toast.LENGTH_SHORT).show()
            return
        }
        if (selectingRegion || regionSelectPendingFs) return
        // v1.0.49 — remember a pick started from bars-hidden so
        // "Xong"/"Hủy" can return there (leave the auto-entered
        // fullscreen, re-hide the bars) instead of staying in
        // fullscreen.
        regionSelectFromBarsHidden = barsHidden
        // A site fullscreen puts its custom view on decorView above
        // this layout — leave it first and use the app's fullscreen
        // instead (the delay canvas keeps running there, unlike
        // site fullscreen).
        if (customView != null) {
            try { customViewCallback?.onCustomViewHidden() } catch (_: Exception) { }
        }
        if (!appFullscreen) {
            regionSelectAutoFullscreen = true
            regionSelectPendingFs = true
            // The initial frame must be computed against the
            // FULLSCREEN layout; the video rect from the small
            // layout is stale the moment the page reflows, so drop
            // it — the picker starts from the fullscreen frame's
            // own 70..85% band instead (TapJs re-reports the fresh
            // video rect right after).
            lastVideoRectSent = null
            enterAppFullscreen()
            // The layout has not settled yet (videoFrame still has
            // its old size): show the picker after the next layout
            // pass, or the frame is measured against the small frame.
            runAfterNextLayout {
                if (!regionSelectPendingFs || !appFullscreen || selectingRegion) {
                    regionSelectPendingFs = false
                    if (!appFullscreen) regionSelectAutoFullscreen = false
                    return@runAfterNextLayout
                }
                regionSelectPendingFs = false
                enterRegionSelectInner()
            }
            return
        }
        regionSelectAutoFullscreen = false
        enterRegionSelectInner()
    }

    /** The picker itself (see [enterRegionSelect]): hide the
     * subtitle overlay (it would cover the line being framed),
     * open the frame at the saved region / the automatic band,
     * and show it. Runs only once the layout it measures has
     * settled (fullscreen or not). */
    private fun enterRegionSelectInner() {
        if (selectingRegion) return
        selectingRegion = true
        // The app's own Vietnamese overlay sits at the bottom of
        // the frame and would cover the subtitle line while the
        // user frames it — hide it; the next subtitle broadcast
        // re-shows it (see dubReceiver TYPE_SUBTITLE).
        subtitleView.visibility = View.GONE
        val frameW = videoFrame.width.toFloat()
        val frameH = videoFrame.height.toFloat()
        val initial = when {
            frameW <= 0f || frameH <= 0f -> null
            Prefs.ocrManualRect(this) != null ->
                screenFractionsToFrameRect(Prefs.ocrManualRect(this)!!)
            lastVideoRectSent != null -> {
                // Automatic band: 70..85% of the <video> rect,
                // 3% side inset — the same band OCR uses now.
                val v = screenFractionsToFrameRect(lastVideoRectSent!!)
                RectF(
                    v.left + v.width() * 0.03f,
                    v.top + v.height() * 0.70f,
                    v.right - v.width() * 0.03f,
                    v.top + v.height() * 0.85f
                )
            }
            else -> RectF(frameW * 0.03f, frameH * 0.70f, frameW * 0.97f, frameH * 0.85f)
        }
        if (initial != null) regionSelectView.setRect(initial)
        regionSelectView.visibility = View.VISIBLE
        regionSelectView.bringToFront()
        regionSelectBar.visibility = View.VISIBLE
        regionSelectBar.bringToFront()
    }

    /** v1.0.45 — run [action] once, right after the next layout
     * pass (videoFrame resized by a fullscreen change). A one-shot
     * global-layout listener fires promptly; a 600 ms posted
     * fallback covers the case where no layout happens at all
     * (so the picker can never get stuck waiting). */
    private fun runAfterNextLayout(action: () -> Unit) {
        var done = false
        val runOnce = {
            if (!done) {
                done = true
                action()
            }
        }
        try {
            val vto = videoFrame.viewTreeObserver
            if (vto.isAlive) {
                val listener = object : ViewTreeObserver.OnGlobalLayoutListener {
                    override fun onGlobalLayout() {
                        try { videoFrame.viewTreeObserver.removeOnGlobalLayoutListener(this) } catch (_: Exception) { }
                        runOnce()
                    }
                }
                vto.addOnGlobalLayoutListener(listener)
            }
        } catch (_: Exception) { }
        videoFrame.postDelayed({ runOnce() }, 600)
    }

    /** v1.0.45 — the picker stays open across a fullscreen change:
     * the frame is in videoFrame-local pixels and videoFrame
     * resizes, so capture it as screen fractions (old geometry)
     * and re-apply it after the new layout settles. Without this
     * the old pixel rect would be re-clamped onto the new size
     * and land in the wrong place. */
    private fun preserveRegionFrameAcrossLayout() {
        if (!selectingRegion) return
        val fractions = try {
            regionSelectView.getRect()?.let { frameRectToScreenFractions(it) }
        } catch (_: Exception) { null } ?: return
        runAfterNextLayout {
            if (!selectingRegion) return@runAfterNextLayout
            try { regionSelectView.setRect(screenFractionsToFrameRect(fractions)) } catch (_: Exception) { }
        }
    }

    /** v1.0.44 — leave region selection. When [save] is true the
     * drawn frame is stored in Prefs (screen fractions) and pushed
     * to the live capture; when false the previous region is kept
     * untouched.
     * v1.0.45 — saving also records whether the region was picked
     * in fullscreen (Prefs) and says WHAT was saved (screen
     * percentages), so the user can see the frame really landed
     * where the subtitle is. Saving keeps fullscreen (the region
     * is only exact in the mode it was picked in, and the user
     * picked it big to watch it big); cancelling a pick that
     * auto-entered fullscreen leaves fullscreen again. */
    private fun exitRegionSelect(save: Boolean) {
        if (!selectingRegion) return
        selectingRegion = false
        regionSelectView.visibility = View.GONE
        regionSelectBar.visibility = View.GONE
        val wasAutoFs = regionSelectAutoFullscreen
        regionSelectAutoFullscreen = false
        regionSelectPendingFs = false
        if (save) {
            val rect = regionSelectView.getRect()
            val fractions = rect?.let { frameRectToScreenFractions(it) }
            if (fractions != null) {
                Prefs.setOcrManualRect(this, fractions)
                Prefs.setOcrManualRectFullscreen(this, appFullscreen)
                sendManualRectToService(fractions)
                val xl = (fractions[0] * 100).toInt()
                val xr = (fractions[2] * 100).toInt()
                val yt = (fractions[1] * 100).toInt()
                val yb = (fractions[3] * 100).toInt()
                Toast.makeText(
                    this,
                    getString(R.string.ocr_region_saved_fs, xl, xr, yt, yb),
                    Toast.LENGTH_SHORT
                ).show()
            }
            // v1.0.49 — a pick started from bars-hidden returns
            // there: leave the auto-entered fullscreen and re-hide
            // the bars (the video stays full-screen-sized, so the
            // region still fits — no fs-exit hint).
            if (wasAutoFs && regionSelectFromBarsHidden) {
                suppressFsExitHintOnce = true
                exitAppFullscreen()
                hideTopBars()
            }
        } else if (wasAutoFs && appFullscreen) {
            // Cancelled a pick that auto-entered fullscreen: go back
            // to where the user was (the region is unchanged).
            if (regionSelectFromBarsHidden) suppressFsExitHintOnce = true
            exitAppFullscreen()
            if (regionSelectFromBarsHidden) hideTopBars()
        }
        regionSelectFromBarsHidden = false
        updateOcrRegionStatus()
    }

    /** v1.0.51 — "🔍 Tự tìm phụ đề": ask the service to find the
     * subtitle band on the current frame (see
     * DubbingService.onOcrAutoDetect). The result comes back as a
     * TYPE_OCR_REGION_FOUND broadcast; the three buttons stay disabled
     * until then (or the 20 s safety timeout, in case the broadcast
     * is ever lost). No-op while the region picker is open or while
     * a detection is already running. When the service is not alive
     * at all the intent is not sent (no idle service is started for
     * it) — the user is told to start dubbing first. */
    private fun requestAutoDetectRegion() {
        // v1.0.53 — defence in depth for the Hub PC lock (see
        // enterRegionSelect): auto-detect is an OCR feature.
        if (Prefs.hubPcModeEnabled(this)) {
            Toast.makeText(this, "Chế độ Hub PC dùng nhận diện giọng nói, không cần tìm vùng phụ đề", Toast.LENGTH_SHORT).show()
            return
        }
        if (autoDetecting || selectingRegion) return
        if (!dubbing && !DubbingService.isRunning) {
            Toast.makeText(this, R.string.ocr_auto_detect_no_session, Toast.LENGTH_LONG).show()
            return
        }
        autoDetecting = true
        updateAutoDetectButtons()
        statusView.text = getString(R.string.ocr_auto_detect_searching)
        updateHudStatusView()
        try {
            val intent = Intent(this, DubbingService::class.java).apply {
                action = DubbingService.ACTION_OCR_AUTO_DETECT
                putExtra(DubbingService.EXTRA_OCR_MANUAL_FS, appFullscreen)
            }
            startService(intent)
        } catch (_: Exception) {
            autoDetecting = false
            updateAutoDetectButtons()
        }
        // Safety net: if the result broadcast is ever lost, re-enable
        // the buttons (the flag check makes this a no-op when the
        // result already arrived).
        statusView.postDelayed({
            if (autoDetecting) { autoDetecting = false; updateAutoDetectButtons() }
        }, 20_000L)
    }

    /** v1.0.51 — enable/disable the three auto-detect buttons together. */
    private fun updateAutoDetectButtons() {
        val enabled = !autoDetecting
        autoDetectRegionButton.isEnabled = enabled
        autoDetectFloatButton.isEnabled = enabled
        fsAutoDetectButton.isEnabled = enabled
        // v1.0.53 — the lines above must never re-enable a button
        // the Hub PC lock disabled: re-apply the lock here.
        updateOcrControlsForHubPc()
    }

    /** v1.0.44 — push the hand-picked region to the running service
     * (or clear it: null). No-op when nothing is dubbing — the
     * next session reads the saved region from Prefs at startDub.
     * v1.0.45 — the "nothing is dubbing" test used this activity's
     * `dubbing` flag, which is lost when the activity is recreated
     * (the receiver only clears it on STOPPED, never sets it on
     * RUNNING) — so a pick after a recreation saved to Prefs but
     * silently did nothing live. The service is the source of
     * truth now (DubbingService.isRunning, set in its onCreate /
     * onDestroy); the service itself still ignores the intent
     * unless a session is capturing (onOcrManualRect guards on
     * capturing + ocrMode). When the service is not alive at all
     * the intent is not sent — the region is in Prefs for the
     * next session, and no idle service is started for it. */
    private fun sendManualRectToService(rect: FloatArray?) {
        if (!dubbing && !DubbingService.isRunning) return
        try {
            val intent = Intent(this, DubbingService::class.java).apply {
                action = DubbingService.ACTION_OCR_MANUAL_RECT
                if (rect != null) putExtra(DubbingService.EXTRA_OCR_MANUAL_RECT, rect)
            }
            startService(intent)
        } catch (_: Exception) { }
    }

    /** v1.0.44 — the status line under "Chọn vùng phụ đề": which
     * region OCR is using right now (hand-picked or automatic).
     * Refreshed in onCreate, onResume and after every pick/clear
     * (the user may have changed it in Settings). */
    private fun updateOcrRegionStatus() {
        ocrRegionStatus.text = if (Prefs.ocrManualRectUse(this)) {
            getString(R.string.ocr_region_manual)
        } else {
            getString(R.string.ocr_region_auto)
        }
    }

    /** v1.0.52 — Hub PC mode indicator row: visible only when Hub
     * PC mode is on (and the top bars are showing — fullscreen /
     * bars-hidden hide it like the other rows). Shows the mode +
     * the hub URL the phone will send audio to. Refreshed in
     * onCreate, onResume and when the bars come back (the mode
     * may have been changed in Settings). */
    private fun updateHubPcRow() {
        val on = Prefs.hubPcModeEnabled(this)
        hubPcRow.visibility =
            if (on && !appFullscreen && !barsHidden) View.VISIBLE else View.GONE
        if (on) hubPcStatus.text = getString(R.string.hub_pc_mode_on, Prefs.hubPcUrl(this))
        // v1.0.53 — the Hub PC row appears/disappears above
        // fileRow: re-measure the top chrome (its collapse is the
        // v1.0.52 regression) and lock/unlock the OCR controls.
        postTopChromeRelayout()
        updateOcrControlsForHubPc()
    }

    /** v1.0.53 — Hub PC locks every OCR-only control: the hub
     * does ASR, so region picking / auto-detect are meaningless
     * there and only confuse. A REAL lock: setEnabled(false)
     * (not just greyed text) + alpha 0.4, so the buttons cannot
     * be tapped. Called from updateHubPcRow (mode changed /
     * activity resumed / bars toggled) and updateAutoDetectButtons
     * (the auto-detect enable state must never re-enable a locked
     * button). Unlocks again when Hub PC is off.
     *
     * Locked while Hub PC is on (7 controls):
     * - main screen: "Chọn vùng phụ đề", "🔍 Tự tìm phụ đề",
     *   the "Vùng phụ đề: …" status line (greyed; a TextView,
     *   not tappable anyway);
     * - floating row (bars hidden): "Chọn vùng", "🔍 Tự tìm";
     * - fullscreen bar: "Chọn vùng phụ đề", "🔍 Tự tìm".
     * The OCR checkboxes in Settings were already disabled in
     * Hub PC mode (v1.0.52) — see updateModeExclusivity. */
    private fun updateOcrControlsForHubPc() {
        val hubOn = Prefs.hubPcModeEnabled(this)
        val lockedAlpha = 0.4f
        val normalAlpha = 1.0f
        // Main screen: "Chọn vùng phụ đề" + "🔍 Tự tìm phụ đề"
        // + the "Vùng phụ đề: …" status line.
        ocrRegionButton.isEnabled = !hubOn
        ocrRegionButton.alpha = if (hubOn) lockedAlpha else normalAlpha
        autoDetectRegionButton.isEnabled = !hubOn && !autoDetecting
        autoDetectRegionButton.alpha = if (hubOn) lockedAlpha else normalAlpha
        ocrRegionStatus.alpha = if (hubOn) lockedAlpha else normalAlpha
        // Floating row (bars hidden): "Chọn vùng" + "🔍 Tự tìm".
        pickRegionFloatButton.isEnabled = !hubOn
        pickRegionFloatButton.alpha = if (hubOn) lockedAlpha else normalAlpha
        autoDetectFloatButton.isEnabled = !hubOn && !autoDetecting
        autoDetectFloatButton.alpha = if (hubOn) lockedAlpha else normalAlpha
        // Fullscreen bar: "Chọn vùng phụ đề" + "🔍 Tự tìm".
        // (fsRegionButton has no field — it was wired inline in
        // onCreate — so look it up here.)
        findViewById<Button>(R.id.fsRegionButton).let { b ->
            b.isEnabled = !hubOn
            b.alpha = if (hubOn) lockedAlpha else normalAlpha
        }
        fsAutoDetectButton.isEnabled = !hubOn && !autoDetecting
        fsAutoDetectButton.alpha = if (hubOn) lockedAlpha else normalAlpha
    }

    /** v1.0.44 — screen fractions (0..1 of the display) -> pixels
     * inside the video FrameLayout (the RegionSelectView's own
     * coordinate space). */
    private fun screenFractionsToFrameRect(f: FloatArray): RectF {
        val dm = resources.displayMetrics
        val loc = IntArray(2)
        videoFrame.getLocationOnScreen(loc)
        return RectF(
            f[0] * dm.widthPixels - loc[0],
            f[1] * dm.heightPixels - loc[1],
            f[2] * dm.widthPixels - loc[0],
            f[3] * dm.heightPixels - loc[1]
        )
    }

    /** v1.0.44 — pixels inside the video FrameLayout -> screen
     * fractions (0..1 of the display). The MediaProjection capture
     * is the full screen, so screen fractions map straight onto
     * the captured frame. */
    private fun frameRectToScreenFractions(r: RectF): FloatArray {
        val dm = resources.displayMetrics
        val loc = IntArray(2)
        videoFrame.getLocationOnScreen(loc)
        return floatArrayOf(
            ((loc[0] + r.left) / dm.widthPixels).coerceIn(0f, 1f),
            ((loc[1] + r.top) / dm.heightPixels).coerceIn(0f, 1f),
            ((loc[0] + r.right) / dm.widthPixels).coerceIn(0f, 1f),
            ((loc[1] + r.bottom) / dm.heightPixels).coerceIn(0f, 1f)
        )
    }

    private fun applyImmersiveFlags() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            )
    }

    private fun openUrl() {
        var url = urlInput.text.toString().trim()
        if (url.isEmpty()) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
        webView.loadUrl(url)
    }

    private fun hasRecordAudio(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    /** RECORD_AUDIO is mandatory; POST_NOTIFICATIONS (Android 13+) is best-effort. */
    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    /**
     * v1.0.11 — tap-first start: NO screen-capture dialog. The service
     * starts in TAP_WEB mode (the film sound comes from the page, the
     * dub voice plays on the MEDIA stream — loud, no echo because no
     * capture runs). If the page blocks the tap (CORS/DRM), the service
     * broadcasts TYPE_NEED_PROJECTION and this activity launches the
     * capture dialog as a fallback (see projectionLauncher).
     * RECORD_AUDIO is still requested first: the mic fallback needs it.
     */
    private fun startDub() {
        if (Prefs.geminiKeys(this).isEmpty()) {
            Toast.makeText(this, R.string.need_key_first, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        if (dubbing) return
        if (!hasRecordAudio()) {
            pendingMicAfterPermission = false
            permissionLauncher.launch(requiredPermissions())
            return
        }
        // v1.0.39 — OCR mode needs a MediaProjection token for the
        // frame feed, so the screen-capture dialog comes FIRST
        // (the share tip's "share the entire screen, not a single
        // app" matters for OCR too — a single-app share of DubLive
        // would show the app UI, not the video). The dialog result
        // starts the tap session carrying the token (see
        // projectionLauncher, ocrProjectionPending).
        if (Prefs.ocrModeEnabled(this)) {
            ocrProjectionPending = true
            showShareTipThenProjection()
            return
        }
        startTapDub()
    }

    /** v1.0.11 — start the service in WebAudio-tap mode. */
    private fun startTapDub() {
        val intent = Intent(this, DubbingService::class.java).apply {
            action = DubbingService.ACTION_START_TAP
        }
        startTapDubInternal(intent)
    }

    /** v1.0.39 — start the tap session with an already-built intent
     * (plain tap, or tap + MediaProjection token + WebView rect for
     * OCR mode). The UI bookkeeping is identical either way. */
    private fun startTapDubInternal(intent: Intent) {
        try {
            startForegroundService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "startForegroundService (tap) failed, retrying with startService", e)
            try {
                startService(intent)
            } catch (e2: Exception) {
                Log.e(TAG, "startService (tap) also failed", e2)
                Toast.makeText(this, R.string.service_failed, Toast.LENGTH_LONG).show()
                return
            }
        }
        dubbing = true
        tapMode = true
        tapActive = false
        pendingTapStart = true
        // v1.0.43 — a new session re-reports the <video> rect even
        // if it is identical to the last session's.
        lastVideoRectSent = null
        lastAudioRouteLabel = ""
        currentAudioMode = DubbingService.AUDIO_MODE_MEDIA
        // v1.0.38 — arm the in-page subtitle reader when subtitle
        // mode is on (the service gates on the same Prefs value, so
        // the two agree; the flag is cleared in stopDub).
        try {
            val subOn = Prefs.subtitleModeEnabled(this)
            webView.evaluateJavascript("window.__dubLiveSubActive = $subOn;", null)
        } catch (_: Exception) {
        }
        updateVolumeHint()
        statusView.text = "Trạng thái: Đang thử lấy tiếng trong trang…"
        updateHudStatusView() // v1.0.48 — show the status in the HUD if already fullscreen.
        levelBar.progress = 0
        levelValue.text = "0"
        // Full volume at start (see startMicService): the service ducks
        // the tap gain only after the first dubbed speech plays.
        setOriginalVolume(1.0f)
        hudRow.visibility = View.VISIBLE
        // Push the base-delay seed into the canvas AND the tap now, so
        // the picture and the delayed original audio wait the right
        // amount from the first second.
        applyBaseDelayToWebView()
        // v1.0.50 — a Start state change re-lays the chrome;
        // re-measure with the settled window size (see
        // postTopChromeRelayout).
        postTopChromeRelayout()
    }

    /** v1.0.43 — the last <video> rect forwarded to the service
     * (screen fractions). Reset on every tap-session start so a
     * new session re-reports even an unchanged rect. */
    private var lastVideoRectSent: FloatArray? = null

    /** v1.0.43 — convert a rect in WebView-viewport fractions
     * (0..1, from TapJs getBoundingClientRect / innerWidth) to
     * screen fractions, using the WebView's on-screen rect (same
     * math as [webViewRectFractions]). Returns null when the
     * WebView is not laid out yet. */
    private fun videoRectScreenFractions(l: Float, t: Float, r: Float, b: Float): FloatArray? {
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat()
        val sh = dm.heightPixels.toFloat()
        if (sw <= 0f || sh <= 0f) return null
        return try {
            val loc = IntArray(2)
            webView.getLocationOnScreen(loc)
            val w = webView.width.toFloat()
            val h = webView.height.toFloat()
            if (w <= 0f || h <= 0f) return null
            floatArrayOf(
                ((loc[0] + l * w) / sw).coerceIn(0f, 1f),
                ((loc[1] + t * h) / sh).coerceIn(0f, 1f),
                ((loc[0] + r * w) / sw).coerceIn(0f, 1f),
                ((loc[1] + b * h) / sh).coerceIn(0f, 1f)
            )
        } catch (_: Exception) {
            null
        }
    }

    /** v1.0.39 — the WebView rect as fractions of the screen
     * (left, top, right, bottom, 0..1), for the OCR subtitle-band
     * crop (OcrCapture). The WebView is full-screen in the normal
     * layout, so this is usually ~[0, 0, 1, 1]; measured live so a
     * layout change (keyboard, split-screen) still crops right.
     * Falls back to the full screen when the WebView is not laid
     * out yet. */
    private fun webViewRectFractions(): FloatArray {
        val dm = resources.displayMetrics
        val sw = dm.widthPixels.toFloat()
        val sh = dm.heightPixels.toFloat()
        if (sw <= 0f || sh <= 0f) return floatArrayOf(0f, 0f, 1f, 1f)
        return try {
            val loc = IntArray(2)
            webView.getLocationOnScreen(loc)
            val w = webView.width.toFloat()
            val h = webView.height.toFloat()
            if (w <= 0f || h <= 0f) return floatArrayOf(0f, 0f, 1f, 1f)
            floatArrayOf(
                (loc[0] / sw).coerceIn(0f, 1f),
                (loc[1] / sh).coerceIn(0f, 1f),
                ((loc[0] + w) / sw).coerceIn(0f, 1f),
                ((loc[1] + h) / sh).coerceIn(0f, 1f)
            )
        } catch (_: Exception) {
            floatArrayOf(0f, 0f, 1f, 1f)
        }
    }

    /** Mic mode: no screen-capture dialog, no MediaProjection token. */
    private fun startMicDub() {
        if (Prefs.geminiKeys(this).isEmpty()) {
            Toast.makeText(this, R.string.need_key_first, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        if (dubbing) return
        if (!hasRecordAudio()) {
            pendingMicAfterPermission = true
            permissionLauncher.launch(requiredPermissions())
            return
        }
        startMicService()
        Toast.makeText(this, R.string.mic_hint, Toast.LENGTH_LONG).show()
    }

    private fun startMicService() {
        val intent = Intent(this, DubbingService::class.java).apply {
            action = DubbingService.ACTION_START_MIC
        }
        try {
            startForegroundService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "startForegroundService (mic) failed, retrying with startService", e)
            try {
                startService(intent)
            } catch (e2: Exception) {
                Log.e(TAG, "startService (mic) also failed", e2)
                Toast.makeText(this, R.string.service_failed, Toast.LENGTH_LONG).show()
                return
            }
        }
        dubbing = true
        currentAudioMode = DubbingService.AUDIO_MODE_CALL
        updateVolumeHint()
        statusView.text = "Trạng thái: Đang nối Gemini Live…"
        updateHudStatusView() // v1.0.48 — show the status in the HUD if already fullscreen.
        levelBar.progress = 0
        levelValue.text = "0"
        // v1.0.2: keep the original at FULL volume at start. The old code
        // ducked it to 15% here, which starved the VAD (the capture
        // records the ducked sound). The service ducks it only after the
        // first dubbed speech actually plays.
        setOriginalVolume(1.0f)
        hudRow.visibility = View.VISIBLE
        // v1.0.7 — push the base-delay seed into the canvas now, so the
        // picture waits the right amount from the first second instead
        // of sitting on the page-load seed until the first sample.
        applyBaseDelayToWebView()
    }

    /**
     * Android 16 (and OriginOS) defaults the capture scope to "share a single
     * app". There is no API to force whole-screen sharing, so tell the user
     * in words first — once only, remembered in Prefs.
     */
    private fun showShareTipThenProjection() {
        if (Prefs.shareTipShown(this)) {
            launchProjection()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.share_tip_title)
            .setMessage(R.string.share_tip_message)
            .setPositiveButton(R.string.share_tip_ok) { _, _ ->
                Prefs.setShareTipShown(this)
                launchProjection()
            }
            .setNegativeButton(R.string.share_tip_cancel, null)
            .setCancelable(true)
            .show()
    }

    private fun launchProjection() {
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mgr.createScreenCaptureIntent())
        } catch (e: Exception) {
            Log.e(TAG, "Could not launch screen-capture intent", e)
            Toast.makeText(this, R.string.start_failed, Toast.LENGTH_LONG).show()
            startMicService()
        }
    }

    /**
     * On Android 16 the projection result can arrive while this activity is
     * not resumed yet, so startForegroundService() may throw
     * ForegroundServiceStartNotAllowedException even though the user just
     * granted capture. Retry once after a short delay; if that also fails,
     * fall back to mic mode instead of crashing.
     */
    private fun startProjectionService(intent: Intent, isRetry: Boolean) {
        try {
            startForegroundService(intent)
            dubbing = true
            currentAudioMode = DubbingService.AUDIO_MODE_CALL
            updateVolumeHint()
            statusView.text = "Trạng thái: Đang nối Gemini Live…"
            updateHudStatusView() // v1.0.48 — show the status in the HUD if already fullscreen.
            levelBar.progress = 0
            levelValue.text = "0"
            // v1.0.2: full volume at start (see startMicService).
            setOriginalVolume(1.0f)
            hudRow.visibility = View.VISIBLE
            // v1.0.7 — push the base-delay seed into the canvas now.
            applyBaseDelayToWebView()
        } catch (e: Exception) {
            Log.w(TAG, "startForegroundService (projection) failed, retry=$isRetry", e)
            if (!isRetry) {
                uiHandler.postDelayed({ startProjectionService(intent, isRetry = true) }, 600)
            } else {
                Toast.makeText(this, R.string.start_failed, Toast.LENGTH_LONG).show()
                startMicService()
            }
        }
    }

    private fun stopDub() {
        try {
            val intent = Intent(this, DubbingService::class.java).apply {
                action = DubbingService.ACTION_STOP
            }
            startService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "stopDub failed", e)
        }
        dubbing = false
        pendingTapStart = false
        fallbackPending = false
        ocrProjectionPending = false
        // v1.0.11 — bypass the tap delay so the video's own audio
        // returns to normal at once (the service also stops, but the
        // page side must be told directly).
        if (tapMode) {
            try {
                webView.evaluateJavascript("window.DubLiveTapStop()", null)
            } catch (_: Exception) {
            }
            // v1.0.38 — disarm the in-page subtitle reader.
            try {
                webView.evaluateJavascript("window.__dubLiveSubActive = false;", null)
            } catch (_: Exception) {
            }
            tapMode = false
            tapActive = false
        }
        currentAudioMode = ""
        lastAudioRouteLabel = ""
        updateVolumeHint()
        // v1.0.50 — a Start/Stop state change re-lays the chrome;
        // re-measure with the settled window size (see
        // postTopChromeRelayout).
        postTopChromeRelayout()
    }

    /**
     * v1.0.4 — "Xem lỗi Live": a scrollable dialog with the full history
     * (up to 8 errors: time, model, key number, full message). The user
     * screenshots this instead of the one-line status, so the FIRST error
     * (usually translate-preview key 1) is visible instead of only the
     * last one. Works even when the service is not running — the last
     * received history stays on screen.
     */
    private fun showLiveErrors() {
        // v1.0.10 — the delay diagnostics ride along: the same
        // numbers as under the HUD delay number, so a screenshot of
        // this dialog shows whether the delay is actually updating.
        val diagPart = if (lastDiagText.isBlank()) {
            ""
        } else {
            "\n\n— Chẩn đoán trễ —\n$lastDiagText"
        }
        val textView = TextView(this).apply {
            text = if (liveErrorHistoryText.isBlank()) {
                getString(R.string.live_errors_empty) + diagPart
            } else {
                liveErrorHistoryText + diagPart
            }
            setPadding(32, 24, 32, 24)
            textSize = 13f
        }
        val scroll = android.widget.ScrollView(this).apply {
            addView(textView)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.live_errors_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * v1.0.6 — move an overlay (subtitle / HUD) from the activity layout
     * onto decorView so it renders above a fullscreen custom view, which
     * lives on decorView itself. Returns the saved parent/index/params
     * for restoreOverlay(), or null when the view has no parent.
     */
    private fun moveOverlayToDecor(
        view: View, gravity: Int
    ): Triple<ViewGroup, Int, ViewGroup.LayoutParams>? {
        val parent = view.parent as? ViewGroup ?: return null
        val index = parent.indexOfChild(view)
        val params = view.layoutParams
        parent.removeView(view)
        val decor = window.decorView as ViewGroup
        val margin = (16 * resources.displayMetrics.density).toInt()
        val lp = android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            gravity
        ).apply { setMargins(margin, margin, margin, margin) }
        decor.addView(view, lp)
        return Triple(parent, index, params)
    }

    /** v1.0.6 — put an overlay moved by moveOverlayToDecor back. */
    private fun restoreOverlay(
        saved: Triple<ViewGroup, Int, ViewGroup.LayoutParams>?, view: View
    ) {
        if (saved == null) return
        (view.parent as? ViewGroup)?.removeView(view)
        try {
            saved.first.addView(view, saved.second, saved.third)
        } catch (_: Exception) {
            try { saved.first.addView(view) } catch (_: Exception) { }
        }
    }

    /**
     * v1.0.11 — duck the original audio. In tap mode the sound the user
     * hears comes from the tap's DelayNode, so the duck drives its gain
     * (DubLiveTapSetDuck); in capture mode it comes from the canvas
     * (DubLiveSetVolume) as before. The service's duck ticker sends
     * TYPE_DUCK in both modes — this is where the path splits.
     */
    private fun setOriginalVolume(vol: Float) {
        try {
            if (tapMode) {
                webView.evaluateJavascript("window.DubLiveTapSetDuck($vol)", null)
            } else {
                webView.evaluateJavascript("window.DubLiveSetVolume($vol)", null)
            }
        } catch (_: Exception) {
        }
    }

    override fun onResume() {
        super.onResume()
        // v1.0.6 — system UI flags are reset when the activity pauses
        // (Home, notification shade); re-apply them if still fullscreen.
        // v1.0.48 — same for bars-hidden (it uses the same flags).
        if (appFullscreen || barsHidden) applyImmersiveFlags()
        // v1.0.44 — the manual region may have been changed in
        // Settings (toggle/clear) while this activity was away.
        updateOcrRegionStatus()
        // v1.0.52 — same for the Hub PC mode + URL.
        updateHubPcRow()
        val filter = IntentFilter(DubbingService.ACTION_DUB_EVENT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(dubReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(dubReceiver, filter)
        }
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(dubReceiver) } catch (_: Exception) { }
    }

    override fun onBackPressed() {
        if (customView != null) {
            customViewCallback?.onCustomViewHidden()
            return
        }
        // v1.0.44 — Back closes the region picker first (cancel:
        // the previously saved region is kept), before anything else.
        if (selectingRegion) {
            exitRegionSelect(save = false)
            return
        }
        // v1.0.6 — Back leaves the app's fullscreen first.
        if (appFullscreen) {
            exitAppFullscreen()
            return
        }
        // v1.0.48 — Back restores the hidden top bars first.
        if (barsHidden) {
            showTopBars()
            return
        }
        if (webView.canGoBack()) {
            webView.goBack()
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        try { uiHandler.removeCallbacksAndMessages(null) } catch (_: Exception) { }
        try { webView.destroy() } catch (_: Exception) { }
        super.onDestroy()
    }
}
