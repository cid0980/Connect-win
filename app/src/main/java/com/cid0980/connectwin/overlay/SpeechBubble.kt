package com.cid0980.connectwin.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/** Separate non-interactive caption: doesn't enlarge the draggable touch target. */
class SpeechBubble(context: Context, private val wm: WindowManager) {
    private val dp = context.resources.displayMetrics.density
    private fun px(n: Int) = (n * dp).toInt()
    private val label = TextView(context).apply {
        textSize = 14f
        setTextColor(Color.rgb(36, 26, 70))
        setPadding(px(14), px(10), px(14), px(10))
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = px(16).toFloat()
            setStroke(px(2), Color.rgb(192, 166, 252))
        }
    }
    private val args = WindowManager.LayoutParams(
        1, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        setFitInsetsTypes(0)
        // Stay below Android's obscuring-opacity limit for tap-through overlays.
        alpha = 0.78f
    }
    private var showing = false
    fun show(text: String, anchor: WindowManager.LayoutParams, area: Rect) {
        label.text = text
        place(anchor, area)
        if (!showing) showing = runCatching { wm.addView(label, args); true }.getOrDefault(false)
    }
    fun place(anchor: WindowManager.LayoutParams, area: Rect) {
        if (label.text.isEmpty()) return
        args.width = minOf(px(238), area.width()).coerceAtLeast(1)
        label.measure(View.MeasureSpec.makeMeasureSpec(args.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(area.height(), View.MeasureSpec.AT_MOST))
        val h = label.measuredHeight
        args.x = (anchor.x + (anchor.width - args.width) / 2).coerceIn(area.left, maxOf(area.left, area.right - args.width))
        val above = anchor.y - px(6) - h
        val below = anchor.y + anchor.height + px(6)
        args.y = (if (above >= area.top) above else below).coerceIn(area.top, maxOf(area.top, area.bottom - h))
        if (showing) runCatching { wm.updateViewLayout(label, args) }
    }
    fun hide() {
        if (showing) runCatching { wm.removeViewImmediate(label) }
        showing = false
        label.text = ""
    }
}
