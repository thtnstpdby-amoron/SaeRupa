package com.photobooth.kiosk

import android.graphics.Color
import dev.reuseui.UiTheme
import org.json.JSONObject

/*
 * GUEST LOOK. Everything that decides how the guest screens look is in the four Guest*.kt files:
 *   GuestSkin.kt     (this file)  colours, tunable numbers, how colours are derived
 *   GuestPalette.kt  pulls colours out of the start-screen image/video
 *   GuestBackdrop.kt draws the ornament background + its blurred copy
 *   GuestGlass.kt    frosted panel background + the floating photo with a shadow
 * The admin screens never use any of this.
 */

/** Numbers you are most likely to want to tweak. */
object GuestTuning {
    /** Frosted panels: opacity (0-255) of the white tint over the blurred background. Higher = more solid. */
    const val GLASS_ALPHA = 92
    /** Thin light line around a glass panel (0-255). */
    const val GLASS_BORDER_ALPHA = 140
    /** The background is shrunk by this factor before blurring. Higher = faster and blurrier. */
    const val BLUR_DOWNSCALE = 8
    /** Box-blur radius on the shrunk copy. Higher = blurrier glass. */
    const val BLUR_RADIUS = 4
    /** Width in pixels of the generated ornament bitmap (it is stretched to the screen). */
    const val BACKDROP_MAX_WIDTH = 1000
    /** How far the floating photo's shadow spreads, in dp. */
    const val SHADOW_DP = 16f
    /** Shadow darkness (0-255). */
    const val SHADOW_ALPHA = 85
    /** The shadow sits this many dp lower than the photo, like light from above. */
    const val SHADOW_OFFSET_DP = 5f
    /** Text must reach at least this contrast ratio against the page and panels (WCAG AAA is 7). */
    const val MIN_TEXT_CONTRAST = 7.0
    /** Selected-item fills must keep this contrast with the text drawn on them. */
    const val MIN_FILL_CONTRAST = 4.5
    /** Used when an event has no palette saved yet. */
    val DEFAULT_PRIMARY: Int = Color.parseColor("#A1E3FF")
}

enum class GuestLook(val key: String, val label: String) {
    /** Controls sit on a frosted, semi-transparent panel. */
    GLASS("glass", "Frosted glass"),
    /** No panel: buttons and lists float straight on the background. */
    FLOATING("floating", "Floating"),
    /** The old look: solid coloured panels and a white preview card. */
    SOLID("solid", "Solid");
    companion object { fun fromKey(k: String?) = values().firstOrNull { it.key == k } ?: GLASS }
}

enum class OrnamentStyle(val key: String, val label: String) {
    BLOBS("blobs", "Soft blobs"),
    BUBBLES("bubbles", "Bubbles"),
    SPARKLES("sparkles", "Sparkles");
    companion object { fun fromKey(k: String?) = values().firstOrNull { it.key == k } ?: BLOBS }
}

/** Small, dependency-free colour helpers. */
object ColorMath {
    fun mix(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        fun ch(x: Int, y: Int) = (x + (y - x) * f).toInt().coerceIn(0, 255)
        return Color.rgb(ch(Color.red(a), Color.red(b)), ch(Color.green(a), Color.green(b)), ch(Color.blue(a), Color.blue(b)))
    }
    fun luminance(c: Int): Double {
        fun lin(v: Int): Double { val s = v / 255.0; return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4) }
        return 0.2126 * lin(Color.red(c)) + 0.7152 * lin(Color.green(c)) + 0.0722 * lin(Color.blue(c))
    }
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a); val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }
    /** Moves [fg] towards black (on a light [bg]) or white (on a dark [bg]) until it is readable. */
    fun withContrast(fg: Int, bg: Int, min: Double): Int {
        val target = if (luminance(bg) > 0.4) Color.BLACK else Color.WHITE
        var c = fg; var i = 0
        while (contrast(c, bg) < min && i < 40) { c = mix(c, target, 0.1f); i++ }
        return c
    }
    fun hue(c: Int): Float { val hsv = FloatArray(3); Color.colorToHSV(c, hsv); return hsv[0] }
    fun saturation(c: Int): Float { val hsv = FloatArray(3); Color.colorToHSV(c, hsv); return hsv[1] }
    fun value(c: Int): Float { val hsv = FloatArray(3); Color.colorToHSV(c, hsv); return hsv[2] }
    fun hsv(h: Float, s: Float, v: Float): Int = Color.HSVToColor(floatArrayOf(((h % 360f) + 360f) % 360f, s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))
    fun hex(c: Int) = String.format("#%06X", 0xFFFFFF and c)
}

/**
 * The resolved look of the guest screens for one event. Build it with [forEvent]; every colour that guest
 * screens use is derived from just [primary] and [accent], and text is always forced to be readable.
 */
data class GuestSkin(
    val primary: Int,        // main colour: primary buttons, ornaments
    val accent: Int,         // second ornament colour
    val fill: Int,           // primary, lightened until dark text is readable on it (selected items, badges)
    val background: Int,     // page background: a very light tint of primary
    val panelTint: Int,      // solid panel colour (SOLID look) and the fallback behind glass
    val text: Int,           // main text colour, readable on background and panels
    val onPrimary: Int,      // text drawn on top of primary
    val muted: Int,          // secondary text
    val outline: Int,        // thin borders
    val look: GuestLook,
    val ornament: OrnamentStyle,
    val glassAlpha: Int = GuestTuning.GLASS_ALPHA,
    val seed: Long           // makes the ornament layout stable for an event
) {
    /** The guest palette for the shared UI library (buttons, chips, dialogs). */
    fun uiTheme(base: UiTheme): UiTheme = base.copy(palette = base.palette.copy(
        primary = primary, onPrimary = onPrimary, secondary = panelTint, surface = Color.WHITE,
        canvas = background, text = text, muted = muted, outline = outline))

    companion object {
        /** The skin of the guest session that is running right now. Replaced by MainActivity when a session starts. */
        @Volatile var active: GuestSkin = fromColors(GuestTuning.DEFAULT_PRIMARY, null, GuestLook.GLASS, OrnamentStyle.BLOBS, 1L)

        /** Reads theme.palette.primary/accent, theme.look and theme.ornament from the event. */
        fun forEvent(ev: JSONObject?): GuestSkin {
            val th = ev?.optJSONObject("theme")
            val pal = th?.optJSONObject("palette")
            val primary = if (pal != null && pal.has("primary")) pal.optInt("primary") else GuestTuning.DEFAULT_PRIMARY
            val accent = if (pal != null && pal.has("accent")) pal.optInt("accent") else null
            val seed = (ev?.optString("id", "") ?: "").hashCode().toLong() + 17L
            return fromColors(primary, accent, GuestLook.fromKey(th?.optString("look")),
                OrnamentStyle.fromKey(th?.optString("ornament")), seed)
        }

        fun fromColors(primary: Int, accent: Int?, look: GuestLook, ornament: OrnamentStyle, seed: Long): GuestSkin {
            val p = Color.rgb(Color.red(primary), Color.green(primary), Color.blue(primary))
            val background = ColorMath.mix(p, Color.WHITE, 0.90f)
            val panel = ColorMath.mix(p, Color.WHITE, 0.82f)
            // A very dark version of the main hue, then pushed until it passes the contrast target on both surfaces.
            val darkBase = ColorMath.hsv(ColorMath.hue(p), 0.55f, 0.20f)
            var text = ColorMath.withContrast(darkBase, background, GuestTuning.MIN_TEXT_CONTRAST)
            text = ColorMath.withContrast(text, panel, GuestTuning.MIN_TEXT_CONTRAST)
            // Text on a primary button: the tinted text colour if it reads well, else pure white or black (one of them always reaches 4.5).
            val onPrimary = when {
                ColorMath.contrast(text, p) >= GuestTuning.MIN_FILL_CONTRAST -> text
                ColorMath.contrast(Color.WHITE, p) >= ColorMath.contrast(Color.BLACK, p) -> Color.WHITE
                else -> Color.BLACK
            }
            var fill = p; var i = 0
            while (ColorMath.contrast(text, fill) < GuestTuning.MIN_FILL_CONTRAST && i < 30) { fill = ColorMath.mix(fill, Color.WHITE, 0.1f); i++ }
            val second = accent ?: ColorMath.hsv(ColorMath.hue(p) + 35f, maxOf(0.35f, ColorMath.saturation(p) * 0.8f), 0.98f)
            return GuestSkin(
                primary = p, accent = second, fill = fill, background = background, panelTint = panel,
                text = text, onPrimary = onPrimary,
                muted = ColorMath.withContrast(ColorMath.mix(text, background, 0.4f), background, 4.5),
                outline = ColorMath.mix(p, Color.WHITE, 0.55f),
                look = look, ornament = ornament, seed = seed)
        }
    }
}
