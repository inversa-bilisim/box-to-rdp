// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View

/**
 * The Windows cursor as a view of its own, laid over the session surface (TASARIM.md 6l).
 *
 * Drawn into the surface, the cursor could only move when the whole dirty rectangle was copied
 * again, and while a window was being dragged that rectangle was half the screen: the cursor went
 * at the server's frame rate, 40-50 ms a step. Here a move changes two view properties and nothing
 * under it is redrawn, so the cursor keeps up with the hand at the display's own rate.
 *
 * Shapes come from Windows; the position comes from the local mouse and is never waited for from
 * the server.
 */
class CursorLayer(context: Context) : View(context) {

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var bitmap: Bitmap? = null
    private var hotX = 0
    private var hotY = 0
    private var x0 = 0f
    private var y0 = 0f

    /**
     * 0.32 diagnosis (`cursorDebug`): a red frame round the view, and a red square where the cursor
     * should be while no shape has come. Tells "the view never reaches the screen" apart from
     * "the view is there but the shape is empty". In 0.31 the layer showed nothing at all.
     */
    var debug = false
        set(value) {
            field = value
            if (value) visibility = VISIBLE
            requestLayout()
            invalidate()
        }
    private val debugPaint = Paint().apply {
        color = Color.RED
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    /** 1.0 = the size Windows sends; the profile's cursor size makes it bigger. */
    var scale = 1f
        set(value) {
            field = value
            requestLayout()
            place()
        }

    init {
        isFocusable = false
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = INVISIBLE
    }

    fun setShape(shape: Bitmap, hotX: Int, hotY: Int) {
        val resized = bitmap?.let { it.width != shape.width || it.height != shape.height } ?: true
        bitmap = shape
        this.hotX = hotX
        this.hotY = hotY
        if (resized) requestLayout()
        place()
        invalidate()
    }

    /** Windows asked for no cursor (a video player, a game), or there is no shape yet. */
    fun hide() {
        if (!debug) visibility = INVISIBLE
    }

    fun show() {
        if (bitmap != null || debug) visibility = VISIBLE
    }

    /** Forgets the shape, for a new connection. */
    fun clear() {
        bitmap = null
        visibility = if (debug) VISIBLE else INVISIBLE
        requestLayout()
    }

    /** One log line on where the view stands, for the 0.32 diagnosis. */
    fun describe(): String {
        val p = parent as? View
        val index = (parent as? android.view.ViewGroup)?.indexOfChild(this) ?: -1
        val count = (parent as? android.view.ViewGroup)?.childCount ?: 0
        val onScreen = Rect()
        val visibleRect = getGlobalVisibleRect(onScreen)
        val b = bitmap
        return "visibility=" + when (visibility) { VISIBLE -> "VISIBLE"; INVISIBLE -> "INVISIBLE"; else -> "GONE" } +
            " shown=$isShown attached=$isAttachedToWindow window=${windowVisibility == VISIBLE}" +
            " size=${width}x$height measured=${measuredWidth}x$measuredHeight" +
            " at ${left},$top + ${translationX.toInt()},${translationY.toInt()} alpha=$alpha" +
            " parent=${p?.width}x${p?.height} child ${index + 1}/$count" +
            " globalVisible=$visibleRect $onScreen hw=$isHardwareAccelerated" +
            " shape=" + (if (b == null) "none" else "${b.width}x${b.height}") + " debug=$debug"
    }

    /** x, y: where the hot spot goes, in the coordinates of the view this sits in. */
    fun moveTo(x: Float, y: Float) {
        x0 = x
        y0 = y
        place()
    }

    private fun place() {
        translationX = x0 - hotX * scale
        translationY = y0 - hotY * scale
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val b = bitmap
        if (b == null) {
            if (debug) setMeasuredDimension(DEBUG_SIZE, DEBUG_SIZE) else setMeasuredDimension(1, 1)
        } else {
            setMeasuredDimension((b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1))
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (debug) {
            debugPaint.style = if (bitmap == null) Paint.Style.FILL else Paint.Style.STROKE
            canvas.drawRect(1f, 1f, width - 1f, height - 1f, debugPaint)
        }
        val b = bitmap ?: return
        canvas.save()
        canvas.scale(scale, scale)
        canvas.drawBitmap(b, 0f, 0f, paint)
        canvas.restore()
    }

    private companion object {
        const val DEBUG_SIZE = 24
    }
}
