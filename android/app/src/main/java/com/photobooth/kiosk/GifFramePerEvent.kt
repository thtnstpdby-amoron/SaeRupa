package com.photobooth.kiosk

import android.view.View
import org.json.JSONObject

/**
 * OPTION A: one GIF frame for the whole event, chosen by staff in the event editor.
 * Stored on the event as `gifFrameId`. Select it by setting `GifFrames.policy = PerEventGifPolicy`.
 */
object PerEventGifPolicy : GifFramePolicy {
    const val KEY = "gifFrameId"

    override fun frameFor(event: JSONObject, mainFrame: JSONObject): JSONObject? =
        GifFrames.byId(event, event.optString(KEY))

    override fun eventSection(a: MainActivity, event: JSONObject, redraw: () -> Unit): View =
        GifFrames.pickerRow(a, "GIF frame",
            "Used for the slideshow GIF of every session in this event. Only frames with exactly one slot are listed.",
            event, event.optString(KEY)) { id ->
            if (id.isEmpty()) event.remove(KEY) else event.put(KEY, id)
            redraw()
        }
}
