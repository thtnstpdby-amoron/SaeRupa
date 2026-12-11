package dev.reuseui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.widget.ImageView

/**
 * Clips the displayed bitmap to rounded corners, not just the ImageView bounds.
 * Useful for FIT_CENTER where the bitmap occupies less than the full container.
 */
open class UiRoundedImageView(context: Context, radiusDp: Float = 12f) : ImageView(context) {
    var cornerRadiusPx: Float = UiKit.dp(context, UiKit.cornerDp(context, radiusDp)).toFloat()
        set(value) { field = value.coerceAtLeast(0f); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val image = drawable ?: return super.onDraw(canvas)
        val iw = image.intrinsicWidth
        val ih = image.intrinsicHeight
        if (iw <= 0 || ih <= 0) return super.onDraw(canvas)
        val rect = RectF(0f, 0f, iw.toFloat(), ih.toFloat())
        imageMatrix.mapRect(rect)
        rect.offset(paddingLeft.toFloat(), paddingTop.toFloat())
        if (!rect.intersect(0f, 0f, width.toFloat(), height.toFloat())) {
            return super.onDraw(canvas)
        }
        val radius = cornerRadiusPx.coerceAtMost(minOf(rect.width(), rect.height()) / 2f)
        val clip = Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }
        val saved = canvas.save()
        canvas.clipPath(clip)
        super.onDraw(canvas)
        canvas.restoreToCount(saved)
    }
}
