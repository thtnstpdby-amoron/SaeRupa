package com.photobooth.kiosk

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import dev.reuseui.*
import org.json.JSONArray
import org.json.JSONObject

/*
 * THE EVENT EDIT PAGE. Each block of the page is one small function below, in the order they appear:
 *   startAndBasics()   start-screen picture/video + event name, countdown, retention, print copies
 *   colorsSection()    guest colours: swatches taken from the start screen, main/accent pick, look, ornaments, preview
 *   framesHeader()     "Frames" title + Choose file button
 *   frameGallery()     the frame cards (tap one to edit its slots)
 *   gifSection()       the GIF frame setting (comes from GifFrames.policy; empty for the default plain GIF)
 *   frameDialog()      the dialog that edits one frame (slots, per-frame GIF frame, "GIF only")
 * MainActivity only decides when to show the page and what Save / Back do. The draft event being edited is
 * `a.draft`; changing it here is not saved until the Save button is pressed.
 */
class EventEditor(private val a: MainActivity) {

    /** The whole page body. Reorder, add or remove sections here. */
    fun content(e: JSONObject, id: String): View {
        val c = a.vbox()
        a.addTo(c, startAndBasics(e, id))
        a.addTo(c, colorsSection(e))
        a.addTo(c, framesHeader(id))
        c.addView(frameGallery(e, id))
        gifSection(e, id)?.let { a.addTo(c, it) }
        return c
    }

    // ------------------------------------------------------------------------------------------ start screen + basics

    private fun startAndBasics(e: JSONObject, id: String): View {
        val nameEt = a.field("Event name").apply { setText(e.optString("name")); doAfterTextChanged { t -> e.put("name", t.toString()) } }
        val isVideo = e.optJSONObject("theme")?.optString("kind") == "video"
        val ss = a.card(16f, 12f)
        ss.addView(a.tv("Start Screen :", 24f, Theme.TEXT_DARK, Theme.serifBold), a.lp(-2, -2).apply { setMargins(a.u(6f), a.u(2f), 0, a.u(10f)) })
        ss.addView(a.ratioImg(9f / 16f).apply {
            scaleType = when (e.optJSONObject("theme")?.optString("displayMode", "crop")) {
                "fit" -> ImageView.ScaleType.FIT_CENTER
                "stretch" -> ImageView.ScaleType.FIT_XY
                else -> ImageView.ScaleType.CENTER_CROP
            }
            a.themeBitmap(e, 900)?.let { setImageBitmap(it) }
        }, a.lp(-1, -2))
        if (isVideo) ss.addView(a.tv("Video - plays in a loop", 16f, Theme.TEXT_DARK, Theme.sans), a.lp(-2, -2).apply { topMargin = a.u(8f); leftMargin = a.u(6f) })
        // Applies to both start-screen photos and MP4 videos, saved in the event draft.
        val themeSettings = e.optJSONObject("theme") ?: JSONObject().also { e.put("theme", it) }
        val displayModes = listOf(
            "crop" to "Fill screen (crop edges)",
            "fit" to "Fit entire photo/video",
            "stretch" to "Stretch to screen (distort)"
        )
        val activeMode = themeSettings.optString("displayMode", "crop")
        val displayModeSetting = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(a.tv("Start screen display", if (a.small()) 16f else 19f, Theme.TEXT_DARK, Theme.serifBold), a.lp(-1, -2))
            addView(a.dropdown(displayModes.firstOrNull { it.first == activeMode }?.second ?: displayModes.first().second, displayModes) { chosen ->
                themeSettings.put("displayMode", chosen)
                a.editScreen(id)
            }, a.lp(-1, -2).apply { topMargin = a.u(6f) })
        }
        ss.addView(displayModeSetting, a.lp(-1, -2).apply { topMargin = a.u(10f) })
        val br = LinearLayout(a)
        br.addView(a.pill("Choose file", 16f, Icons.ATTACH) { a.pick("theme", id) }, a.lp(0, -2, 1f).apply { rightMargin = a.u(5f) })
        br.addView(a.pill("Delete", 16f, Icons.DELETE) { e.getJSONObject("theme").remove("image"); e.getJSONObject("theme").remove("kind"); a.editScreen(id) }, a.lp(0, -2, 1f))
        ss.addView(br, a.lp(-1, -2).apply { topMargin = a.u(10f) })

        val st = a.card(16f, 12f)
        st.addView(a.tv("Event name :", 24f, Theme.TEXT_DARK, Theme.serifBold), a.lp(-2, -2).apply { setMargins(a.u(6f), a.u(2f), 0, a.u(8f)) })
        st.addView(nameEt, a.lp(-1, -2).apply { setMargins(a.u(4f), 0, a.u(4f), a.u(14f)) })
        listOf(
            a.stepper("Countdown (s) :", Icons.CLOCK, e.optInt("countdown", 3), 0, 30) { e.put("countdown", it) },
            // Guest capture count derives from the frame's slot photo sources, not from the event.
            a.stepper("Keep files for (days) :", Icons.CLOUD, e.optInt("retention", 10), 1, 365) { e.put("retention", it) },
            a.stepper("Max print copies per session :", Icons.PRINT, e.optInt("copies", 1), 1, 20) { e.put("copies", it) },
        ).forEach { st.addView(it, a.lp(-1, -2).apply { setMargins(a.u(4f), a.u(4f), a.u(4f), a.u(6f)) }) }

        val two = LinearLayout(a).apply {
            clipChildren = false
            orientation = if (UiKit.isCompact(a)) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        if (UiKit.isCompact(a)) {
            two.addView(ss, a.lp(-1, -2).apply { bottomMargin = a.u(12f) })
            two.addView(st, a.lp(-1, -2))
        } else {
            two.addView(ss, a.lp(0, -1, 1f).apply { rightMargin = a.u(7f) })
            two.addView(st, a.lp(0, -1, 1.1f))
        }
        return two
    }

    // ------------------------------------------------------------------------------------------ guest colours + look

    /**
     * Stored in the event as theme.palette { swatches:[colours found in the start screen], primary, accent },
     * theme.look ("glass" | "floating" | "solid") and theme.ornament ("blobs" | "bubbles" | "sparkles").
     * Picking a swatch only redraws this card, not the whole page.
     */
    private fun colorsSection(e: JSONObject): View {
        val th = e.optJSONObject("theme") ?: JSONObject().also { e.put("theme", it) }
        val box = a.card(16f, 12f)
        fun palette(): JSONObject = th.optJSONObject("palette") ?: JSONObject().also { th.put("palette", it) }

        fun fill() {
            box.removeAllViews()
            val pal = th.optJSONObject("palette")
            val swatches = GuestPalette.fromJson(pal?.optJSONArray("swatches"))
            val primary = if (pal != null && pal.has("primary")) pal.optInt("primary") else null
            val accent = if (pal != null && pal.has("accent")) pal.optInt("accent") else null
            val hasMedia = th.optString("image").isNotEmpty()

            box.addView(a.tv("Guest colors :", 24f, Theme.TEXT_DARK, Theme.serifBold), a.lp(-2, -2).apply { setMargins(a.u(6f), a.u(2f), 0, a.u(4f)) })
            box.addView(a.tv("Used for the guest screens and the background decorations. Suggestions come from the start screen.", 15f, Theme.TEXT_DARK, Theme.sans)
                .apply { alpha = 0.75f }, a.lp(-1, -2).apply { setMargins(a.u(6f), 0, a.u(6f), a.u(10f)) })

            if (!hasMedia) {
                box.addView(a.tv("Choose a start screen picture or video above to get color suggestions. Until then the default blue is used.",
                    16f, Theme.TEXT_DARK, Theme.sans), a.lp(-1, -2).apply { setMargins(a.u(6f), 0, a.u(6f), a.u(10f)) })
            } else if (swatches.isEmpty()) {
                box.addView(a.pill("Read colors from the start screen", 16f, Icons.IMAGE) {
                    a.busy("Reading colors...") { refreshPalette(e); a.runOnUiThread { fill() } }
                }, a.lp(-2, -2).apply { setMargins(a.u(6f), 0, 0, a.u(10f)) })
            } else {
                box.addView(a.tv("Main color", 18f, Theme.TEXT_DARK, Theme.serifBold), a.lp(-2, -2).apply { setMargins(a.u(6f), 0, 0, a.u(2f)) })
                val rowMain = UiFlowLayout(a, 2f)
                swatches.forEach { c -> rowMain.addView(swatchView(c, c == primary) { palette().put("primary", c); fill() }) }
                box.addView(rowMain, a.lp(-1, -2))
                box.addView(a.tv("Accent color", 18f, Theme.TEXT_DARK, Theme.serifBold), a.lp(-2, -2).apply { setMargins(a.u(6f), a.u(6f), 0, a.u(2f)) })
                val rowAccent = UiFlowLayout(a, 2f)
                rowAccent.addView(a.pill("Auto", 15f, bold = accent == null) { palette().remove("accent"); fill() },
                    ViewGroup.MarginLayoutParams(-2, -2).apply { setMargins(a.u(5f), a.u(5f), a.u(8f), a.u(5f)) })
                swatches.forEach { c -> rowAccent.addView(swatchView(c, c == accent) { palette().put("accent", c); fill() }) }
                box.addView(rowAccent, a.lp(-1, -2))
                val tools = LinearLayout(a)
                tools.addView(a.pill("Pick automatically", 16f, Icons.CHECK) {
                    GuestPalette.autoPick(swatches.map { GuestPalette.Swatch(it, 1f / swatches.size) })?.let { (p, ac) ->
                        palette().put("primary", p); if (ac != null) palette().put("accent", ac) else palette().remove("accent")
                    }
                    fill()
                }, a.lp(0, -2, 1f).apply { rightMargin = a.u(5f) })
                tools.addView(a.pill("Read start screen again", 16f, Icons.IMAGE) {
                    a.busy("Reading colors...") { refreshPalette(e); a.runOnUiThread { fill() } }
                }, a.lp(0, -2, 1f))
                box.addView(tools, a.lp(-1, -2).apply { setMargins(0, a.u(8f), 0, a.u(10f)) })
            }

            // Look of the control panels and of the background decoration.
            val looks = GuestLook.values().map { it.key to it.label }
            val ornaments = OrnamentStyle.values().map { it.key to it.label }
            val lookRow = LinearLayout(a).apply { orientation = if (UiKit.isCompact(a)) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL }
            fun labelled(title: String, current: String, opts: List<Pair<String, String>>, onPick: (String) -> Unit) = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                addView(a.tv(title, 18f, Theme.TEXT_DARK, Theme.serifBold), a.lp(-1, -2))
                addView(a.dropdown(opts.first { it.first == current }.second, opts) { onPick(it) }, a.lp(-1, -2).apply { topMargin = a.u(6f) })
            }
            val lookCol = labelled("Control panels", GuestLook.fromKey(th.optString("look")).key, looks) { th.put("look", it); fill() }
            val ornCol = labelled("Background decoration", OrnamentStyle.fromKey(th.optString("ornament")).key, ornaments) { th.put("ornament", it); fill() }
            if (UiKit.isCompact(a)) {
                lookRow.addView(lookCol, a.lp(-1, -2)); lookRow.addView(ornCol, a.lp(-1, -2).apply { topMargin = a.u(10f) })
            } else {
                lookRow.addView(lookCol, a.lp(0, -2, 1f).apply { rightMargin = a.u(7f) }); lookRow.addView(ornCol, a.lp(0, -2, 1f))
            }
            box.addView(lookRow, a.lp(-1, -2).apply { setMargins(a.u(4f), 0, a.u(4f), a.u(12f)) })

            box.addView(skinPreview(GuestSkin.forEvent(e)), a.lp(-1, a.u(190f)).apply { setMargins(a.u(4f), 0, a.u(4f), a.u(4f)) })
        }
        fill()
        return box
    }

    private fun swatchView(color: Int, selected: Boolean, onClick: () -> Unit): View = View(a).apply {
        val ring = if (selected) Theme.TEXT_DARK else Color.argb(90, 0, 0, 0)
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color); setStroke(a.u(if (selected) 4f else 1.5f), ring) }
        isClickable = true
        contentDescription = ColorMath.hex(color) + if (selected) ", selected" else ""
        setOnClickListener { onClick() }
        layoutParams = ViewGroup.MarginLayoutParams(a.u(44f), a.u(44f)).apply { setMargins(a.u(5f), a.u(5f), a.u(5f), a.u(5f)) }
    }

    /** Miniature guest screen: the real ornament background, a panel, sample text and a sample button in the chosen colors. */
    private fun skinPreview(skin: GuestSkin): View = FrameLayout(a).apply {
        background = GradientDrawable().apply { cornerRadius = a.u(16f).toFloat(); setColor(skin.background) }
        clipToOutline = true
        val bmp = GuestBackdropBuilder.preview(640, 380, skin)
        addView(ImageView(a).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(bmp) }, FrameLayout.LayoutParams(-1, -1))
        val panel = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(a.u(22f), a.u(14f), a.u(22f), a.u(14f))
            background = when (skin.look) {
                GuestLook.GLASS -> GradientDrawable().apply { cornerRadius = a.u(16f).toFloat(); setColor(Color.argb(GuestTuning.GLASS_ALPHA + 40, 255, 255, 255)); setStroke(2, Color.argb(150, 255, 255, 255)) }
                GuestLook.SOLID -> GradientDrawable().apply { cornerRadius = a.u(16f).toFloat(); setColor(skin.panelTint) }
                GuestLook.FLOATING -> null
            }
            addView(TextView(a).apply { text = "Sample text"; setTextColor(skin.text); textSize = 18f; typeface = Theme.serifBold })
            addView(TextView(a).apply {
                text = "START"; setTextColor(skin.onPrimary); textSize = 16f; typeface = Theme.serifBold; gravity = Gravity.CENTER
                setPadding(a.u(30f), a.u(10f), a.u(30f), a.u(10f))
                background = GradientDrawable().apply { cornerRadius = a.u(40f).toFloat(); setColor(skin.primary) }
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = a.u(10f) })
        }
        addView(panel, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
    }

    // ------------------------------------------------------------------------------------------ frames

    private fun framesHeader(id: String): View {
        val af = a.card(14f, 10f).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        af.addView(a.tv("Frames", 26f, Theme.TEXT_DARK, Theme.serifBold), a.lp(0, -2, 1f).apply { leftMargin = a.u(10f) })
        af.addView(a.pill("Choose file", 16f, Icons.ATTACH) { a.pick("frame", id) }, a.lp(-2, -2))
        return af
    }

    private fun frameGallery(e: JSONObject, id: String): View {
        val fr = e.getJSONArray("frames")
        val cards = (0 until fr.length()).map { i ->
            val f = fr.getJSONObject(i)
            val gifOnly = f.optBoolean("gifOnly")
            UiImageGallery.card(a,
                bitmap = a.thumb(Net.imgFile("f_" + f.getString("id")), 520),
                label = if (gifOnly) "Frame ${i + 1} · GIF only" else "Frame ${i + 1}", showCaption = gifOnly,
                heightDp = if (a.small()) 125f else 170f,
                maxWidthDp = 300f
            ) { frameDialog(id, i) }
        }
        return UiImageGallery.flow(a, cards, 12f)
    }

    /** The GIF frame setting under the frames list. Nothing is shown while the default plain-GIF policy is active. */
    private fun gifSection(e: JSONObject, id: String): View? {
        val inner = GifFrames.policy.eventSection(a, e) { a.editScreen(id) } ?: return null
        return a.card(14f, 12f).also { it.addView(inner, a.lp(-1, -2).apply { setMargins(a.u(10f), a.u(4f), a.u(10f), a.u(4f)) }) }
    }

    /** Edits one frame in a branded dialog. Slot edits are only applied to the draft when "Save slots" is pressed. */
    fun frameDialog(id: String, i: Int) {
        val e = a.draft ?: return
        val frames = e.getJSONArray("frames")
        if (i !in 0 until frames.length()) return
        val f = frames.getJSONObject(i)
        val bmp = a.thumb(Net.imgFile("f_" + f.optString("id")), 1600)
            ?: run { a.toast("Frame image missing"); return }
        val edited = JSONArray((f.optJSONArray("slots") ?: JSONArray()).toString())
        val editor = SlotEditor(a, bmp, edited)
        val dialogBody = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(8))
        }
        val stats = a.txt("", 16f)
        val help = a.txt("Tap a slot to select. Drag to move; drag the yellow handle to resize.", 15f)
        fun refresh() {
            val selected = editor.selectedIndex
            stats.text = "Slots: ${edited.length()} · Unique photos: ${slotsUniqueCount(edited)}" +
                if (selected >= 0) " · Selected slot ${selected + 1} uses photo ${editor.selectedSource() + 1}" else ""
        }
        editor.onChanged = { refresh() }
        dialogBody.addView(help, a.lp(-1, -2))
        dialogBody.addView(editor, a.lp(-1, a.dp(360)))
        dialogBody.addView(stats, a.lp(-1, -2))
        fun actions(vararg pair: Pair<String, () -> Unit>) {
            // Wrap editing tools rather than compressing four labels into tiny buttons.
            val bar = UiFlowLayout(a, 6f)
            pair.forEach { (label, action) ->
                bar.addView(a.btn(label) { action(); refresh() }.apply {
                    textSize = if (UiKit.isCompact(a)) 12f else 13f
                    setSingleLine(true)
                    minHeight = UiKit.dp(a, 40f)
                }, ViewGroup.MarginLayoutParams(-2, -2).apply { setMargins(a.dp(2), a.dp(3), a.dp(2), a.dp(3)) })
            }
            dialogBody.addView(bar, a.lp(-1, -2))
        }
        actions("Add slot" to {
            editor.addMode = true
            help.text = "Drag across an empty area to draw a new slot"
        }, "Delete slot" to { editor.removeSelected() },
            "Rotate -5°" to { editor.rotateSelected(-5f) },
            "Rotate +5°" to { editor.rotateSelected(5f) })
        actions("Order ↑" to { editor.swapOrder(-1) }, "Order ↓" to { editor.swapOrder(1) },
            "Photo -" to { editor.setSource(-1) }, "Photo +" to { editor.setSource(1) })
        actions("Repeat two columns" to { editor.applyTwoColumnRepeat() },
            "All unique" to { editor.setUniqueMapping() })

        // Per-frame GIF frame (only when the PerFrameGifPolicy is active).
        GifFrames.policy.frameSection(a, e, f) { }?.let { dialogBody.addView(it, a.lp(-1, -2).apply { topMargin = a.dp(14) }) }
        // A one-slot frame can be kept for GIFs only and hidden from the guests' frame list.
        val gifOnlySwitch = UiControls.toggle(a).apply {
            text = "Use only as a GIF frame (hide from guests)"
            isChecked = f.optBoolean("gifOnly")
        }
        dialogBody.addView(gifOnlySwitch, a.lp(-1, -2).apply { topMargin = a.dp(14) })
        dialogBody.addView(a.txt("Only frames with exactly one slot can be GIF-only.", 13f).apply { alpha = 0.7f }, a.lp(-1, -2))
        refresh()

        val scroller = ScrollView(a).apply { addView(dialogBody) }
        UiDialogs.show(a,
            title = "Edit frame: ${f.optString("name", "Frame")}",
            content = scroller,
            actions = listOf(
                UiDialogAction("Cancel"),
                UiDialogAction("Delete frame", UiButtonRole.DESTRUCTIVE) {
                    a.confirm("Delete this frame?") { frames.remove(i); a.editScreen(id) }
                },
                UiDialogAction("Save slots", UiButtonRole.PRIMARY) {
                    f.put("slots", edited)
                    if (gifOnlySwitch.isChecked && edited.length() == 1) f.put("gifOnly", true) else f.remove("gifOnly")
                    a.editScreen(id)
                }
            ), widthDp = 900f)
    }

    private fun slotsUniqueCount(slots: JSONArray): Int {
        if (slots.length() == 0) return 1
        return (0 until slots.length()).maxOf { i ->
            slots.getJSONObject(i).optInt("source", -1).let { if (it >= 0) it else i }
        } + 1
    }

    companion object {
        /**
         * Reads the colours of the start screen picture/video into theme.palette.swatches and sets the automatic main
         * and accent colour. Called when the start screen media changes (MainActivity.onPicked) and from the editor.
         * Runs the extraction on the calling thread, so call it off the UI thread. Returns false if nothing was found.
         */
        fun refreshPalette(e: JSONObject): Boolean {
            val th = e.optJSONObject("theme") ?: return false
            val img = th.optString("image")
            if (img.isEmpty()) return false
            val swatches = GuestPalette.fromFile(Net.imgFile("t_$img"), th.optString("kind") == "video")
            if (swatches.isEmpty()) return false
            val pal = th.optJSONObject("palette") ?: JSONObject().also { th.put("palette", it) }
            pal.put("swatches", GuestPalette.toJson(swatches))
            GuestPalette.autoPick(swatches)?.let { (p, ac) ->
                pal.put("primary", p)
                if (ac != null) pal.put("accent", ac) else pal.remove("accent")
            }
            return true
        }
    }
}
