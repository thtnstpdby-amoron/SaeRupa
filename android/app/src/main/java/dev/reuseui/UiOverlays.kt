package dev.reuseui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView

/** Action callbacks run after dismissing the dialog, consistent with standard Android dialogs. */
data class UiDialogAction(
    val label: String,
    val role: UiButtonRole = UiButtonRole.SECONDARY,
    val onClick: () -> Unit = {}
)

object UiDialogs {
    fun show(context: Context, title: String,
             message: String? = null,
             content: View? = null,
             actions: List<UiDialogAction> = listOf(UiDialogAction("Close")),
             widthDp: Float = 620f,
             cancelOnOutside: Boolean = true,
             scrollContent: Boolean = true): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val surface = UiPrimitives.surface(context,
            if (UiKit.isCompact(context)) 12f else 18f,
            UiKit.theme.dimensions.cornerLarge)
        val heading = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(UiPrimitives.text(context, title,
                if (UiKit.isCompact(context)) 18f else 22f, true),
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(UiButtons.create(context, "×", UiButtonRole.TERTIARY,
                UiButtonSize.COMPACT) { dialog.dismiss() },
                LinearLayout.LayoutParams(UiKit.dp(context, 44f), -2))
        }
        surface.addView(heading, LinearLayout.LayoutParams(-1, -2))
        if (!message.isNullOrBlank()) {
            surface.addView(UiPrimitives.text(context, message,
                if (UiKit.isCompact(context)) 14f else 16f),
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = UiKit.dp(context, 14f)
                })
        }
        // A landscape phone has enough horizontal room for a single-row footer;
        // a narrow portrait phone uses full-width stacked actions instead.
        val widthDp = context.resources.displayMetrics.widthPixels /
            context.resources.displayMetrics.density
        val stackedActions = UiKit.isCompact(context) && widthDp < 520f
        if (content != null) {
            // Live media needs a stable SurfaceView: do not put it in a ScrollView.
            val scroller: View = if (!scrollContent) content
                else if (content is ScrollView) content
                else ScrollView(context).apply {
                    isVerticalScrollBarEnabled = false
                    addView(content)
                }
            // Keep actions visible even when an editor contains large or tall content.
            val availableHeight = context.resources.displayMetrics.heightPixels
            val footerEstimate = if (stackedActions) actions.size * UiKit.dp(context, 48f)
                else UiKit.dp(context, 62f)
            val maxContentHeight = (availableHeight * 0.87f).toInt() -
                footerEstimate - UiKit.dp(context, if (stackedActions) 96f else 115f)
            val contentHeight = if (content is ScrollView)
                minOf(UiKit.dp(context, 490f), maxContentHeight.coerceAtLeast(UiKit.dp(context, 80f)))
            else -2
            surface.addView(scroller, LinearLayout.LayoutParams(-1, contentHeight).apply {
                topMargin = UiKit.dp(context, 16f)
            })
        }
        if (actions.isNotEmpty()) {
            val stacked = stackedActions
            val actionRow = LinearLayout(context).apply {
                orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = if (stacked) Gravity.CENTER else Gravity.END
            }
            actions.forEachIndexed { index, action ->
                val button = UiButtons.create(context, action.label, action.role,
                    if (stacked) UiButtonSize.COMPACT else UiButtonSize.DEFAULT) {
                    dialog.dismiss()
                    action.onClick()
                }.apply {
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                actionRow.addView(button, if (stacked) {
                    LinearLayout.LayoutParams(-1, UiKit.dp(context, 42f)).apply {
                        if (index > 0) topMargin = UiKit.dp(context, 6f)
                    }
                } else {
                    LinearLayout.LayoutParams(0, UiKit.dp(context, 48f), 1f).apply {
                        if (index > 0) leftMargin = UiKit.dp(context, 8f)
                    }
                })
            }
            surface.addView(actionRow, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = UiKit.dp(context, 12f)
            })
        }
        dialog.setContentView(surface)
        dialog.setCanceledOnTouchOutside(cancelOnOutside)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.55f; gravity = Gravity.CENTER }
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
        val availableWidth = context.resources.displayMetrics.widthPixels
        val availableHeight = context.resources.displayMetrics.heightPixels
        dialog.window?.setLayout(
            minOf(UiKit.dp(context, widthDp), (availableWidth * 0.94f).toInt()),
            WindowManager.LayoutParams.WRAP_CONTENT
        )
        // Enforce a window maximum height while letting short confirmations hug content.
        surface.post {
            val allowed = (availableHeight * 0.88f).toInt()
            if (surface.height > allowed) dialog.window?.setLayout(
                minOf(UiKit.dp(context, widthDp), (availableWidth * 0.94f).toInt()), allowed)
        }
        return dialog
    }

    fun confirm(context: Context, message: String,
                confirmLabel: String = "Confirm", cancelLabel: String = "Cancel",
                destructive: Boolean = false, onConfirm: () -> Unit): Dialog =
        show(context, "Confirmation", message, actions = listOf(
            UiDialogAction(cancelLabel),
            UiDialogAction(confirmLabel, if (destructive) UiButtonRole.DESTRUCTIVE
                else UiButtonRole.PRIMARY, onConfirm)
        ), widthDp = 480f)
}

data class UiMenuItem(val id: String, val title: String)

object UiMenus {
    fun show(anchor: View, options: List<UiMenuItem>, selected: String? = null,
             onSelect: (String) -> Unit) {
        if (options.isEmpty()) return
        val context = anchor.context
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.shape(context, UiKit.theme.palette.surface,
                UiKit.theme.dimensions.cornerMedium, UiKit.theme.palette.outline)
            setPadding(UiKit.dp(context, 6f), UiKit.dp(context, 6f),
                UiKit.dp(context, 6f), UiKit.dp(context, 6f))
        }
        val popup = PopupWindow(context)
        options.forEach { option ->
            list.addView(TextView(context).apply {
                text = if (option.id == selected) "✓  ${option.title}" else option.title
                textSize = if (UiKit.isCompact(context)) 14f else 16f
                typeface = if (option.id == selected) UiKit.theme.boldFont else UiKit.theme.regularFont
                setTextColor(UiKit.theme.palette.text)
                background = UiKit.ripple(context,
                    if (option.id == selected) UiKit.theme.palette.secondary else UiKit.theme.palette.surface,
                    UiKit.theme.dimensions.cornerSmall)
                setPadding(UiKit.dp(context, 14f), UiKit.dp(context, 13f),
                    UiKit.dp(context, 14f), UiKit.dp(context, 13f))
                minHeight = UiKit.dp(context, UiKit.theme.dimensions.touchTarget)
                isClickable = true
                isFocusable = true
                setOnClickListener { popup.dismiss(); onSelect(option.id) }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        popup.contentView = scroll
        val displayWidth = context.resources.displayMetrics.widthPixels
        popup.width = minOf(UiKit.dp(context,
            if (UiKit.isCompact(context)) 230f else 300f),
            (displayWidth * 0.85f).toInt())
        popup.height = minOf(UiKit.dp(context, 340f),
            options.size * UiKit.dp(context, 50f) + UiKit.dp(context, 12f))
        popup.isFocusable = true
        popup.isOutsideTouchable = true
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.elevation = UiKit.dp(context, 8f).toFloat()
        popup.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        popup.showAsDropDown(anchor, 0, UiKit.dp(context, 4f))
    }
}
