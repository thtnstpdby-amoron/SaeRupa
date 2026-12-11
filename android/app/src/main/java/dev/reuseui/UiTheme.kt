package dev.reuseui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable

/** App-neutral tokens. Supply a different UiTheme to reuse the components in another app. */
data class UiPalette(
    val primary: Int = Color.rgb(161, 227, 255),
    val onPrimary: Int = Color.rgb(0, 14, 59),
    val secondary: Int = Color.rgb(233, 253, 255),
    val surface: Int = Color.WHITE,
    val canvas: Int = Color.rgb(250, 251, 253),
    val text: Int = Color.rgb(0, 14, 59),
    val muted: Int = Color.rgb(84, 97, 117),
    val outline: Int = Color.rgb(209, 220, 228),
    val danger: Int = Color.rgb(172, 41, 58),
    val onDanger: Int = Color.WHITE,
    val scrim: Int = Color.argb(170, 9, 17, 33)
)

data class UiDimensions(
    val cornerSmall: Float = 10f,
    val cornerMedium: Float = 16f,
    val cornerLarge: Float = 24f,
    val cornerPill: Float = 100f,
    val spaceSmall: Float = 8f,
    val spaceMedium: Float = 16f,
    val spaceLarge: Float = 24f,
    val touchTarget: Float = 48f
)

data class UiTheme(
    val palette: UiPalette = UiPalette(),
    val dimensions: UiDimensions = UiDimensions(),
    val regularFont: Typeface = Typeface.DEFAULT,
    val boldFont: Typeface = Typeface.DEFAULT_BOLD
)

/** No dependency on the host application or its domain model. */
object UiKit {
    var theme: UiTheme = UiTheme()
        private set

    fun install(theme: UiTheme) { this.theme = theme }

    /** Phone/tablet classification is independent of any host application's UI scale. */
    fun isCompact(context: Context): Boolean {
        val configuration = context.resources.configuration
        val smallest = configuration.smallestScreenWidthDp
        val widthDp = (context.resources.displayMetrics.widthPixels /
            context.resources.displayMetrics.density).toInt()
        return widthDp < 600 || (smallest in 1..599)
    }

    /** Controls shrink on phones, but maintain usable touch targets. */
    fun adaptive(context: Context, tabletDp: Float, phoneFactor: Float = 0.82f): Float =
        if (isCompact(context)) tabletDp * phoneFactor else tabletDp

    fun dp(context: Context, size: Float): Int =
        (size * context.resources.displayMetrics.density + 0.5f).toInt()

    /** Phone controls should never inherit tablet-sized pill corners.
     * Explicit radius overrides remain available on tablets. */
    fun cornerDp(context: Context, requestedDp: Float): Float {
        if (!isCompact(context)) return requestedDp.coerceAtLeast(0f)
        return when {
            requestedDp >= 40f -> 10f  // Pill, navigation and button backgrounds
            requestedDp >= 20f -> 10f  // Large panels and dialogs
            requestedDp >= 14f -> 8f   // Cards and inputs
            requestedDp >= 9f -> 7f
            else -> requestedDp.coerceAtLeast(0f)
        }
    }

    /** A picture has a smaller corner than the separate outer picture card. */
    fun pictureCornerDp(context: Context): Float = if (isCompact(context)) 5f else 12f
    fun pictureFramePaddingDp(context: Context): Float = if (isCompact(context)) 4f else 8f

    fun shape(context: Context, color: Int, radiusDp: Float = theme.dimensions.cornerMedium,
              strokeColor: Int? = null, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(context, cornerDp(context, radiusDp)).toFloat()
            setColor(color)
            if (strokeColor != null) setStroke(dp(context, strokeDp).coerceAtLeast(1), strokeColor)
        }

    fun ripple(context: Context, color: Int,
               radiusDp: Float = theme.dimensions.cornerMedium,
               stroke: Int? = null): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(Color.argb(45, 20, 38, 78)),
            shape(context, color, radiusDp, stroke),
            shape(context, Color.WHITE, radiusDp)
        )

}
