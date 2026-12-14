package io.github.soclear.oneuix.common

import kotlinx.serialization.Serializable
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Home screen search bar look: one tab per bar (Google widget, Samsung Finder) with its own colour
 * and alpha, and one blur setting shared by both.
 *
 * Blur is defined once for both bars: [blurRadiusDp] is the Gaussian blur radius in dp, with
 * Android's radius-to-sigma convention (sigma = 0.57735 * radius + 0.5, as RenderEffect and
 * BlurMaskFilter use it). Both bars are blurred by the same code from the same wallpaper pixels, so
 * a radius looks equally strong on either bar.
 *
 * [googleRim] / [finderRim]: the thin native outline One UI Home draws around the Finder bar. Finder
 * shows it by default (the launcher's own look), Google does not (the launcher's own look too).
 * [googleContentScale]: 1.0..1.5, the Google bar's height and content size (Finder is unaffected).
 * [belowHotseat]: the two bars sit under the Favourite apps row instead of above it; read once when
 * One UI Home starts.
 */
@Serializable
data class SearchBarConfig(
    val google: SearchBarColor = SearchBarColor(),
    val finder: SearchBarColor = SearchBarColor(),
    val blurEnabled: Boolean = true,
    val blurRadiusDp: Float = DEFAULT_BLUR_DP,
    val googleRim: Boolean = false,
    val finderRim: Boolean = true,
    val googleContentScale: Float = 1f,
    val belowHotseat: Boolean = false,
) {
    /** Values a damaged or hand-edited preference could carry, brought into range. */
    fun sanitized() = copy(
        google = google.sanitized(),
        finder = finder.sanitized(),
        blurRadiusDp = if (blurRadiusDp.isFinite()) blurRadiusDp.coerceIn(0f, MAX_BLUR_DP) else DEFAULT_BLUR_DP,
        googleContentScale = if (googleContentScale.isFinite()) {
            // Whole percent steps, as the slider offers them.
            (googleContentScale.coerceIn(1f, MAX_CONTENT_SCALE) * 100f).roundToInt() / 100f
        } else 1f,
    )

    companion object {
        const val DEFAULT_BLUR_DP = 20f
        const val MAX_BLUR_DP = 60f
        const val MAX_CONTENT_SCALE = 1.5f

        /**
         * The previous single-bar option: a grey level and a background transparency, applied to
         * both bars, over the launcher's own blur.
         */
        fun fromLegacy(colorLevel: Float, transparency: Float): SearchBarConfig {
            val gray = (colorLevel.coerceIn(0f, 1f) * 255f).roundToInt()
            val color = SearchBarColor(
                rgb = (gray shl 16) or (gray shl 8) or gray,
                alpha = 1f - transparency.coerceIn(0f, 1f),
            )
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
