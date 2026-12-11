package dev.reuseui

import android.graphics.Bitmap
import android.content.Context
import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File

/** App-neutral, bounded preview decoding. Originals remain untouched on disk. */
object UiImages {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Synchronized fun thumbnail(file: File, maxDimension: Int): Bitmap? {
        if (!file.isFile) return null
        val dimension = maxDimension.coerceIn(40, 4096)
        val key = "${file.absolutePath}:${file.lastModified()}:${file.length()}:$dimension"
        cache.get(key)?.let { if (!it.isRecycled) return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= dimension) sample *= 2
        val bitmap = runCatching {
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            })
        }.getOrNull() ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

}

/** Fills its parent width and computes picture height from the actual bitmap aspect ratio.
 * Content has no inner padding; outer UI card supplies the picture's visible frame. */
class UiAspectFitRoundedImageView(ctx: Context, radiusDp: Float, private val imageAspect: Float)
    : ImageView(ctx) {
    init {
        scaleType = ScaleType.FIT_CENTER
        adjustViewBounds = true
        clipToOutline = true
        val cornerPx = radiusDp * resources.displayMetrics.density
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
            }
        }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthPx = View.MeasureSpec.getSize(widthMeasureSpec)
        if (widthPx > 0 && View.MeasureSpec.getMode(widthMeasureSpec) != View.MeasureSpec.UNSPECIFIED) {
            val wantedHeight = (widthPx / imageAspect.coerceAtLeast(0.1f)).toInt().coerceAtLeast(1)
            val constrainedHeight = when (View.MeasureSpec.getMode(heightMeasureSpec)) {
                View.MeasureSpec.EXACTLY -> View.MeasureSpec.getSize(heightMeasureSpec)
                View.MeasureSpec.AT_MOST -> wantedHeight.coerceAtMost(
                    View.MeasureSpec.getSize(heightMeasureSpec))
                else -> wantedHeight
            }
            setMeasuredDimension(widthPx, constrainedHeight)
        } else super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
