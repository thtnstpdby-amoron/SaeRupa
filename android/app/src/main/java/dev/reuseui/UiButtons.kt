package dev.reuseui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView

/** Roles describe meaning, not which screen a button belongs to. */
enum class UiButtonRole { PRIMARY, SECONDARY, TERTIARY, DESTRUCTIVE, ICON }
enum class UiButtonSize { COMPACT, DEFAULT, LARGE }

object UiButtons {
    fun create(context: Context, label: String, role: UiButtonRole = UiButtonRole.SECONDARY,
               size: UiButtonSize = UiButtonSize.DEFAULT, onClick: () -> Unit): Button {
        val p = UiKit.theme.palette
        val (fill, foreground, outline) = when (role) {
            UiButtonRole.PRIMARY -> Triple(p.primary, p.onPrimary, null)
            UiButtonRole.SECONDARY -> Triple(p.surface, p.text, p.outline)
            UiButtonRole.TERTIARY -> Triple(Color.TRANSPARENT, p.text, null)
            UiButtonRole.DESTRUCTIVE -> Triple(p.danger, p.onDanger, null)
            UiButtonRole.ICON -> Triple(p.surface, p.text, p.outline)
        }
        val compact = UiKit.isCompact(context)
        val minH = when (size) {
            UiButtonSize.COMPACT -> if (compact) 40f else 36f
            UiButtonSize.DEFAULT -> if (compact) 44f else 48f
            UiButtonSize.LARGE -> if (compact) 48f else 58f
        }
        val horizontal = when (size) {
            UiButtonSize.COMPACT -> if (compact) 10f else 12f
            UiButtonSize.DEFAULT -> if (compact) 12f else 18f
            UiButtonSize.LARGE -> if (compact) 14f else 24f
        }
        return Button(context).apply {
            text = label
            textSize = when (size) {
                UiButtonSize.COMPACT -> if (compact) 12.5f else 13f
                UiButtonSize.DEFAULT -> if (compact) 14f else 16f
                UiButtonSize.LARGE -> if (compact) 16f else 19f
            }
            isAllCaps = false
            typeface = UiKit.theme.boldFont
            setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(p.muted, foreground)))
            background = UiKit.ripple(context, fill, UiKit.theme.dimensions.cornerPill, outline)
            stateListAnimator = null
            minimumHeight = UiKit.dp(context, minH)
            minHeight = UiKit.dp(context, minH)
            minimumWidth = 0
            minWidth = 0
            setPadding(UiKit.dp(context, horizontal), UiKit.dp(context, 4f),
                UiKit.dp(context, horizontal), UiKit.dp(context, 4f))
            setOnClickListener { onClick() }
            contentDescription = label
        }
    }

    /** Icon button shares the same style tokens and touch area as ordinary buttons. */
    fun icon(context: Context, drawable: Drawable, label: String,
             role: UiButtonRole = UiButtonRole.ICON, size: UiButtonSize = UiButtonSize.DEFAULT,
             onClick: () -> Unit): View {
        val px = UiKit.dp(context, if (UiKit.isCompact(context)) 44f
            else if (size == UiButtonSize.LARGE) 54f else 48f)
        val p = UiKit.theme.palette
        val bg = when (role) {
            UiButtonRole.PRIMARY -> p.primary
            UiButtonRole.DESTRUCTIVE -> p.danger
            UiButtonRole.TERTIARY -> Color.TRANSPARENT
            else -> p.surface
        }
        return FrameLayout(context).apply {
            background = UiKit.ripple(context, bg, UiKit.theme.dimensions.cornerPill,
                if (role == UiButtonRole.ICON) p.outline else null)
            isClickable = true
            isFocusable = true
            contentDescription = label
            addView(ImageView(context).apply { setImageDrawable(drawable) },
                FrameLayout.LayoutParams(UiKit.dp(context, 23f), UiKit.dp(context, 23f), Gravity.CENTER))
            minimumWidth = px
            minimumHeight = px
            setOnClickListener { onClick() }
        }
    }
}
