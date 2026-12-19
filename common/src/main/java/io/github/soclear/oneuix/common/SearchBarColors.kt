package io.github.soclear.oneuix.common

import kotlin.math.roundToInt

/**
 * The Home search bar fill chosen in settings, validated.
 *
 * [colorLevel] runs from black (0) to white (1) and [transparency] from opaque (0) to clear (1).
 * Values outside that range are clamped, and a value that is not a number (for example from an
 * edited backup) falls back to the default, so no invalid colour ever reaches a view.
 */
class SearchBarColors(colorLevel: Float, transparency: Float) {
    val level: Float = sanitize(colorLevel)
    val transparency: Float = sanitize(transparency)

    /** Gray channel value, 0..255. */
    val gray: Int = (level * 255f).roundToInt()

    /** Alpha channel value, 0..255. */
    val alpha: Int = ((1f - this.transparency) * 255f).roundToInt()

    /** ARGB colour of the fill. */
    val fill: Int = (alpha shl 24) or (gray shl 16) or (gray shl 8) or gray

    /** A bar this clear keeps only a thin outline so it can still be seen. */
    val fullyTransparent: Boolean = this.transparency >= 0.99f

    /** A light, mostly opaque bar needs dark icons. */
    val light: Boolean = gray >= 128 && alpha >= 128

    private companion object {
        fun sanitize(value: Float): Float = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)
    }
}
