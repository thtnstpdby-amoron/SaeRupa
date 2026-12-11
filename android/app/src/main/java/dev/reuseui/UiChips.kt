package dev.reuseui

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Text/icon action chip, useful in headers, filters and toolbars. */
object UiChips {
    fun action(context: Context, label: String, icon: Drawable? = null,
               emphasized: Boolean = false, iconTrailing: Boolean = false,
               textSizeSp: Float = 16f, onClick: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = UiKit.ripple(context,
                if (emphasized) UiKit.theme.palette.primary else UiKit.theme.palette.secondary,
                UiKit.theme.dimensions.cornerPill)
            val px = UiKit.dp(context, if (UiKit.isCompact(context)) 10f else 14f)
            val py = UiKit.dp(context, if (UiKit.isCompact(context)) 7f else 9f)
            setPadding(px, py, px, py)
            minimumHeight = UiKit.dp(context, 44f)
            isClickable = true
            isFocusable = true
            contentDescription = label
            fun insertIcon() {
                if (icon == null) return
                addView(ImageView(context).apply { setImageDrawable(icon) },
                    LinearLayout.LayoutParams(UiKit.dp(context, if (UiKit.isCompact(context)) 18f else 21f),
                        UiKit.dp(context, if (UiKit.isCompact(context)) 18f else 21f)).apply {
                        if (iconTrailing) leftMargin = UiKit.dp(context, 8f)
                        else rightMargin = UiKit.dp(context, 8f)
                    })
            }
            if (!iconTrailing) insertIcon()
            addView(TextView(context).apply {
                text = label
                textSize = if (UiKit.isCompact(context)) textSizeSp * 0.9f else textSizeSp
                setTextColor(UiKit.theme.palette.text)
                typeface = if (emphasized) UiKit.theme.boldFont else UiKit.theme.regularFont
            })
            if (iconTrailing) insertIcon()
            setOnClickListener { onClick() }
        }
}
