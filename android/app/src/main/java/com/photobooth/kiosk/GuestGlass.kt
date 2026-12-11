package com.photobooth.kiosk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View

/**
 * Panel background that looks like frosted glass: it draws the part of the pre-blurred background that lies
 * behind the host view, covers it with a translucent white tint and adds a thin light border.
 * Because the background is static, this costs almost nothing and works on every Android version.
 * [backdropView] is a lambda because the backdrop is created after the panel is built.
 */
class GlassDrawable(
    private val skin: GuestSkin,
    private val backdropView: () -> GuestBackdropView?,
    private val radiusPx: Float
) : Drawable() {
    /** The view this drawable is the background of. Needed to know where on screen the panel is. */
    var host: View? = null

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(skin.glassAlpha, 255, 255, 255) }
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = skin.panelTint }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.argb(GuestTuning.GLASS_BORDER_ALPHA, 255, 255, 255)
    }
    private val clip = Path()
    private val rect = RectF()
    private val src = Rect()
    private val here = IntArray(2)
    private val there = IntArray(2)

    override fun draw(canvas: Canvas) {
        val b = bounds
        rect.set(b)
        clip.reset(); clip.addRoundRect(rect, radiusPx, radiusPx, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(clip)
        val bv = backdropView(); val h = host; val bd = bv?.backdrop
        if (bd != null && h != null && bv.width > 0 && bv.height > 0) {
            h.getLocationInWindow(here); bv.getLocationInWindow(there)
            val left = (here[0] - there[0]) + b.left; val top = (here[1] - there[1]) + b.top
            val sx = bd.blurred.width.toFloat() / bv.width; val sy = bd.blurred.height.toFloat() / bv.height
            src.set((left * sx).toInt(), (top * sy).toInt(), ((left + b.width()) * sx).toInt() + 1, ((top + b.height()) * sy).toInt() + 1)
            src.left = src.left.coerceIn(0, bd.blurred.width - 1); src.top = src.top.coerceIn(0, bd.blurred.height - 1)
            src.right = src.right.coerceIn(src.left + 1, bd.blurred.width); src.bottom = src.bottom.coerceIn(src.top + 1, bd.blurred.height)
            canvas.drawBitmap(bd.blurred, src, rect, bitmapPaint)
            canvas.drawRect(rect, tintPaint)
        } else {
            canvas.drawRect(rect, fallbackPaint)
        }
        canvas.restoreToCount(saved)
        rect.inset(1f, 1f)
        canvas.drawRoundRect(rect, radiusPx, radiusPx, borderPaint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

object GuestGlass {
    /**
     * Background for a control panel, depending on the event's look:
     * GLASS = frosted panel, FLOATING = nothing (controls float on the backdrop), SOLID = plain coloured panel.
     * Pass the panel view as [host]; the result is meant to be assigned to host.background.
     */
    fun panelBackground(host: View, skin: GuestSkin, backdropView: () -> GuestBackdropView?, radiusPx: Float): Drawable? = when (skin.look) {
        GuestLook.GLASS -> GlassDrawable(skin, backdropView, radiusPx).also { it.host = host }
        GuestLook.FLOATING -> null
        GuestLook.SOLID -> GradientDrawable().apply { setColor(skin.panelTint); cornerRadius = radiusPx }
    }
}

/**
 * A picture that floats on the background: no container behind it, just rounded corners and a soft shadow
 * that follows the picture itself (not the empty space around it). The picture is scaled to fit, centred,
 * leaving room for the shadow. Use [setBitmap] to change it.
 */
class GuestFloatingImage(ctx: Context, private val skin: GuestSkin, private val cornerPx: Float) : View(ctx) {
    private var bitmap: Bitmap? = null
    private val fitted = RectF()
    private var shadow: Bitmap? = null
    private val shadowDst = RectF()
    private val density = ctx.resources.displayMetrics.density
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = GuestTuning.SHADOW_ALPHA }
    private val clip = Path()

    fun setBitmap(b: Bitmap?) { bitmap = b; rebuild(); invalidate() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); rebuild() }

    private fun rebuild() {
        shadow?.recycle(); shadow = null
        val b = bitmap ?: return
        if (width <= 0 || height <= 0 || b.width <= 0 || b.height <= 0) return
        val spread = GuestTuning.SHADOW_DP * density
        val pad = spread * 1.6f
        val availW = (width - 2 * pad).coerceAtLeast(8f); val availH = (height - 2 * pad).coerceAtLeast(8f)
        val scale = minOf(availW / b.width, availH / b.height)
        val fw = b.width * scale; val fh = b.height * scale
        val left = (width - fw) / 2f; val top = (height - fh) / 2f - GuestTuning.SHADOW_OFFSET_DP * density / 2f
        fitted.set(left, top, left + fw, top + fh)
        // Shadow: a rounded rectangle drawn small, blurred, then stretched back. Soft edges, cheap, any API level.
        val q = 4f
        val margin = (spread / q).toInt() + 3
        val sw = (fw / q).toInt() + 2 * margin; val sh = (fh / q).toInt() + 2 * margin
        if (sw < 4 || sh < 4) return
        val mask = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        Canvas(mask).drawRoundRect(RectF(margin.toFloat(), margin.toFloat(), (sw - margin).toFloat(), (sh - margin).toFloat()),
            cornerPx / q, cornerPx / q, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })
        val px = IntArray(sw * sh); mask.getPixels(px, 0, sw, 0, 0, sw, sh)
        BoxBlur.apply(px, sw, sh, maxOf(1, (spread / q / 1.7f).toInt()))
        val rgb = 0x00FFFFFF and skin.text
        for (i in px.indices) px[i] = (px[i] and (0xFF shl 24)) or rgb
        mask.setPixels(px, 0, sw, 0, 0, sw, sh)
        shadow = mask
        val off = GuestTuning.SHADOW_OFFSET_DP * density
        shadowDst.set(fitted.left - margin * q, fitted.top - margin * q + off, fitted.right + margin * q, fitted.bottom + margin * q + off)
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        if (b.isRecycled || fitted.isEmpty) return
        shadow?.let { canvas.drawBitmap(it, null, shadowDst, shadowPaint) }
        val r = cornerPx.coerceAtMost(minOf(fitted.width(), fitted.height()) / 2f)
        clip.reset(); clip.addRoundRect(fitted, r, r, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(clip)
        canvas.drawBitmap(b, null, fitted, bmpPaint)
        canvas.restoreToCount(saved)
    }
}
