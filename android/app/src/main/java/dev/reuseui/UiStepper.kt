package dev.reuseui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** One numeric control with independent compact/admin and large/guest presentations. */
enum class UiStepperStyle { COMPACT, DEFAULT, GUEST }

class UiStepper(
    context: Context,
    label: String? = null,
    icon: Drawable? = null,
    initialValue: Int = 0,
    minimum: Int = 0,
    maximum: Int = 100,
    private val style: UiStepperStyle = UiStepperStyle.DEFAULT,
    private val canIncrement: (() -> Boolean)? = null,
    private val onLimitReached: (() -> Unit)? = null,
    private val onValueChanged: (Int) -> Unit = {}
) : LinearLayout(context) {
    private var lower = minimum
    private var upper = maximum.coerceAtLeast(minimum)
    var value: Int = initialValue.coerceIn(lower, upper)
        private set
    private val valueLabel = TextView(context)
    private val decrease: View
    private val increase: View

    init {
        gravity = Gravity.CENTER_VERTICAL
        orientation = HORIZONTAL
        if (style == UiStepperStyle.COMPACT) {
            background = UiKit.shape(context, UiKit.theme.palette.surface,
                UiKit.theme.dimensions.cornerMedium, UiKit.theme.palette.outline)
            val h = UiKit.dp(context, 12f); val v = UiKit.dp(context, 6f)
            setPadding(h, v, h, v)
        }
        if (icon != null && style != UiStepperStyle.GUEST) {
            addView(ImageView(context).apply { setImageDrawable(icon) }, LayoutParams(
                UiKit.dp(context, 20f), UiKit.dp(context, 20f)).apply {
                rightMargin = UiKit.dp(context, 8f)
            })
        }
        if (!label.isNullOrBlank()) {
            addView(UiPrimitives.text(context, label,
                if (style == UiStepperStyle.GUEST) 18f else 15f),
                LayoutParams(0, -2, 1f).apply { rightMargin = UiKit.dp(context, 8f) })
        }
        val phone = UiKit.isCompact(context)
        val buttonSize = if (style == UiStepperStyle.GUEST && !phone)
            UiButtonSize.LARGE else UiButtonSize.COMPACT
        // Use drawn chevrons instead of font glyphs: perfectly centered at every density.
        decrease = UiButtons.icon(context, StepperChevron(false, UiKit.theme.palette.text), "Decrease value",
            UiButtonRole.SECONDARY, buttonSize) { change(value - 1) }
        increase = UiButtons.icon(context, StepperChevron(true, UiKit.theme.palette.text), "Increase value",
            UiButtonRole.PRIMARY, buttonSize) {
            if (value < upper && canIncrement?.invoke() == false) onLimitReached?.invoke()
            else change(value + 1)
        }
        val slotWidth = if (style == UiStepperStyle.GUEST) {
            if (phone) 42f else 58f
        } else if (phone) 34f else 42f
        val labelSp = if (style == UiStepperStyle.GUEST) {
            if (phone) 20f else 24f
        } else if (phone) 16f else 19f
        valueLabel.apply {
            textSize = labelSp
            typeface = UiKit.theme.boldFont
            gravity = Gravity.CENTER
            setTextColor(UiKit.theme.palette.text)
            contentDescription = "Value"
        }
        val actionWidth = if (phone) 42f else if (style == UiStepperStyle.GUEST) 56f else 42f
        addView(decrease, LayoutParams(UiKit.dp(context, actionWidth), -2))
        addView(valueLabel, LayoutParams(UiKit.dp(context, slotWidth), -2))
        addView(increase, LayoutParams(UiKit.dp(context, actionWidth), -2))
        refresh()
    }

    private fun change(next: Int) {
        if (next !in lower..upper || next == value) return
        value = next
        refresh()
        onValueChanged(value)
    }

    fun setValue(newValue: Int) {
        value = newValue.coerceIn(lower, upper)
        refresh()
    }

    private fun refresh() {
        valueLabel.text = value.toString()
        decrease.isEnabled = value > lower
        increase.isEnabled = value < upper
        decrease.alpha = if (decrease.isEnabled) 1f else 0.35f
        increase.alpha = if (increase.isEnabled) 1f else 0.35f
    }
}

/** Draws symmetric, center-aligned arrows without relying on font baselines. */
private class StepperChevron(private val right: Boolean, private val tint: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val scale = (minOf(b.width(), b.height()) / 23f).coerceAtLeast(0.1f)
        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(scale, scale)
        val dir = if (right) 1f else -1f
        canvas.drawLine(-dir * 3.5f, -5.5f, dir * 2.5f, 0f, paint)
        canvas.drawLine(dir * 2.5f, 0f, -dir * 3.5f, 5.5f, paint)
        canvas.restore()
    }
    override fun getIntrinsicWidth(): Int = 23
    override fun getIntrinsicHeight(): Int = 23
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Android")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
