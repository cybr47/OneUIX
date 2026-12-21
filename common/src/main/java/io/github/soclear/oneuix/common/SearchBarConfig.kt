package io.github.soclear.oneuix.common

import kotlinx.serialization.Serializable
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Home screen search bar look: one tab per bar (Google widget, Samsung Finder) with its own colour
 * and alpha, and one blur setting shared by both.
 *
 * Blur works on One UI Home's own blur of each bar:
 * - [blurEnabled] off removes it, so only the colour is drawn.
 * - [blurRadiusDp] 0 keeps One UI's own strength. Above 0, the real-time blur gets that radius, and a
 *   captured blur image is blurred further by it (a captured image cannot be made less blurred).
 *
 * [googleRim] / [finderRim]: the thin native outline One UI Home draws around the Finder bar. Finder
 * shows it by default (the launcher's own look), Google does not (the launcher's own look too).
 * [belowHotseat]: the two bars sit under the Favourite apps row instead of above it; read once when
 * One UI Home starts.
 */
@Serializable
data class SearchBarConfig(
    val google: SearchBarColor = SearchBarColor(),
    val finder: SearchBarColor = SearchBarColor(),
    val blurEnabled: Boolean = true,
    val blurRadiusDp: Float = 0f,
    val googleRim: Boolean = false,
    val finderRim: Boolean = true,
    val belowHotseat: Boolean = false,
) {
    /** Values a damaged or hand-edited preference could carry, brought into range. */
    fun sanitized() = copy(
        google = google.sanitized(),
        finder = finder.sanitized(),
        // Whole dp steps, as the slider offers them.
        blurRadiusDp = if (blurRadiusDp.isFinite()) blurRadiusDp.coerceIn(0f, MAX_BLUR_DP).roundToInt().toFloat() else 0f,
    )

    companion object {
        const val MAX_BLUR_DP = 60f

        /**
         * The previous single-bar option: a grey level and a background transparency, applied to
         * both bars, over the launcher's own blur.
         */
        fun fromLegacy(colorLevel: Float, transparency: Float): SearchBarConfig {
            val level = if (colorLevel.isFinite()) colorLevel.coerceIn(0f, 1f) else 0f
            val clear = if (transparency.isFinite()) transparency.coerceIn(0f, 1f) else 0f
            val gray = (level * 255f).roundToInt()
            val color = SearchBarColor(rgb = (gray shl 16) or (gray shl 8) or gray, alpha = 1f - clear)
            return SearchBarConfig(google = color, finder = color)
        }
    }
}

/** A bar's fill: [rgb] (0xRRGGBB) drawn at [alpha] over the blurred wallpaper (or over nothing). */
@Serializable
data class SearchBarColor(
    val rgb: Int = 0xFFFFFF,
    val alpha: Float = 0.6f,
) {
    fun sanitized() = copy(
        rgb = rgb and 0xFFFFFF,
        alpha = if (alpha.isFinite()) alpha.coerceIn(0f, 1f) else 0.6f,
    )

    /** 0xAARRGGBB. */
    val argb: Int get() = ((alpha.coerceIn(0f, 1f) * 255f).roundToInt() shl 24) or (rgb and 0xFFFFFF)

    val hex: String get() = "#%06X".format(rgb and 0xFFFFFF)

    companion object {
        /** `#RGB`, `#RRGGBB` (the `#` is optional). Null for anything else. */
        fun parseHex(text: String): Int? {
            val t = text.trim().removePrefix("#")
            if (t.isEmpty() || t.any { it !in '0'..'9' && it.lowercaseChar() !in 'a'..'f' }) return null
            return when (t.length) {
                3 -> t.map { "$it$it" }.joinToString("").toInt(16)
                6 -> t.toInt(16)
                else -> null
            }
        }

        /** WCAG relative luminance of an 0xRRGGBB colour, 0..1. */
        fun luminance(rgb: Int): Double {
            fun channel(c: Int): Double {
                val s = c / 255.0
                return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * channel(rgb shr 16 and 0xFF) + 0.7152 * channel(rgb shr 8 and 0xFF) + 0.0722 * channel(rgb and 0xFF)
        }

        /** True when black has at least the contrast of white against [rgb] (WCAG crossover ~0.179). */
        fun prefersDarkForeground(rgb: Int): Boolean {
            val l = luminance(rgb)
            return (l + 0.05) / 0.05 >= 1.05 / (l + 0.05)
        }

        /** [top] at [alpha] composited over the opaque [bottom], both 0xRRGGBB. */
        fun over(top: Int, alpha: Float, bottom: Int): Int {
            val a = alpha.coerceIn(0f, 1f)
            fun mix(shift: Int) = ((top shr shift and 0xFF) * a + (bottom shr shift and 0xFF) * (1 - a)).roundToInt()
            return (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
        }
    }
}
