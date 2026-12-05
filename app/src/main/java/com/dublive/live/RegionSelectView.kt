package com.dublive.live

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * v1.0.44 — the manual subtitle-region picker ("Chọn vùng phụ đề").
 * A full-screen overlay (sits on top of the WebView inside the
 * FrameLayout) that draws a draggable, resizable rectangle:
 *
 *  - the area OUTSIDE the rectangle is dimmed, the rectangle
 *    itself stays clear so the user sees the subtitle line
 *    through it;
 *  - the border is thick amber (the app accent) and each corner
 *    has a large round handle — drag a corner to resize, drag
 *    the body to move the whole rectangle;
 *  - touch targets are generous (28 dp grab radius around each
 *    corner) so fat fingers can grab a corner on a phone.
 *
 * Coordinates are view-local pixels; the activity converts them
 * to screen fractions on save (the MediaProjection capture is
 * the full screen, so screen fractions map straight onto the
 * captured frame). The view never touches Prefs or the service —
 * it only reports the rectangle; MainActivity owns save/cancel.
 */
class RegionSelectView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        /** Corner grab radius (dp): generous so a corner is easy
         * to catch on a phone. */
        private const val GRAB_DP = 28f
        /** Handle circle radius (dp). */
        private const val HANDLE_DP = 13f
        /** Border width (dp). */
        private const val BORDER_DP = 3f
        /** Minimum rectangle size (dp): a subtitle line is never
         * smaller than this, and a smaller box would be useless. */
        private const val MIN_W_DP = 60f
        private const val MIN_H_DP = 24f
    }

    private val density = context.resources.displayMetrics.density
    private val grabPx = GRAB_DP * density
    private val handlePx = HANDLE_DP * density
    private val borderPx = BORDER_DP * density
    private val minW = MIN_W_DP * density
    private val minH = MIN_H_DP * density

    /** The current rectangle, in view-local pixels. */
    private val rect = RectF()
    private var hasRect = false

    /** What the active touch is doing. */
    private enum class Drag { NONE, MOVE, TL, TR, BL, BR }
    private var drag = Drag.NONE
    private var lastX = 0f
    private var lastY = 0f

    /** Fires on every rectangle change (live, while dragging). */
    var onRectChanged: ((RectF) -> Unit)? = null

    private val dimPaint = Paint().apply {
        color = Color.argb(150, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint().apply {
        // Amber accent (#FFB300) — same as the app theme.
        color = Color.parseColor("#FFB300")
        style = Paint.Style.STROKE
        strokeWidth = borderPx
        isAntiAlias = true
    }
    private val handleFillPaint = Paint().apply {
        color = Color.parseColor("#FFB300")
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val handleStrokePaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        isAntiAlias = true
    }

    /** Set the rectangle (view-local pixels). Clamped to the view
     * and to the minimum size. */
    fun setRect(r: RectF) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            // Not laid out yet: remember it, apply on first layout.
            rect.set(r)
            hasRect = true
            return
        }
        rect.set(
            r.left.coerceIn(0f, w - minW),
            r.top.coerceIn(0f, h - minH),
            r.right.coerceIn(minW, w),
            r.bottom.coerceIn(minH, h)
        )
        if (rect.width() < minW) rect.right = (rect.left + minW).coerceAtMost(w)
        if (rect.height() < minH) rect.bottom = (rect.top + minH).coerceAtMost(h)
        hasRect = true
        invalidate()
    }

    /** The current rectangle (a copy), or null when none was set. */
    fun getRect(): RectF? = if (hasRect) RectF(rect) else null

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // First layout after a pre-layout setRect(): clamp now.
        if (changed && hasRect) {
            val r = RectF(rect)
            rect.setEmpty()
            hasRect = false
            setRect(r)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasRect) return
        // Dim everything outside the rectangle (EVEN_ODD path:
        // full view minus the rect hole).
        val path = Path().apply {
            addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            addRect(rect, Path.Direction.CW)
            fillType = Path.FillType.EVEN_ODD
        }
        canvas.drawPath(path, dimPaint)
        // Border + corner handles.
        canvas.drawRect(rect, borderPaint)
        val corners = arrayOf(
            rect.left to rect.top,
            rect.right to rect.top,
            rect.left to rect.bottom,
            rect.right to rect.bottom
        )
        for ((cx, cy) in corners) {
            canvas.drawCircle(cx, cy, handlePx, handleFillPaint)
            canvas.drawCircle(cx, cy, handlePx, handleStrokePaint)
        }
    }

    private fun grabAt(x: Float, y: Float): Drag {
        if (!hasRect) return Drag.NONE
        if (abs(x - rect.left) <= grabPx && abs(y - rect.top) <= grabPx) return Drag.TL
        if (abs(x - rect.right) <= grabPx && abs(y - rect.top) <= grabPx) return Drag.TR
        if (abs(x - rect.left) <= grabPx && abs(y - rect.bottom) <= grabPx) return Drag.BL
        if (abs(x - rect.right) <= grabPx && abs(y - rect.bottom) <= grabPx) return Drag.BR
        // Inside the body (with a small margin so an edge grab
        // still counts as a move, not a miss): move the whole rect.
        if (x >= rect.left - 8f && x <= rect.right + 8f &&
            y >= rect.top - 8f && y <= rect.bottom + 8f
        ) return Drag.MOVE
        return Drag.NONE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drag = grabAt(event.x, event.y)
                if (drag == Drag.NONE) return false
                lastX = event.x
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (drag == Drag.NONE) return false
                val dx = event.x - lastX
                val dy = event.y - lastY
                lastX = event.x
                lastY = event.y
                val w = width.toFloat()
                val h = height.toFloat()
                when (drag) {
                    Drag.MOVE -> {
                        val nx = rect.left + dx
                        val ny = rect.top + dy
                        val cl = nx.coerceIn(0f, w - rect.width())
                        val ct = ny.coerceIn(0f, h - rect.height())
                        rect.offsetTo(cl, ct)
                    }
                    Drag.TL -> {
                        rect.left = (rect.left + dx).coerceIn(0f, rect.right - minW)
                        rect.top = (rect.top + dy).coerceIn(0f, rect.bottom - minH)
                    }
                    Drag.TR -> {
                        rect.right = (rect.right + dx).coerceIn(rect.left + minW, w)
                        rect.top = (rect.top + dy).coerceIn(0f, rect.bottom - minH)
                    }
                    Drag.BL -> {
                        rect.left = (rect.left + dx).coerceIn(0f, rect.right - minW)
                        rect.bottom = (rect.bottom + dy).coerceIn(rect.top + minH, h)
                    }
                    Drag.BR -> {
                        rect.right = (rect.right + dx).coerceIn(rect.left + minW, w)
                        rect.bottom = (rect.bottom + dy).coerceIn(rect.top + minH, h)
                    }
                    else -> return false
                }
                invalidate()
                onRectChanged?.invoke(RectF(rect))
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (drag == Drag.NONE) return false
                drag = Drag.NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            else -> return false
        }
    }
}
