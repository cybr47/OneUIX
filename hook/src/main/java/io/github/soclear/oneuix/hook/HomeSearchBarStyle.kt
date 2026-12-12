package io.github.soclear.oneuix.hook

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import io.github.soclear.oneuix.common.SearchBarColor
import io.github.soclear.oneuix.common.SearchBarConfig
import io.github.soclear.oneuix.hook.launcher.SearchBarLayout
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Colour, alpha and blur of One UI Home's two home-screen search bars:
 * - Google: `WidgetSearchBar` (`google_qsb`), the pill around the Google search widget. Its blur
 *   and dim layers (QSBBlurBackground / QSBDimBackground) sit inside the widget host container.
 * - Finder: `HomeSearchBar` (`finder_qsb`), Samsung's own bar, whose blur and dim layers are its
 *   direct children; the launcher may also set a real-time blur on the bar itself.
 *
 * The look, bottom to top: blurred wallpaper (shared radius, see [WallpaperBlur]), then the tab's
 * colour at the tab's alpha. Alpha only weights the colour against what is under it, so 0 shows the
 * pure blur (or the bare wallpaper with blur off) and 1 a solid colour, and blur never changes the
 * colour. Both are drawn as the bar's background; the launcher's blur and dim layers are hidden.
 * When the wallpaper cannot be read (live wallpaper), blur falls back to the launcher's own blur
 * layer with the colour drawn over it, as before.
 *
 * The bars are found when they attach and re-checked before each draw, because the launcher
 * re-applies its look; values are only written when they differ. The view's alpha is never changed.
 */
internal class HomeSearchBarStyle(config: SearchBarConfig) {
    private val config = config.sanitized()

    enum class Kind { GOOGLE, FINDER }

    // Identity only: a value referring to the view or drawable would keep it alive forever.
    private val tracked = WeakHashMap<View, Kind>()
    private val backgrounds = WeakHashMap<View, BarBackground>()
    private val overlays = WeakHashMap<View, GradientDrawable>()
    private val hiddenByUs = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    // Main thread only (pre-draw).
    private val dimenIds = HashMap<String, Int>()
    private val barLocation = IntArray(2)
    private val location = IntArray(2)

    private val darkIcons = PorterDuffColorFilter(Color.BLACK, PorterDuff.Mode.SRC_IN)
    private val lightIcons = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)

    // Samsung's real-time blur accessors on View (hidden API); absent on other firmware.
    private val getBlur: Method? by lazy { semMethod("semGetBlurInfo", 0) }
    private val setBlur: Method? by lazy { semMethod("semSetBlurInfo", 1) }

    /** Redraws the bars, which restyles them (the native rim colour changed). */
    fun refresh() {
        for (bar in tracked.keys.toList()) bar.postInvalidate()
    }

    fun track(bar: View, kind: Kind) {
        if (tracked.put(bar, kind) == null) Bar(bar)
    }

    /**
     * Finds bars in a window's view tree. Run when the launcher resumes, it does not depend on any
     * method of the bar being reached by a hook.
     */
    fun discover(root: View) {
        fun walk(view: View) {
            val name = view.javaClass.name
            when {
                name.endsWith(".WidgetSearchBar") -> track(view, Kind.GOOGLE)
                name.endsWith(".HomeSearchBar") -> track(view, Kind.FINDER)
                name.endsWith(".QSBHostViewContainer") -> trackStandalone(view)
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
        }
        walk(root)
    }

    /** True when a Google and a Finder bar of [root]'s window are tracked and attached. */
    fun hasBothBars(root: View): Boolean {
        var google = false
        var finder = false
        for ((bar, kind) in tracked) {
            if (!bar.isAttachedToWindow || bar.rootView !== root) continue
            if (kind == Kind.GOOGLE) google = true else finder = true
            if (google && finder) return true
        }
        return false
    }

    /** The Google widget container, when it is not inside a WidgetSearchBar that is styled already. */
    fun trackStandalone(container: View) {
        var parent = container.parent
        while (parent is View) {
            if (parent.javaClass.name.endsWith("WidgetSearchBar")) return
            parent = parent.parent
        }
        track(container, Kind.GOOGLE)
    }

    private inner class Bar(view: View) : ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        private val view = WeakReference(view)
        private var observer: ViewTreeObserver? = null

        init {
            view.addOnAttachStateChangeListener(this)
            if (view.isAttachedToWindow) onViewAttachedToWindow(view)
        }

        override fun onViewAttachedToWindow(v: View) {
            if (observer == null) observer = v.viewTreeObserver.also { it.addOnPreDrawListener(this) }
        }

        override fun onViewDetachedFromWindow(v: View) {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            observer = null
        }

        override fun onPreDraw(): Boolean {
            val bar = view.get() ?: return true
            // Pre-draw runs for every frame of the window. A bar that is not shown is not drawn:
            // it is styled on the first frame that shows it again, before that frame is drawn.
            if (!bar.isShown) return true
            val kind = tracked[bar] ?: return true
            if (bar.width > 0 && bar.height > 0) runCatching { restyle(bar, kind) }
            return true
        }
    }

    private fun restyle(bar: View, kind: Kind) {
        val color = if (kind == Kind.GOOGLE) config.google else config.finder
        val layers = layers(bar)
        val blurLayer = layers.firstOrNull { it.javaClass.name.endsWith("QSBBlurBackground") } as? ImageView
        val radiusPx = config.blurRadiusDp * bar.resources.displayMetrics.density
        val wantBlur = config.blurEnabled && radiusPx >= 0.5f

        // Our blur when the wallpaper can be read; until the first result is ready (a few ms), and
        // for live wallpapers, the launcher's own blur stays.
        val ownBlur = if (wantBlur && WallpaperBlur.available) {
            WallpaperBlur.blurred(bar, radiusPx) { bar.invalidate() }
        } else null
        val nativeBlur = wantBlur && ownBlur == null

        // 1. Background: [blur] + colour at alpha, clipped to the pill.
        val bg = backgrounds[bar] ?: BarBackground(barRadius(bar, kind)).also { backgrounds[bar] = it }
        bg.update(if (nativeBlur) null else ownBlur?.bitmap, if (nativeBlur) Color.TRANSPARENT else color.argb)
        // Rim. Google with its rim on: One UI's own Finder rim (width and colour). Otherwise, a
        // see-through bar with nothing behind it but the wallpaper keeps a thin outline, unless the
        // Finder rim is off (One UI's rim is then not drawn either, see SearchBarLayout).
        val nativeRim = SearchBarLayout.nativeRimColor
        when {
            kind == Kind.GOOGLE && config.googleRim ->
                bg.outline(outlineWidth(bar), nativeRim ?: outlineColor(color.rgb))
            kind == Kind.FINDER && !config.finderRim -> bg.outline(0, 0)
            else -> bg.outline(
                if (!wantBlur && color.alpha < 0.05f) outlineWidth(bar) else 0,
                outlineColor(color.rgb),
            )
        }
        if (bar.background !== bg) bar.background = bg

        // 2. The launcher's layers: hidden, except its blur layer in the fallback, which then gets
        // the colour as a foreground (drawn over the blur, under the bar's content).
        for (layer in layers) {
            val keep = nativeBlur && layer === blurLayer &&
                (blurLayer.drawable != null || hasRealtimeBlur(blurLayer))
            if (keep) {
                if (layer in hiddenByUs && layer.visibility != View.VISIBLE) layer.visibility = View.VISIBLE
                hiddenByUs.remove(layer)
            } else if (layer.visibility != View.GONE) {
                layer.visibility = View.GONE
                hiddenByUs.add(layer)
            }
        }
        if (blurLayer != null) {
            val overlay = overlays[blurLayer]
            if (nativeBlur) {
                val o = overlay ?: GradientDrawable().also { overlays[blurLayer] = it }
                val r = if (kind == Kind.GOOGLE) minOf(blurLayer.width, blurLayer.height) / 2f else radius(blurLayer)
                if (o.cornerRadius != r) o.cornerRadius = r
                if (o.color?.defaultColor != color.argb) o.setColor(color.argb)
                if (blurLayer.foreground !== o) blurLayer.foreground = o
            } else if (overlay != null && blurLayer.foreground === overlay) {
                blurLayer.foreground = null
            }
        }

        // 3. A real-time blur set on the bar itself would cover our background: removed. With blur
        // off nothing may blur, with blur on ours (or the blur layer's) is the one shown.
        val get = getBlur
        val set = setBlur
        if (get != null && set != null && get.invoke(bar) != null) set.invoke(bar, null as Any?)

        // 4. Google: microphone and Lens follow the luminance of what is behind them; the Google
        // logo keeps its colours.
        if (kind == Kind.GOOGLE) tintIcons(bar, iconsDark(bar, color, ownBlur, wantBlur))
    }

    /** True for black icons, false for white, null to keep the widget's own colours. */
    private fun iconsDark(bar: View, color: SearchBarColor, blur: WallpaperBlur.Result?, wantBlur: Boolean): Boolean? {
        val behind = when {
            blur != null -> blur.averageRgb
            !wantBlur -> WallpaperBlur.averageBehind(bar)
            else -> null
        }
        val visible = when {
            behind != null -> SearchBarColor.over(color.rgb, color.alpha, behind)
            color.alpha >= 0.5f -> color.rgb // mostly our colour: a fair estimate without the wallpaper
            else -> return null
        }
        return SearchBarColor.prefersDarkForeground(visible)
    }

    private fun tintIcons(bar: View, dark: Boolean?) {
        val host = findByName(bar, "QSBAppWidgetHostView", 0) ?: return
        val barLocation = barLocation
        bar.getLocationInWindow(barLocation)
        val location = location
        val filter = when (dark) {
            true -> darkIcons
            false -> lightIcons
            null -> null
        }
        fun walk(view: View, depth: Int) {
            if (view is ImageView) {
                view.getLocationInWindow(location)
                val centerX = location[0] - barLocation[0] + view.width / 2
                if (centerX > bar.width / 2) {
                    if (filter != null) {
                        if (view.colorFilter !== filter) view.colorFilter = filter
                    } else if (view.colorFilter === darkIcons || view.colorFilter === lightIcons) {
                        view.clearColorFilter()
                    }
                }
            } else if (view is ViewGroup && depth < 6) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
            }
        }
        walk(host, 0)
    }

    private fun hasRealtimeBlur(view: View): Boolean =
        runCatching { getBlur?.invoke(view) != null }.getOrDefault(false)

    /** The blur and dim layers live a few levels down (Google) or as direct children (Finder). */
    private fun layers(root: View): List<View> {
        val found = mutableListOf<View>()
        fun walk(view: View, depth: Int) {
            if (view !is ViewGroup || depth > 3) return
            for (index in 0 until view.childCount) {
                val child = view.getChildAt(index)
                val name = child.javaClass.name
                if (name.endsWith("QSBBlurBackground") || name.endsWith("QSBDimBackground")) found += child
                else walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return found
    }

    private fun findByName(root: View, suffix: String, depth: Int): View? {
        if (root.javaClass.name.endsWith(suffix)) return root
        if (root !is ViewGroup || depth > 4) return null
        for (index in 0 until root.childCount) {
            findByName(root.getChildAt(index), suffix, depth + 1)?.let { return it }
        }
        return null
    }

    private fun semMethod(name: String, parameters: Int): Method? =
        View::class.java.methods.firstOrNull { it.name == name && it.parameterCount == parameters }

    private fun radius(view: View) = dimension(view, "homescreen_search_bar_bg_radius") ?: (view.height / 2f)

    /**
     * The Google bar is a pill, as One UI draws it (`QSBHostViewContainer.updateBlur`: half the
     * shorter side of the widget's background), at any content size: its radius is taken from the
     * bar's final bounds when drawn. The Finder bar keeps the launcher's corner radius.
     */
    private fun barRadius(view: View, kind: Kind) =
        if (kind == Kind.GOOGLE) Float.POSITIVE_INFINITY else radius(view)

    private fun outlineWidth(view: View) =
        max(1, dimension(view, "homescreen_search_bar_outline_width")?.roundToInt()
            ?: view.resources.displayMetrics.density.roundToInt())

    /** A transparent bar keeps a thin outline, light on dark colours and dark on light ones. */
    private fun outlineColor(rgb: Int) =
        if (SearchBarColor.prefersDarkForeground(rgb)) Color.argb(120, 0, 0, 0) else Color.argb(120, 255, 255, 255)

    private fun dimension(view: View, name: String): Float? {
        // Resource ids do not change while the process runs; looking one up by name is slow and
        // this runs before frames are drawn.
        val id = dimenIds.getOrPut(name) { view.resources.getIdentifier(name, "dimen", view.context.packageName) }
        return if (id == 0) null else runCatching { view.resources.getDimension(id) }.getOrNull()
    }

    /**
     * Pill background: the blurred wallpaper (stretched from its downscaled pixels to the bar) and
     * the colour over it, clipped to the corner radius (at most half the shorter side of the
     * current bounds, so a pill stays a pill when the bar's size changes).
     */
    private class BarBackground(private val cornerRadius: Float) : Drawable() {
        private val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val rect = RectF()
        private val matrix = Matrix()
        private var bitmap: Bitmap? = null
        private var fill = Color.TRANSPARENT
        private var stroke = 0

        fun update(blur: Bitmap?, argb: Int) {
            var changed = false
            if (blur !== bitmap) {
                bitmap = blur
                blurPaint.shader = blur?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
                changed = true
            }
            if (argb != fill) { fill = argb; fillPaint.color = argb; changed = true }
            if (changed) invalidateSelf()
        }

        fun outline(width: Int, color: Int) {
            if (width == stroke && (width == 0 || strokePaint.color == color)) return
            stroke = width
            strokePaint.strokeWidth = width.toFloat()
            strokePaint.color = color
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            rect.set(b)
            val r = radiusFor(b)
            val bmp = bitmap
            if (bmp != null) {
                matrix.setScale(rect.width() / bmp.width, rect.height() / bmp.height)
                matrix.postTranslate(rect.left, rect.top)
                blurPaint.shader?.setLocalMatrix(matrix)
                canvas.drawRoundRect(rect, r, r, blurPaint)
            }
            if (Color.alpha(fill) > 0) canvas.drawRoundRect(rect, r, r, fillPaint)
            if (stroke > 0) {
                val half = stroke / 2f
                rect.inset(half, half)
                canvas.drawRoundRect(rect, r - half, r - half, strokePaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            blurPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            blurPaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT

        override fun getOutline(outline: android.graphics.Outline) {
            outline.setRoundRect(bounds, radiusFor(bounds))
        }

        /** Follows the bounds: a pill radius is half the bar's current shorter side. */
        private fun radiusFor(b: Rect) = cornerRadius.coerceAtMost(minOf(b.width(), b.height()) / 2f)
    }
}
