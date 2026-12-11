package com.photobooth.kiosk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Shader
import android.view.View
import java.util.Random

/** The generated background and a blurred copy of it that frosted panels crop from. */
class GuestBackdrop(val sharp: Bitmap, val blurred: Bitmap)

/**
 * Draws the ornament background for a [GuestSkin]. The result only depends on the skin colours, the
 * ornament style, the event seed and the screen size, so it is cached and rebuilt only when one changes.
 * To add a new ornament style: add it to [OrnamentStyle], then add a draw function and a `when` branch here.
 */
object GuestBackdropBuilder {
    private var cacheKey = ""
    private var cacheValue: GuestBackdrop? = null

    @Synchronized fun get(width: Int, height: Int, skin: GuestSkin): GuestBackdrop {
        val key = "${width}x$height|${skin.seed}|${skin.primary}|${skin.accent}|${skin.background}|${skin.ornament}"
        cacheValue?.let { if (key == cacheKey) return it }
        val b = build(width, height, skin)
        cacheKey = key; cacheValue = b
        return b
    }

    /** Small preview for the event editor (not cached, never stretched to the screen). */
    fun preview(width: Int, height: Int, skin: GuestSkin): Bitmap = build(width, height, skin).sharp

    private fun build(w: Int, h: Int, skin: GuestSkin): GuestBackdrop {
        val bw = minOf(w, GuestTuning.BACKDROP_MAX_WIDTH).coerceAtLeast(64)
        val bh = (bw.toLong() * h / maxOf(1, w)).toInt().coerceAtLeast(64)
        val sharp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(sharp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, 0f, bh.toFloat(), skin.background,
            ColorMath.mix(skin.background, skin.primary, 0.30f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), paint)
        paint.shader = null
        val rnd = Random(skin.seed * 31L + 7L)
        when (skin.ornament) {
            OrnamentStyle.BLOBS -> drawBlobs(c, paint, rnd, bw, bh, skin)
            OrnamentStyle.BUBBLES -> drawBubbles(c, paint, rnd, bw, bh, skin)
            OrnamentStyle.SPARKLES -> drawSparkles(c, paint, rnd, bw, bh, skin)
        }
        return GuestBackdrop(sharp, blurredCopy(sharp))
    }

    // ---------------------------------------------------------------- ornament styles

    private fun withAlpha(color: Int, a: Int) = Color.argb(a.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    /** A few big organic blobs hugging the edges, plus tiny dots. */
    private fun drawBlobs(c: Canvas, p: Paint, rnd: Random, w: Int, h: Int, skin: GuestSkin) {
        val base = minOf(w, h).toFloat()
        val anchors = arrayOf(floatArrayOf(0.02f, 0.10f), floatArrayOf(0.96f, 0.88f), floatArrayOf(0.06f, 0.98f),
            floatArrayOf(0.94f, 0.04f), floatArrayOf(0.58f, 1.04f), floatArrayOf(0.44f, -0.04f))
        for ((i, a) in anchors.withIndex()) {
            val r = base * (0.20f + rnd.nextFloat() * 0.20f)
            val color = if (i % 3 == 2) skin.accent else skin.primary
            p.style = Paint.Style.FILL
            p.color = withAlpha(color, 95 + rnd.nextInt(70))
            c.drawPath(blobPath(w * (a[0] + (rnd.nextFloat() - 0.5f) * 0.06f), h * (a[1] + (rnd.nextFloat() - 0.5f) * 0.06f), r, rnd), p)
        }
        p.style = Paint.Style.FILL
        repeat(16) {
            p.color = withAlpha(if (rnd.nextBoolean()) skin.primary else skin.accent, 70 + rnd.nextInt(80))
            c.drawCircle(rnd.nextFloat() * w, rnd.nextFloat() * h, base * (0.004f + rnd.nextFloat() * 0.009f), p)
        }
    }

    /** Closed smooth curve through 8 jittered points around a centre. */
    private fun blobPath(cx: Float, cy: Float, r: Float, rnd: Random): Path {
        val n = 8
        val pts = Array(n) { i ->
            val ang = (i * 2.0 * Math.PI / n).toFloat()
            val rr = r * (0.78f + rnd.nextFloat() * 0.42f)
            floatArrayOf(cx + Math.cos(ang.toDouble()).toFloat() * rr, cy + Math.sin(ang.toDouble()).toFloat() * rr)
        }
        fun mid(a: FloatArray, b: FloatArray) = floatArrayOf((a[0] + b[0]) / 2f, (a[1] + b[1]) / 2f)
        val path = Path()
        val start = mid(pts[0], pts[1]); path.moveTo(start[0], start[1])
        for (i in 1..n) {
            val ctrl = pts[i % n]; val end = mid(pts[i % n], pts[(i + 1) % n])
            path.quadTo(ctrl[0], ctrl[1], end[0], end[1])
        }
        path.close(); return path
    }

    /** Overlapping translucent discs and thin rings, kept mostly away from the middle of the screen. */
    private fun drawBubbles(c: Canvas, p: Paint, rnd: Random, w: Int, h: Int, skin: GuestSkin) {
        val base = minOf(w, h).toFloat()
        repeat(15) { i ->
            var x = rnd.nextFloat() * w; var y = rnd.nextFloat() * h
            var tries = 0
            while (Math.abs(x / w - 0.5f) < 0.26f && Math.abs(y / h - 0.5f) < 0.28f && tries++ < 4) { x = rnd.nextFloat() * w; y = rnd.nextFloat() * h }
            val r = base * (0.03f + rnd.nextFloat() * 0.15f)
            val color = if (i % 3 == 0) skin.accent else skin.primary
            if (i % 4 == 3) {
                p.style = Paint.Style.STROKE; p.strokeWidth = base * 0.006f; p.color = withAlpha(color, 150)
            } else { p.style = Paint.Style.FILL; p.color = withAlpha(color, 60 + rnd.nextInt(70)) }
            c.drawCircle(x, y, r, p)
        }
        p.style = Paint.Style.FILL
    }

    /** Four-point stars of different sizes with soft glows and dots. */
    private fun drawSparkles(c: Canvas, p: Paint, rnd: Random, w: Int, h: Int, skin: GuestSkin) {
        val base = minOf(w, h).toFloat()
        p.style = Paint.Style.FILL
        repeat(3) { i ->
            p.color = withAlpha(if (i == 1) skin.accent else skin.primary, 45)
            c.drawCircle(rnd.nextFloat() * w, rnd.nextFloat() * h, base * (0.18f + rnd.nextFloat() * 0.16f), p)
        }
        repeat(18) { i ->
            val s = base * (0.014f + rnd.nextFloat() * 0.06f)
            p.color = withAlpha(when (i % 3) { 0 -> skin.primary; 1 -> skin.accent; else -> Color.WHITE }, 110 + rnd.nextInt(110))
            c.drawPath(starPath(rnd.nextFloat() * w, rnd.nextFloat() * h, s), p)
        }
        repeat(22) {
            p.color = withAlpha(if (rnd.nextBoolean()) skin.primary else Color.WHITE, 90 + rnd.nextInt(100))
            c.drawCircle(rnd.nextFloat() * w, rnd.nextFloat() * h, base * (0.003f + rnd.nextFloat() * 0.007f), p)
        }
    }

    private fun starPath(x: Float, y: Float, s: Float): Path = Path().apply {
        moveTo(x, y - s); quadTo(x, y, x + s, y); quadTo(x, y, x, y + s); quadTo(x, y, x - s, y); quadTo(x, y, x, y - s); close()
    }

    // ---------------------------------------------------------------- blur

    private fun blurredCopy(src: Bitmap): Bitmap {
        val sw = maxOf(16, src.width / GuestTuning.BLUR_DOWNSCALE)
        val sh = maxOf(16, src.height / GuestTuning.BLUR_DOWNSCALE)
        val small = Bitmap.createScaledBitmap(src, sw, sh, true)
        val px = IntArray(sw * sh); small.getPixels(px, 0, sw, 0, 0, sw, sh)
        BoxBlur.apply(px, sw, sh, GuestTuning.BLUR_RADIUS)
        val out = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== src) small.recycle()
        return out
    }
}

/** Separable box blur on an ARGB int array. Fine for the very small bitmaps used here. */
object BoxBlur {
    fun apply(px: IntArray, w: Int, h: Int, radius: Int, passes: Int = 3) {
        if (radius < 1 || w < 2 || h < 2) return
        val tmp = IntArray(px.size)
        repeat(passes) { pass(px, tmp, w, h, radius, true); pass(tmp, px, w, h, radius, false) }
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val len = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val div = 2 * r + 1
        val half = div / 2   // rounding, so repeated passes do not darken the picture
        for (line in 0 until lines) {
            var sa = 0; var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val k = i.coerceIn(0, len - 1)
                val p = src[if (horizontal) line * w + k else k * w + line]
                sa += p ushr 24; sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255
            }
            for (i in 0 until len) {
                dst[if (horizontal) line * w + i else i * w + line] =
                    (((sa + half) / div) shl 24) or (((sr + half) / div) shl 16) or (((sg + half) / div) shl 8) or ((sb + half) / div)
                val add = src[if (horizontal) line * w + (i + r + 1).coerceAtMost(len - 1) else (i + r + 1).coerceAtMost(len - 1) * w + line]
                val sub = src[if (horizontal) line * w + (i - r).coerceAtLeast(0) else (i - r).coerceAtLeast(0) * w + line]
                sa += (add ushr 24) - (sub ushr 24)
                sr += ((add shr 16) and 255) - ((sub shr 16) and 255)
                sg += ((add shr 8) and 255) - ((sub shr 8) and 255)
                sb += (add and 255) - (sub and 255)
            }
        }
    }
}

/** Full-screen view that paints the backdrop. Put it behind the screen content; panels read [backdrop] to frost it. */
class GuestBackdropView(ctx: Context, private val skin: GuestSkin) : View(ctx) {
    var backdrop: GuestBackdrop? = null
        private set
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w > 0 && h > 0) backdrop = GuestBackdropBuilder.get(w, h, skin)
    }

    override fun onDraw(canvas: Canvas) {
        val b = backdrop ?: return
        dst.set(0, 0, width, height)
        canvas.drawBitmap(b.sharp, null, dst, paint)
    }
}
