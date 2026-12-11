package com.photobooth.kiosk

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import org.json.JSONArray
import java.io.File

/**
 * Pulls a handful of representative colours out of the start-screen image or video.
 * This runs in the event editor only (when the media changes); the result is saved in the event
 * (theme.palette.swatches) so guests never wait for it.
 */
object GuestPalette {
    /** A colour found in the media and the share of pixels (0..1) it represents. */
    data class Swatch(val color: Int, val share: Float)

    /** How many swatches to offer. */
    const val SWATCH_COUNT = 8
    /** Two swatches closer than this (RGB distance) are merged, so the list is varied. */
    private const val MIN_DISTANCE = 52.0
    /** The picture is shrunk to this size first; plenty for colour statistics. */
    private const val SAMPLE_SIZE = 96

    fun fromFile(file: File, isVideo: Boolean): List<Swatch> {
        val frames = ArrayList<Bitmap>()
        try {
            if (isVideo) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    for (f in listOf(0.1f, 0.5f, 0.9f)) {
                        mmr.getFrameAtTime((ms * 1000L * f).toLong(), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { frames.add(it) }
                    }
                } finally { try { mmr.release() } catch (_: Exception) { } }
            } else {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, o)
                var s = 1
                while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= SAMPLE_SIZE * 2) s *= 2
                BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = s })?.let { frames.add(it) }
            }
            return extract(frames)
        } catch (_: Exception) {
            return emptyList()
        } finally { frames.forEach { if (!it.isRecycled) it.recycle() } }
    }

    /** Groups every pixel into a 4-bit-per-channel bucket, then keeps the biggest buckets that look different enough. */
    fun extract(bitmaps: List<Bitmap>, count: Int = SWATCH_COUNT): List<Swatch> {
        val sum = HashMap<Int, LongArray>()   // bucket -> [r, g, b, n]
        var total = 0L
        for (src in bitmaps) {
            val scale = SAMPLE_SIZE.toFloat() / maxOf(src.width, src.height)
            val w = maxOf(1, (src.width * minOf(1f, scale)).toInt()); val h = maxOf(1, (src.height * minOf(1f, scale)).toInt())
            val small = if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
            val px = IntArray(w * h); small.getPixels(px, 0, w, 0, 0, w, h)
            if (small !== src) small.recycle()
            for (p in px) {
                if (Color.alpha(p) < 200) continue
                val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
                val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
                val a = sum.getOrPut(key) { LongArray(4) }
                a[0] += r.toLong(); a[1] += g.toLong(); a[2] += b.toLong(); a[3]++
                total++
            }
        }
        if (total == 0L) return emptyList()
        val picked = ArrayList<Swatch>()
        for (a in sum.values.sortedByDescending { it[3] }) {
            val c = Color.rgb((a[0] / a[3]).toInt(), (a[1] / a[3]).toInt(), (a[2] / a[3]).toInt())
            if (picked.none { distance(it.color, c) < MIN_DISTANCE }) picked.add(Swatch(c, a[3].toFloat() / total))
            if (picked.size >= count) break
        }
        return picked
    }

    private fun distance(a: Int, b: Int): Double {
        val dr = Color.red(a) - Color.red(b); val dg = Color.green(a) - Color.green(b); val db = Color.blue(a) - Color.blue(b)
        return Math.sqrt((dr * dr + dg * dg + db * db).toDouble())
    }

    /** Greys, near-white and near-black make poor brand colours, so they only win when nothing else is left. */
    private fun isDull(c: Int): Boolean {
        val s = ColorMath.saturation(c); val v = ColorMath.value(c)
        return s < 0.18f || v < 0.18f || (v > 0.96f && s < 0.25f)
    }

    /** The automatic choice: (primary, accent). The accent is the best colour with a clearly different hue, or null. */
    fun autoPick(swatches: List<Swatch>): Pair<Int, Int?>? {
        if (swatches.isEmpty()) return null
        fun score(s: Swatch): Double =
            Math.sqrt(s.share.toDouble()) * (0.25 + ColorMath.saturation(s.color)) * (if (isDull(s.color)) 0.15 else 1.0)
        val ranked = swatches.sortedByDescending { score(it) }
        val primary = ranked.first().color
        val accent = ranked.drop(1).firstOrNull {
            !isDull(it.color) && hueGap(ColorMath.hue(it.color), ColorMath.hue(primary)) >= 25f
        }?.color
        return primary to accent
    }

    private fun hueGap(a: Float, b: Float): Float { val d = Math.abs(a - b) % 360f; return if (d > 180f) 360f - d else d }

    // ---- saved form: theme.palette.swatches is a plain array of colour ints, biggest first ----
    fun toJson(list: List<Swatch>): JSONArray = JSONArray().also { arr -> list.forEach { arr.put(it.color) } }
    fun fromJson(arr: JSONArray?): List<Int> = if (arr == null) emptyList() else (0 until arr.length()).map { arr.optInt(it) }
}
