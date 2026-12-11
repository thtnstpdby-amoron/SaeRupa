package dev.reuseui

import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.text.InputType

/** Minimal building blocks, independent of app-specific screens. */
object UiPrimitives {

    fun surface(context: Context, paddingDp: Float = 16f, radiusDp: Float = 16f,
                fill: Int = UiKit.theme.palette.surface,
                borderColor: Int? = UiKit.theme.palette.outline): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            background = UiKit.shape(context, fill, radiusDp, borderColor)
            val p = UiKit.dp(context, paddingDp)
            setPadding(p, p, p, p)
        }

    fun text(context: Context, value: String, sizeSp: Float = 16f,
             bold: Boolean = false): TextView = TextView(context).apply {
        text = value
        setTextColor(UiKit.theme.palette.text)
        textSize = sizeSp
        typeface = if (bold) UiKit.theme.boldFont else UiKit.theme.regularFont
        includeFontPadding = false
    }

    fun input(context: Context, hint: String, numeric: Boolean = false): EditText =
        EditText(context).apply {
            this.hint = hint
            setSingleLine(true)
            textSize = 16f
            setTextColor(UiKit.theme.palette.text)
            setHintTextColor(UiKit.theme.palette.muted)
            typeface = UiKit.theme.regularFont
            background = UiKit.shape(context, UiKit.theme.palette.surface,
                UiKit.theme.dimensions.cornerMedium, UiKit.theme.palette.outline)
            val px = UiKit.dp(context, 14f)
            val py = UiKit.dp(context, 10f)
            setPadding(px, py, px, py)
            minHeight = UiKit.dp(context, 48f)
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
        }

}
