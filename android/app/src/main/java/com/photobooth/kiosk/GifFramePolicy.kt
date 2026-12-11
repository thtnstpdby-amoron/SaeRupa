package com.photobooth.kiosk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.widget.LinearLayout
import org.json.JSONObject

/*
 * GIF FRAME: who decides which frame wraps the slideshow GIF?
 *
 * The answer lives in ONE place: the policy chosen by `GifFrames.policy` below. Three are provided:
 *   PlainGifPolicy      (this file)            no frame at all (default; matches the client's current app)
 *   PerEventGifPolicy   (GifFramePerEvent.kt)  staff pick one single-slot frame for the whole event
 *   PerFrameGifPolicy   (GifFramePerFrame.kt)  every main frame names its own matching single-slot frame
 * To switch: change the single `policy` line in GifFrames. The guest flow and the event editor both follow it.
 * Only single-slot frames can be GIF frames (a slideshow in a multi-slot frame makes no sense), and a GIF is
 * only made when the session has 2 or more photos.
 */
interface GifFramePolicy {
    /** The single-slot frame the GIF of a session made with [mainFrame] is placed in, or null for a plain GIF. */
    fun frameFor(event: JSONObject, mainFrame: JSONObject): JSONObject?

    /** Control shown in the event editor under the frames list (event-wide setting). null = nothing. */
    fun eventSection(a: MainActivity, event: JSONObject, redraw: () -> Unit): View? = null

    /** Control shown inside the frame editor dialog for one frame. null = nothing. */
    fun frameSection(a: MainActivity, event: JSONObject, frame: JSONObject, redraw: () -> Unit): View? = null
}

object GifFrames {
    /** >>> THE ONE LINE TO CHANGE <<<  PlainGifPolicy, PerEventGifPolicy or PerFrameGifPolicy. */
    val policy: GifFramePolicy = PerEventGifPolicy

    private fun slotCount(f: JSONObject) = f.optJSONArray("slots")?.length() ?: 0

    /** Frames of the event that may be used as a GIF frame: exactly one slot. */
    fun candidates(event: JSONObject): List<JSONObject> {
        val arr = event.optJSONArray("frames") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter { slotCount(it) == 1 }
    }

    /** Looks a candidate up by id. A deleted frame, or one that no longer has exactly one slot, gives null = plain GIF. */
    fun byId(event: JSONObject, id: String): JSONObject? =
        if (id.isEmpty()) null else candidates(event).firstOrNull { it.optString("id") == id }

    /** Dropdown row shared by the policy files: "Plain" or any candidate frame. [onPick] gets "" for plain. */
    fun pickerRow(a: MainActivity, title: String, hint: String, event: JSONObject, currentId: String, onPick: (String) -> Unit): View {
        val cands = candidates(event)
        val all = event.optJSONArray("frames")
        fun label(f: JSONObject): String {
            var idx = 0
            if (all != null) for (i in 0 until all.length()) if (all.optJSONObject(i)?.optString("id") == f.optString("id")) idx = i + 1
            val name = f.optString("name", "")
            return if (name.isNotBlank()) "Frame $idx · $name" else "Frame $idx"
        }
        val options = listOf("" to "Plain (no frame)") + cands.map { it.optString("id") to label(it) }
        val current = options.firstOrNull { it.first == currentId }?.second ?: options.first().second
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(a.tv(title, if (a.small()) 16f else 19f, Theme.TEXT_DARK, Theme.serifBold), a.lp(-1, -2))
            if (cands.isEmpty()) {
                addView(a.tv("No frame with exactly one slot yet. Add one to use it as a GIF frame.", 15f, Theme.TEXT_DARK, Theme.sans),
                    a.lp(-1, -2).apply { topMargin = a.u(6f) })
            } else {
                addView(a.dropdown(current, options) { onPick(it) }, a.lp(-1, -2).apply { topMargin = a.u(6f) })
            }
            addView(a.tv(hint, 14f, Theme.TEXT_DARK, Theme.sans).apply { alpha = 0.7f }, a.lp(-1, -2).apply { topMargin = a.u(6f) })
        }
    }

    /** A GIF slide without any frame: the whole shot at [width], with the guest's filter and mirror applied. */
    fun plainFrame(src: Bitmap, width: Int, gradeId: String, gradeLevel: Float, mirrored: Boolean): Bitmap {
        val h = (width.toLong() * src.height / maxOf(1, src.width)).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = PhotoGrade.colorFilter(gradeId, gradeLevel) }
        if (mirrored) { cv.translate(width.toFloat(), 0f); cv.scale(-1f, 1f) }
        cv.drawBitmap(src, null, Rect(0, 0, width, h), paint)
        return out
    }
}

/** Default: the GIF has no frame. Nothing is shown in the editor. */
object PlainGifPolicy : GifFramePolicy {
    override fun frameFor(event: JSONObject, mainFrame: JSONObject): JSONObject? = null
}
