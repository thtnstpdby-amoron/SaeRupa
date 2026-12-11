package dev.reuseui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar

/** In-app message instead of platform Toast visuals, no global Activity dependency. */
object UiFeedback {
    fun notice(root: FrameLayout, message: String, durationMs: Long = 2600L) {
        val context = root.context
        for (i in root.childCount - 1 downTo 0) {
            val child = root.getChildAt(i)
            if (child.tag == "reuseui-notice") root.removeView(child)
        }
        val notice = UiPrimitives.text(context, message,
            if (UiKit.isCompact(context)) 13f else 15f, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.shape(context, UiKit.theme.palette.text,
                UiKit.theme.dimensions.cornerMedium)
            setTextColor(UiKit.theme.palette.surface)
            val h = UiKit.dp(context, if (UiKit.isCompact(context)) 12f else 20f)
            val v = UiKit.dp(context, if (UiKit.isCompact(context)) 10f else 14f)
            setPadding(h, v, h, v)
            elevation = UiKit.dp(context, 6f).toFloat()
            isClickable = true
            tag = "reuseui-notice"
        }
        root.addView(notice, FrameLayout.LayoutParams(-2, -2,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            leftMargin = UiKit.dp(context, 24f)
            rightMargin = UiKit.dp(context, 24f)
            bottomMargin = UiKit.dp(context, 38f)
        })
        notice.alpha = 0f
        notice.animate().alpha(1f).setDuration(170L).start()
        notice.postDelayed({
            if (notice.parent === root) notice.animate().alpha(0f).setDuration(170L)
                .withEndAction { if (notice.parent === root) root.removeView(notice) }.start()
        }, durationMs)
    }

    fun spinner(context: Context): ProgressBar = ProgressBar(context).apply {
        isIndeterminate = true
    }

    fun loading(context: Context, message: String): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = UiKit.shape(context, UiKit.theme.palette.surface,
            UiKit.theme.dimensions.cornerLarge)
        setPadding(UiKit.dp(context, 32f), UiKit.dp(context, 32f),
            UiKit.dp(context, 32f), UiKit.dp(context, 32f))
        addView(spinner(context),
            LinearLayout.LayoutParams(UiKit.dp(context, 50f), UiKit.dp(context, 50f)))
        addView(UiPrimitives.text(context, message, 18f, true),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = UiKit.dp(context, 16f) })
    }
}
