package com.photobooth.kiosk

import android.view.View
import org.json.JSONObject

/**
 * OPTION B: every main frame names its own matching GIF frame, chosen in that frame's editor dialog.
 * Stored on the main frame as `gifFrameId`; a frame without one gets a plain GIF.
 * Select it by setting `GifFrames.policy = PerFrameGifPolicy`.
 */
object PerFrameGifPolicy : GifFramePolicy {
    const val KEY = "gifFrameId"

    override fun frameFor(event: JSONObject, mainFrame: JSONObject): JSONObject? =
        GifFrames.byId(event, mainFrame.optString(KEY))

    override fun frameSection(a: MainActivity, event: JSONObject, frame: JSONObject, redraw: () -> Unit): View =
        GifFrames.pickerRow(a, "GIF frame for this frame",
            "The slideshow GIF of guests who pick this frame uses the frame chosen here. Plain = no frame.",
            event, frame.optString(KEY)) { id ->
            if (id.isEmpty()) frame.remove(KEY) else frame.put(KEY, id)
            redraw()
        }
}
