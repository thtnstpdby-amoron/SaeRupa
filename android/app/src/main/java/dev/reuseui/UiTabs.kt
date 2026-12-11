package dev.reuseui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Tabs are semantic selection controls rather than general action buttons. */
data class UiTab(val id: String, val label: String, val icon: Drawable? = null)
enum class UiTabStyle { PILLS, SEGMENTED, UNDERLINED, ICONS }

object UiTabs {
    fun create(context: Context, items: List<UiTab>, selected: String,
               style: UiTabStyle = UiTabStyle.PILLS,
               onSelected: (String) -> Unit): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (style == UiTabStyle.SEGMENTED) {
            background = UiKit.shape(context, UiKit.theme.palette.secondary,
                UiKit.theme.dimensions.cornerPill)
            setPadding(UiKit.dp(context, 4f), UiKit.dp(context, 4f),
                UiKit.dp(context, 4f), UiKit.dp(context, 4f))
        }
        items.forEachIndexed { index, item ->
            val active = item.id == selected
            val tab = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                isSelected = active
                contentDescription = item.label
                if (style != UiTabStyle.UNDERLINED) {
                    background = UiKit.ripple(context, if (active) UiKit.theme.palette.primary
                        else if (style == UiTabStyle.SEGMENTED) UiKit.theme.palette.secondary
                        else UiKit.theme.palette.surface,
                        if (style == UiTabStyle.ICONS) UiKit.theme.dimensions.cornerPill
                        else UiKit.theme.dimensions.cornerMedium)
                }
                val compact = UiKit.isCompact(context)
                val padX = if (style == UiTabStyle.ICONS) 12f else if (compact) 10f else 18f
                setPadding(UiKit.dp(context, padX), UiKit.dp(context, if (compact) 8f else 12f),
                    UiKit.dp(context, padX), UiKit.dp(context, if (compact) 8f else 12f))
                minimumHeight = UiKit.dp(context, if (compact) 42f else 48f)
                item.icon?.let { drawable ->
                    addView(ImageView(context).apply { setImageDrawable(drawable) },
                        LinearLayout.LayoutParams(UiKit.dp(context, 22f), UiKit.dp(context, 22f)).apply {
                            if (style != UiTabStyle.ICONS) rightMargin = UiKit.dp(context, 8f)
                        })
                }
                if (style != UiTabStyle.ICONS || item.icon == null) {
                    addView(TextView(context).apply {
                        text = item.label
                        textSize = if (UiKit.isCompact(context)) 13f else 15f
                        typeface = if (active) UiKit.theme.boldFont else UiKit.theme.regularFont
                        setTextColor(if (active) UiKit.theme.palette.onPrimary else UiKit.theme.palette.text)
                    })
                }
                setOnClickListener { if (!active) onSelected(item.id) }
            }
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(tab)
                if (style == UiTabStyle.UNDERLINED) addView(View(context).apply {
                    setBackgroundColor(if (active) UiKit.theme.palette.primary else Color.TRANSPARENT)
                }, LinearLayout.LayoutParams(-1, UiKit.dp(context, 3f)))
            }
            addView(root, LinearLayout.LayoutParams(-2, -2).apply {
                if (index > 0 && style != UiTabStyle.SEGMENTED) leftMargin = UiKit.dp(context, 8f)
            })
        }
    }
}
