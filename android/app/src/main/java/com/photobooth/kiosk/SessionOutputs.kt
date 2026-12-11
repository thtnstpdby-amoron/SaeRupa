package com.photobooth.kiosk

import android.graphics.Bitmap
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Everything the background builder needs, copied at the moment the guest finishes, so the next guest's
 * choices (filter, mirror, camera) can never leak into this session. The job owns [shots] (private copies)
 * and the motion [clips] files and deletes/recycles them when it is done.
 */
class OutputJob(
    val id: String,
    val event: JSONObject,
    val mainFrame: JSONObject,
    val picks: List<Int>,
    val shots: List<Bitmap>,
    val clips: List<MotionClip?>,
    val gradeId: String,
    val gradeLevel: Float,
    val mirrored: Boolean,
    val wantLive: Boolean,
    val wantGif: Boolean,
    val gifFrame: JSONObject?,      // null = plain GIF
    val videoWidth: Int,
    val videoHeight: Int
)

/** One background thread: sessions are processed one at a time, in the order guests finished. */
object SessionOutputs {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "session-outputs").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    fun submit(task: Runnable) { executor.execute(task) }
}
