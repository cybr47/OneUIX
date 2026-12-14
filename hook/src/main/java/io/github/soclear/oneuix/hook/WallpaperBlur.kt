package io.github.soclear.oneuix.hook

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Blurred wallpaper behind the home search bars, computed the same way for every bar.
 *
 * One UI Home blurs its two bars differently (the Google bar with a pre-blurred captured image, the
 * Finder bar with a real-time blur preset), so the same nominal strength looks different on each.
 * Here both bars get their pixels from one place: the home wallpaper, laid out as the system shows
 * it (scaled to fill the display, centred), downscaled by [SCALE], and blurred with a three-pass box
 * blur that approximates a Gaussian. The radius follows Android's convention
 * (sigma = 0.57735 * radius + 0.5), in screen pixels, so a radius means the same on both bars.
 *
 * Unavailable for live wallpapers and if the launcher may not read the wallpaper; callers then keep
 * the launcher's own blur.
 */
internal object WallpaperBlur {
    private const val SCALE = 0.25f
    private const val SETTLE_MS = 120L

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "OneUIX-SearchBarBlur").apply { isDaemon = true } }

    /** The wallpaper as displayed, at [SCALE]. Written on the worker, read on the main thread. */
    @Volatile private var source: Bitmap? = null
    @Volatile private var generation = 0
    @Volatile private var loading = false
    @Volatile private var unavailable = false
    private var registered = false

    class Result(val bitmap: Bitmap, val averageRgb: Int, val key: Key)
    data class Key(val rect: Rect, val radiusPx: Int, val generation: Int)

    private val results = java.util.WeakHashMap<View, Result>()
    private val pending = java.util.WeakHashMap<View, Key>()
    private val requestedAt = java.util.WeakHashMap<View, Long>()
    private val settles = java.util.WeakHashMap<View, Settle>()
    private val averages = java.util.WeakHashMap<View, Average>()

    /** Redraws a bar once it has stopped moving; one per bar, re-armed by each request. */
    private class Settle(bar: View) : Runnable {
        private val bar = java.lang.ref.WeakReference(bar)
        override fun run() { bar.get()?.invalidate() }
    }

    private class Average(val rect: Rect, val generation: Int, val rgb: Int?)

    /** False once it is known that no wallpaper bitmap can be read (live wallpaper, no access). */
    val available: Boolean get() = !unavailable

    /**
     * The blurred wallpaper behind [bar] (main thread). Returns the latest finished result, which may
     * be for a slightly different position while a new one is computed; [onUpdate] runs when a
     * newer one is ready. While the bar moves, it is redrawn once [SETTLE_MS] after the last request,
     * which computes the result for where it stopped.
     */
    fun blurred(bar: View, radiusPx: Float, onUpdate: () -> Unit): Result? {
        ensureRegistered(bar.context)
        val src = source
        if (src == null) {
            load(bar.context, onUpdate)
            return results[bar]
        }
        val key = Key(screenRect(bar) ?: return results[bar], radiusPx.roundToInt(), generation)
        val current = results[bar]
        if (current?.key == key || pending[bar] == key) return current
        // Let moving bars (page transitions) settle before computing again.
        val now = SystemClock.uptimeMillis()
        val last = requestedAt[bar] ?: 0L
        requestedAt[bar] = now
        if (current != null && now - last < SETTLE_MS) {
            // One pending redraw per bar, moved to SETTLE_MS after this request (a moving bar asks
            // every frame; a redraw queued per frame kept the window drawing after it stopped).
            val settle = settles.getOrPut(bar) { Settle(bar) }
            main.removeCallbacks(settle)
            main.postDelayed(settle, SETTLE_MS)
            return current
        }
        pending[bar] = key
        worker.execute {
            val result = runCatching { compute(src, key) }.getOrNull()
            main.post {
                if (pending[bar] == key) pending.remove(bar)
                if (result != null && key.generation == generation) {
                    results[bar] = result
                    onUpdate()
                }
            }
        }
        return current
    }

    /** Average colour (0xRRGGBB) of the unblurred wallpaper behind [bar], or null. */
    fun averageBehind(bar: View): Int? {
        val src = source ?: return null
        val r = screenRect(bar) ?: return null
        // The same place on the same wallpaper has the same average: kept until either changes.
        val gen = generation
        averages[bar]?.let { if (it.generation == gen && it.rect == r) return it.rgb }
        val rgb = scaled(r, src)?.let { average(src, it) }
        averages[bar] = Average(r, gen, rgb)
        return rgb
    }

    private fun screenRect(bar: View): Rect? {
        if (bar.width <= 0 || bar.height <= 0) return null
        val loc = IntArray(2).also { bar.getLocationOnScreen(it) }
        return Rect(loc[0], loc[1], loc[0] + bar.width, loc[1] + bar.height)
    }

    private fun scaled(r: Rect, src: Bitmap): Rect? {
        val out = Rect(
            floor(r.left * SCALE).toInt(), floor(r.top * SCALE).toInt(),
            ceil(r.right * SCALE).toInt(), ceil(r.bottom * SCALE).toInt(),
        )
        return if (out.intersect(0, 0, src.width, src.height) && !out.isEmpty) out else null
    }

    // ---- wallpaper ------------------------------------------------------------------------

    private fun ensureRegistered(context: Context) {
        if (registered) return
        registered = true
        val app = context.applicationContext ?: context
        runCatching {
            @Suppress("DEPRECATION")
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) = invalidate()
            }, IntentFilter(Intent.ACTION_WALLPAPER_CHANGED), null, main, Context.RECEIVER_EXPORTED)
        }
        runCatching {
            WallpaperManager.getInstance(app).addOnColorsChangedListener({ _, which ->
                if (which and WallpaperManager.FLAG_SYSTEM != 0) invalidate()
            }, main)
        }
        // Rotation or a fold changes how the wallpaper is laid out.
        app.registerComponentCallbacks(object : android.content.ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = invalidate()
            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    private fun invalidate() {
        generation++
        source = null
        unavailable = false
        results.clear()
        pending.clear()
        averages.clear()
    }

    private fun load(context: Context, onUpdate: () -> Unit) {
        if (loading || unavailable) return
        loading = true
        val app = context.applicationContext ?: context
        val gen = generation
        worker.execute {
            val bmp = runCatching { render(app) }.getOrNull()
            main.post {
                loading = false
                if (gen != generation) return@post
                if (bmp == null) unavailable = true else { source = bmp; onUpdate() }
            }
        }
    }

    /** The home wallpaper as the system draws it on this display (centre crop), at [SCALE]. */
    private fun render(context: Context): Bitmap? {
        val wm = WallpaperManager.getInstance(context)
        if (wm.wallpaperInfo != null) return null // live wallpaper: no still image to blur
        val drawable = wm.getDrawable(WallpaperManager.FLAG_SYSTEM) ?: return null
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val w = max(1, (bounds.width() * SCALE).roundToInt())
        val h = max(1, (bounds.height() * SCALE).roundToInt())
        val iw = drawable.intrinsicWidth.takeIf { it > 0 } ?: w
        val ih = drawable.intrinsicHeight.takeIf { it > 0 } ?: h
        val s = max(w.toFloat() / iw, h.toFloat() / ih)
        val dw = (iw * s).roundToInt()
        val dh = (ih * s).roundToInt()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        drawable.setBounds((w - dw) / 2, (h - dh) / 2, (w - dw) / 2 + dw, (h - dh) / 2 + dh)
        drawable.draw(canvas)
        return out
    }

    // ---- blur -----------------------------------------------------------------------------

    private fun compute(src: Bitmap, key: Key): Result? {
        val target = scaled(key.rect, src) ?: return null
        val sigma = (0.57735f * key.radiusPx + 0.5f) * SCALE
        // Blur a margin around the bar too, so its edges see the wallpaper next to it.
        val margin = ceil(3f * sigma).toInt()
        val region = Rect(target).apply { inset(-margin, -margin) }
        region.intersect(0, 0, src.width, src.height)
        val w = region.width()
        val h = region.height()
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, region.left, region.top, w, h)
        if (key.radiusPx > 0) boxBlur3(px, w, h, sigma)
        val ox = target.left - region.left
        val oy = target.top - region.top
        val tw = target.width()
        val th = target.height()
        val cropped = IntArray(tw * th)
        for (y in 0 until th) System.arraycopy(px, (oy + y) * w + ox, cropped, y * tw, tw)
        val bmp = Bitmap.createBitmap(cropped, tw, th, Bitmap.Config.ARGB_8888)
        return Result(bmp, averageOf(cropped), key)
    }

    private fun average(src: Bitmap, r: Rect): Int {
        val px = IntArray(r.width() * r.height())
        src.getPixels(px, 0, r.width(), r.left, r.top, r.width(), r.height())
        return averageOf(px)
    }

    private fun averageOf(px: IntArray): Int {
        if (px.isEmpty()) return 0x808080
        var r = 0L; var g = 0L; var b = 0L
        for (c in px) { r += c shr 16 and 0xFF; g += c shr 8 and 0xFF; b += c and 0xFF }
        val n = px.size
        return ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
    }

    /** Box sizes whose three passes approximate a Gaussian of [sigma] (W. Jarosz / I. Kutskir). */
    private fun boxes(sigma: Float): IntArray {
        val n = 3
        val wIdeal = sqrt(12f * sigma * sigma / n + 1f)
        var wl = floor(wIdeal).toInt()
        if (wl % 2 == 0) wl--
        val wu = wl + 2
        val mIdeal = (12f * sigma * sigma - n * wl * wl - 4f * n * wl - 3f * n) / (-4f * wl - 4f)
        val m = mIdeal.roundToInt()
        return IntArray(n) { if (it < m) wl else wu }
    }

    private fun boxBlur3(px: IntArray, w: Int, h: Int, sigma: Float) {
        if (sigma < 0.3f) return
        val tmp = IntArray(px.size)
        for (size in boxes(sigma)) {
            val r = (size - 1) / 2
            if (r <= 0) continue
            boxH(px, tmp, w, h, r)
            boxV(tmp, px, w, h, r)
        }
    }

    /** Horizontal box blur with edge clamping. */
    private fun boxH(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (y in 0 until h) {
            val row = y * w
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val c = src[row + min(w - 1, max(0, i))]
                sr += c shr 16 and 0xFF; sg += c shr 8 and 0xFF; sb += c and 0xFF
            }
            for (x in 0 until w) {
                dst[row + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val add = src[row + min(w - 1, x + r + 1)]
                val sub = src[row + max(0, x - r)]
                sr += (add shr 16 and 0xFF) - (sub shr 16 and 0xFF)
                sg += (add shr 8 and 0xFF) - (sub shr 8 and 0xFF)
                sb += (add and 0xFF) - (sub and 0xFF)
            }
        }
    }

    /** Vertical box blur with edge clamping. */
    private fun boxV(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = 2 * r + 1
        for (x in 0 until w) {
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val c = src[min(h - 1, max(0, i)) * w + x]
                sr += c shr 16 and 0xFF; sg += c shr 8 and 0xFF; sb += c and 0xFF
            }
            for (y in 0 until h) {
                dst[y * w + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val add = src[min(h - 1, y + r + 1) * w + x]
                val sub = src[max(0, y - r) * w + x]
                sr += (add shr 16 and 0xFF) - (sub shr 16 and 0xFF)
                sg += (add shr 8 and 0xFF) - (sub shr 8 and 0xFF)
                sb += (add and 0xFF) - (sub and 0xFF)
            }
        }
    }
}
