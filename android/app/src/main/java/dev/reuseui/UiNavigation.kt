package dev.reuseui

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Stateless, app-neutral navigation item: parent owns the destination routing. */
object UiNavigation {
    fun item(context: Context, title: String, icon: Drawable? = null,
             selected: Boolean = false, onClick: () -> Unit): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val p = UiKit.theme.palette
            background = UiKit.ripple(context,
                if (selected) p.primary else p.secondary,
                UiKit.theme.dimensions.cornerPill)
            val compact = UiKit.isCompact(context)
            setPadding(UiKit.dp(context, if (compact) 10f else 18f),
                UiKit.dp(context, if (compact) 8f else 10f),
                UiKit.dp(context, if (compact) 10f else 18f),
                UiKit.dp(context, if (compact) 8f else 10f))
            minimumHeight = UiKit.dp(context, if (compact) 42f else 48f)
            isClickable = true
            isFocusable = true
            isSelected = selected
            contentDescription = title
            if (icon != null) addView(ImageView(context).apply {
                setImageDrawable(icon)
            }, LinearLayout.LayoutParams(UiKit.dp(context, if (compact) 19f else 23f),
                UiKit.dp(context, if (compact) 19f else 23f)).apply {
                rightMargin = UiKit.dp(context, if (compact) 6f else 10f)
            })
            addView(TextView(context).apply {
                text = title
                textSize = if (compact) 12f else 17f
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(p.text)
                typeface = if (selected) UiKit.theme.boldFont else UiKit.theme.regularFont
            })
            setOnClickListener { onClick() }
        }

    /** Consistent, full-width header row. The parent decides the fixed row height;
     * changing from a title-only page to one with Back must not resize the header. */
    fun header(context: Context, title: String, back: (() -> Unit)? = null,
               trailing: View? = null, backIcon: Drawable? = null): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val compact = UiKit.isCompact(context)
            minimumHeight = UiKit.dp(context, if (compact) 56f else 64f)
            if (back != null) {
                val icon = backIcon
                if (icon != null) addView(UiButtons.icon(context, icon, "Back",
                    UiButtonRole.TERTIARY, onClick = back), LinearLayout.LayoutParams(-2, -2).apply {
                    rightMargin = UiKit.dp(context, if (compact) 4f else 10f)
                })
                else addView(UiButtons.create(context, "Back", UiButtonRole.TERTIARY,
                    UiButtonSize.COMPACT, back))
            }
            addView(UiPrimitives.text(context, title, if (compact) 19f else 23f, true).apply {
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(0, -1, 1f))
            if (trailing != null) addView(trailing, LinearLayout.LayoutParams(-2, -2))
        }
}
