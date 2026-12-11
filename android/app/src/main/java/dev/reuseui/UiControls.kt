package dev.reuseui

import android.content.Context
import android.content.res.ColorStateList
import android.widget.SeekBar
import android.widget.Switch

/** Styled standard Android controls keep platform input/accessibility semantics. */
object UiControls {
    fun toggle(context: Context): Switch = Switch(context).apply {
        setTextColor(UiKit.theme.palette.text)
        typeface = UiKit.theme.regularFont
        textSize = 16f
        minimumHeight = UiKit.dp(context, UiKit.theme.dimensions.touchTarget)
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(UiKit.theme.palette.primary, UiKit.theme.palette.surface))
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(UiKit.theme.palette.secondary, UiKit.theme.palette.outline))
    }

    fun slider(context: Context): SeekBar = SeekBar(context).apply {
        progressTintList = ColorStateList.valueOf(UiKit.theme.palette.primary)
        thumbTintList = ColorStateList.valueOf(UiKit.theme.palette.primary)
        progressBackgroundTintList = ColorStateList.valueOf(UiKit.theme.palette.outline)
        minimumHeight = UiKit.dp(context, UiKit.theme.dimensions.touchTarget)
    }
}
