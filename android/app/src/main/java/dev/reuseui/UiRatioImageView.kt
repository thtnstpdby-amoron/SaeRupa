package dev.reuseui

import android.content.Context
import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider

/**
 * Image box with a FIXED height-to-width ratio (height = width * ratio) and rounded corners,
 * cropping the picture to fill it (CENTER_CROP). Use it for thumbnails and previews that must all
 * have the same shape, for example the 9:16 start-screen thumbnails.
 *
 * It extends [UiRoundedImageView], so the rounded clipping logic lives in one place. The view's own
 * background is clipped to the rounded shape too, so a placeholder colour set with setBackgroundColor()
 * never shows square corners. Change [scaleType] for fit / stretch behaviour.
 *
 * @param ratio height divided by width (9f / 16f gives a tall 9:16 box)
 * @param cornerPx corner radius in pixels
 */
open class UiRatioImageView(context: Context, private val ratio: Float, cornerPx: Float) : UiRoundedImageView(context) {
    init {
        cornerRadiusPx = cornerPx
        scaleType = ScaleType.CENTER_CROP
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, cornerRadiusPx) }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width, (width * ratio).toInt())
    }
}
