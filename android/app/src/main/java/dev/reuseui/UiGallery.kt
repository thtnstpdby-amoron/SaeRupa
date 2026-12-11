package dev.reuseui

import android.content.Context
import android.graphics.Bitmap
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Simple wrap layout: row items retain their own width and are laid out left-to-right. */
class UiFlowLayout(context: Context, gapDp: Float = 12f) : ViewGroup(context) {
    init {
        // Reserve room for child elevations on every side of the wrapping list.
        // Without this, the first and last cards have their shadows clipped.
        val safeInset = UiKit.dp(context, 12f)
        setPadding(safeInset, safeInset, safeInset, safeInset)
        clipChildren = false
        clipToPadding = false
    }

    var gap: Int = UiKit.dp(context, gapDp)
        set(value) { field = value.coerceAtLeast(0); requestLayout() }

    override fun generateDefaultLayoutParams(): ViewGroup.LayoutParams =
        ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    override fun generateLayoutParams(p: ViewGroup.LayoutParams): ViewGroup.LayoutParams =
        ViewGroup.MarginLayoutParams(p)
    override fun checkLayoutParams(p: ViewGroup.LayoutParams): Boolean =
        p is ViewGroup.MarginLayoutParams

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthLimit = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
            .coerceAtLeast(1)
        val bounded = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
        var rowWidth = 0
        var rowHeight = 0
        var totalHeight = paddingTop + paddingBottom
        var widest = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            measureChildWithMargins(c, widthMeasureSpec, 0, heightMeasureSpec, 0)
            val lp = c.layoutParams as ViewGroup.MarginLayoutParams
            val w = c.measuredWidth + lp.leftMargin + lp.rightMargin
            val h = c.measuredHeight + lp.topMargin + lp.bottomMargin
            val gapBefore = if (rowWidth == 0) 0 else gap
            if (bounded && rowWidth > 0 && rowWidth + gapBefore + w > widthLimit) {
                totalHeight += rowHeight + gap
                widest = maxOf(widest, rowWidth)
                rowWidth = w
                rowHeight = h
            } else {
                rowWidth += gapBefore + w
                rowHeight = maxOf(rowHeight, h)
            }
        }
        totalHeight += rowHeight
        widest = maxOf(widest, rowWidth)
        setMeasuredDimension(
            resolveSize(widest + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(totalHeight, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val widthLimit = r - l - paddingRight
        var left = paddingLeft
        var top = paddingTop
        var rowHeight = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            val lp = c.layoutParams as ViewGroup.MarginLayoutParams
            val w = c.measuredWidth + lp.leftMargin + lp.rightMargin
            val h = c.measuredHeight + lp.topMargin + lp.bottomMargin
            if (left > paddingLeft && left + w > widthLimit) {
                left = paddingLeft
                top += rowHeight + gap
                rowHeight = 0
            }
            val childX = left + lp.leftMargin
            val childY = top + lp.topMargin
            c.layout(childX, childY, childX + c.measuredWidth, childY + c.measuredHeight)
            left += w + gap
            rowHeight = maxOf(rowHeight, h)
        }
    }
}

/** Equal preview heights, width derived from aspect ratio. The flow chooses row breaks. */
object UiImageGallery {
    fun flow(context: Context, items: List<View>, gapDp: Float = 12f): UiFlowLayout =
        UiFlowLayout(context, gapDp).apply {
            items.forEach { addView(it, ViewGroup.MarginLayoutParams(it.layoutParams?.width ?: -2, it.layoutParams?.height ?: -2)) }
        }

    /** Fixed count of equally wide columns, independent of child aspect-ratio metadata.
     * Useful for compact selection grids such as filter presets. */
    fun columns(context: Context, items: List<View>, columns: Int = 2,
                gapDp: Float = 8f, maxItemWidthDp: Float? = null): LinearLayout = LinearLayout(context).apply {
        require(columns > 0)
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        val spacing = UiKit.dp(context, gapDp)
        items.chunked(columns).forEachIndexed { rowIndex, rowItems ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }
            rowItems.forEachIndexed { index, item ->
                val cell: View = if (maxItemWidthDp == null) item else {
                    val limit = UiKit.dp(context, UiKit.adaptive(context, maxItemWidthDp))
                    object : FrameLayout(context) {
                        override fun onMeasure(wSpec: Int, hSpec: Int) {
                            // Reserve the whole grid cell but cap the width of its image card.
                            val slotWidth = View.MeasureSpec.getSize(wSpec)
                            val contentWidth = minOf(slotWidth, limit)
                            super.onMeasure(View.MeasureSpec.makeMeasureSpec(
                                contentWidth, View.MeasureSpec.EXACTLY), hSpec)
                            setMeasuredDimension(slotWidth, measuredHeight)
                        }
                    }.apply {
                        addView(item, FrameLayout.LayoutParams(-1, -2, Gravity.START))
                    }
                }
                row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) leftMargin = spacing
                })
            }
            repeat(columns - rowItems.size) {
                row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    leftMargin = spacing
                })
            }
            addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                if (rowIndex > 0) topMargin = spacing
            })
        }
    }

    /**
     * An image belongs to an INNER picture surface; a distinct, padded OUTER card
     * provides the visual frame. Height is equal across cards; width follows the bitmap.
     * No padding is applied inside the picture surface itself.
     */
    fun card(context: Context, bitmap: Bitmap?, label: String? = null,
             heightDp: Float = 164f, minWidthDp: Float = 72f, maxWidthDp: Float = 280f,
             aspectRatio: Float? = null, selected: Boolean = false,
             placeholderText: String = "Image unavailable",
             showCaption: Boolean = true,
             onClick: () -> Unit): View {
        val compact = UiKit.isCompact(context)
        val displayHeightDp = UiKit.adaptive(context, heightDp)
        val ratio = aspectRatio ?: bitmap?.let {
            it.width.toFloat() / it.height.coerceAtLeast(1)
        } ?: 0.65f
        val innerWidthDp = (displayHeightDp * ratio).coerceIn(
            UiKit.adaptive(context, minWidthDp), UiKit.adaptive(context, maxWidthDp))
        val framePad = UiKit.dp(context, UiKit.pictureFramePaddingDp(context))
        val outerWidth = UiKit.dp(context, innerWidthDp) + framePad * 2
        val imageHeight = UiKit.dp(context, displayHeightDp)
        val p = UiKit.theme.palette
        val border = if (selected) p.primary else p.outline
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.ripple(context,
                if (selected) p.primary else p.secondary,
                if (compact) 10f else 18f, border)
            setPadding(framePad, framePad, framePad, framePad)
            isClickable = true
            isFocusable = true
            contentDescription = label ?: "Picture"
            addView(FrameLayout(context).apply {
                val imageRadius = UiKit.pictureCornerDp(context)
                background = UiKit.shape(context, p.canvas, imageRadius)
                clipToOutline = true
                addView(UiRoundedImageView(context, imageRadius).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    if (bitmap != null) setImageBitmap(bitmap)
                    contentDescription = label ?: "Picture"
                }, FrameLayout.LayoutParams(-1, -1))
                if (bitmap == null) addView(TextView(context).apply {
                    text = placeholderText
                    textSize = if (compact) 10f else 11f
                    gravity = Gravity.CENTER
                    setTextColor(p.muted)
                }, FrameLayout.LayoutParams(-1, -1))
                if (selected) addView(TextView(context).apply {
                    text = "✓"
                    textSize = if (compact) 12f else 16f
                    gravity = Gravity.CENTER
                    setTextColor(p.onPrimary)
                    background = UiKit.shape(context, p.primary, 100f)
                }, FrameLayout.LayoutParams(UiKit.dp(context, if (compact) 20f else 27f),
                    UiKit.dp(context, if (compact) 20f else 27f), Gravity.TOP or Gravity.END))
            }, LinearLayout.LayoutParams(-1, imageHeight))
            if (showCaption && !label.isNullOrBlank()) addView(TextView(context).apply {
                text = label
                textSize = if (compact) 11f else 12.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(p.text)
                typeface = UiKit.theme.regularFont
            }, LinearLayout.LayoutParams(-1, UiKit.dp(context, if (compact) 25f else 36f)))
            layoutParams = ViewGroup.LayoutParams(outerWidth, -2)
            setOnClickListener { onClick() }
        }
    }

    /** Same framed-image design, with width updated when its network image arrives. */
    fun adaptiveCard(context: Context, label: String, heightDp: Float = 160f,
                     minWidthDp: Float = 85f, maxWidthDp: Float = 300f,
                     showCaption: Boolean = true,
                     onClick: () -> Unit, imageLoader: (ImageView) -> Unit): View {
        val compact = UiKit.isCompact(context)
        val effectiveHeight = UiKit.adaptive(context, heightDp)
        val heightPx = UiKit.dp(context, effectiveHeight)
        val framePad = UiKit.dp(context, UiKit.pictureFramePaddingDp(context))
        val p = UiKit.theme.palette
        var host: LinearLayout? = null
        fun cardWidth(ratio: Float): Int = UiKit.dp(context,
            (effectiveHeight * ratio).coerceIn(
                UiKit.adaptive(context, minWidthDp), UiKit.adaptive(context, maxWidthDp))) + framePad * 2
        val innerRadius = UiKit.pictureCornerDp(context)
        val image = object : UiRoundedImageView(context, innerRadius) {
            override fun setImageBitmap(bm: Bitmap?) {
                super.setImageBitmap(bm)
                if (bm != null && bm.height > 0) {
                    host?.let { parent ->
                        val params = parent.layoutParams
                        val calculated = cardWidth(bm.width.toFloat() / bm.height)
                        if (params != null && params.width != calculated) {
                            params.width = calculated
                            parent.layoutParams = params
                        }
                    }
                }
            }
        }.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = UiKit.shape(context, p.canvas, innerRadius)
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.ripple(context, p.secondary,
                if (compact) 10f else 18f, p.outline)
            setPadding(framePad, framePad, framePad, framePad)
            isClickable = true
            isFocusable = true
            contentDescription = label
            addView(FrameLayout(context).apply {
                background = UiKit.shape(context, p.canvas, innerRadius)
                clipToOutline = true
                addView(image, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(-1, heightPx))
            if (showCaption) addView(TextView(context).apply {
                text = label
                textSize = if (compact) 11f else 12.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(p.text)
            }, LinearLayout.LayoutParams(-1, UiKit.dp(context, if (compact) 28f else 40f)))
            layoutParams = ViewGroup.LayoutParams(cardWidth(0.7f), -2)
            setOnClickListener { onClick() }
        }
        host = card
        imageLoader(image)
        return card
    }

}
