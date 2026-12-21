package io.github.soclear.oneuix.hook.util

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Gaussian-like blur of a small bitmap: downscaled by [SCALE], three box-blur passes per axis (which
 * approximate a Gaussian), scaled back to the original size. The radius uses Android's convention
 * (sigma = 0.57735 * radius + 0.5, as RenderEffect and BlurMaskFilter use it), in source pixels.
 *
 * Meant for search-bar-sized images, once per image the launcher sets; never per frame.
 */
internal object BitmapBlur {
    private const val SCALE = 4

    /** A blurred copy of [source], or null if it cannot be read (the caller keeps the original). */
    fun blur(source: Bitmap, radiusPx: Float): Bitmap? {
        if (radiusPx <= 0f || source.width <= 0 || source.height <= 0) return null
        return runCatching {
            // A hardware bitmap cannot be read or drawn into software: copy it first.
            val readable = if (source.config == Bitmap.Config.ARGB_8888) source else source.copy(Bitmap.Config.ARGB_8888, false)
            val w = max(1, source.width / SCALE)
            val h = max(1, source.height / SCALE)
            val small = readable.scale(w, h)
            if (readable !== source && readable !== small) readable.recycle()
            val pixels = IntArray(w * h)
            small.getPixels(pixels, 0, w, 0, 0, w, h)
            if (small !== source) small.recycle()
            val sigma = (0.57735f * radiusPx + 0.5f) / SCALE
            for (box in boxes(sigma)) {
                blurPass(pixels, w, h, box, horizontal = true)
                blurPass(pixels, w, h, box, horizontal = false)
            }
            val out = createBitmap(w, h)
            out.setPixels(pixels, 0, w, 0, 0, w, h)
            out.scale(source.width, source.height).also { if (it !== out) out.recycle() }
        }.getOrNull()
    }

    /** Radii of three box blurs whose sum approximates a Gaussian of [sigma]. */
    private fun boxes(sigma: Float): IntArray {
        val ideal = sqrt(12f * sigma * sigma / 3 + 1)
        var lower = ideal.toInt()
        if (lower % 2 == 0) lower--
        val upper = lower + 2
        val m = ((12 * sigma * sigma - 3 * lower * lower - 12 * lower - 9) / (-4 * lower - 4)).roundToInt()
        return IntArray(3) { i -> ((if (i < m) lower else upper) - 1) / 2 }.map { max(0, it) }.toIntArray()
    }

    /** One box blur of radius [r] along one axis, edges clamped. */
    private fun blurPass(px: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        if (r <= 0) return
        val lines = if (horizontal) h else w
        val length = if (horizontal) w else h
        val line = IntArray(length)
        val window = 2 * r + 1
        for (l in 0 until lines) {
            for (i in 0 until length) line[i] = px[if (horizontal) l * w + i else i * w + l]
            var a = 0; var red = 0; var g = 0; var b = 0
            for (k in -r..r) {
                val c = line[k.coerceIn(0, length - 1)]
                a += c ushr 24; red += c shr 16 and 0xFF; g += c shr 8 and 0xFF; b += c and 0xFF
            }
            for (i in 0 until length) {
                px[if (horizontal) l * w + i else i * w + l] =
                    (a / window shl 24) or (red / window shl 16) or (g / window shl 8) or (b / window)
                val out = line[(i - r).coerceIn(0, length - 1)]
                val inn = line[(i + r + 1).coerceIn(0, length - 1)]
                a += (inn ushr 24) - (out ushr 24)
                red += (inn shr 16 and 0xFF) - (out shr 16 and 0xFF)
                g += (inn shr 8 and 0xFF) - (out shr 8 and 0xFF)
                b += (inn and 0xFF) - (out and 0xFF)
            }
        }
    }
}
