package io.github.soclear.oneuix.hook

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.common.SearchBarColors
import io.github.soclear.oneuix.hook.util.xlog
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Fill colour, transparency and outline of One UI Home's Google search bar.
 *
 * The bar's look is painted by `QSBHostViewContainer`, which stacks three children: a dim layer
 * (`QSBDimBackground`), a blur layer (`QSBBlurBackground`, a captured or real-time blur of the
 * wallpaper) and the Google widget itself. Both layers are clipped to the pill by the container.
 * The container repaints them itself (layout, mode or wallpaper change) through `updateBlur`, which
 * always ends with `updateBorder(radius)`: that call sets the blur layer's foreground to the outline.
 *
 * The colour is applied at the end of the container's own pipeline instead of competing with it:
 * - after `updateBorder`, the blur layer's foreground becomes the coloured pill (with an outline
 *   when the bar is fully transparent), so the colour sits over the blur and under the widget;
 * - after `QSBDimBackground.updateColor`, the dim layer is made transparent so it cannot muddy the
 *   colour;
 * - after `onLayoutAppWidget` (the widget was laid out), the microphone and Lens icons turn dark on a
 *   light bar.
 * No listener runs per frame and no view tree is searched outside the bar.
 *
 * The same hooks are installed on the launcher's classes and on HomeUp's own copies of them, which
 * its DIY Home screen uses (see docs/homeup-bridge.md); [hook] is called once per class loader.
 */
@SuppressLint("DiscouragedApi")
internal class HomeSearchBarStyle(colorLevel: Float, transparency: Float) {
    // Validated once: out-of-range or non-numeric values from an edited backup cannot reach a view.
    private val colors = SearchBarColors(colorLevel, transparency)
    private val darkIcons = PorterDuffColorFilter(0xFF202124.toInt(), PorterDuff.Mode.SRC_IN)

    context(xposedModule: XposedModule)
    fun hook(loader: ClassLoader) {
        val container = loader.loadClass("com.honeyspace.ui.common.widget.QSBHostViewContainer")
        val blurLayer = loader.loadClass("com.honeyspace.ui.common.qsb.QSBBlurBackground")
        val dimLayer = loader.loadClass("com.honeyspace.ui.common.qsb.QSBDimBackground")

        hookEach(container, "updateBorder", Float::class.javaPrimitiveType!!) { view, args ->
            val blur = (view as? ViewGroup)?.children()?.firstOrNull(blurLayer::isInstance) ?: return@hookEach
            paint(blur, args[0] as? Float ?: (blur.height / 2f))
        }
        hookEach(dimLayer, "updateColor", Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!, Int::class.javaObjectType) { view, _ ->
            view.setBackgroundColor(Color.TRANSPARENT)
        }
        if (colors.light) {
            hookEach(container, "onLayoutAppWidget") { view, _ ->
                val group = view as? ViewGroup ?: return@hookEach
                val widget = group.children().firstOrNull { !blurLayer.isInstance(it) && !dimLayer.isInstance(it) }
                widget?.let { tintIcons(group, it) }
            }
        }
    }

    /** Runs [after] once the original method has returned; a missing method is logged and skipped. */
    context(xposedModule: XposedModule)
    private fun hookEach(clazz: Class<*>, name: String, vararg types: Class<*>, after: (View, List<Any?>) -> Unit) {
        try {
            xposedModule.hook(clazz.getDeclaredMethod(name, *types)).intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? View)?.let { view ->
                    try {
                        after(view, chain.args)
                    } catch (t: Throwable) {
                        xlog(t)
                    }
                }
                result
            }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    private fun paint(blur: View, radius: Float) {
        // Replaces the outline the launcher has just set; its alpha animations still apply to it.
        val bar = colors
        blur.foreground = GradientDrawable().apply {
            cornerRadius = radius
            setColor(bar.fill)
            if (bar.fullyTransparent) setStroke(outlineWidth(blur), outlineColor())
        }
    }

    /** Image views in the right half of the Google widget (microphone, Lens) turn dark. */
    private fun tintIcons(bar: View, widget: View) {
        val barLocation = IntArray(2)
        bar.getLocationInWindow(barLocation)
        val location = IntArray(2)
        fun walk(view: View, depth: Int) {
            if (view is ImageView) {
                view.getLocationInWindow(location)
                val centerX = location[0] - barLocation[0] + view.width / 2
                if (centerX > bar.width / 2 && view.colorFilter !== darkIcons) view.colorFilter = darkIcons
            } else if (view is ViewGroup && depth < 6) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
            }
        }
        walk(widget, 0)
    }

    private fun ViewGroup.children(): Sequence<View> =
        (0 until childCount).asSequence().map(::getChildAt)

    private fun outlineWidth(view: View) =
        max(1, dimension(view, "homescreen_search_bar_outline_width")?.roundToInt()
            ?: view.resources.displayMetrics.density.roundToInt())

    /** A transparent bar keeps a thin outline, light on dark fills and dark on light ones. */
    private fun outlineColor() =
        if (colors.gray < 128) Color.argb(120, 255, 255, 255) else Color.argb(120, 0, 0, 0)

    // Looked up in the view's own package: the launcher's, or HomeUp's for DIY Home.
    private fun dimension(view: View, name: String): Float? {
        val id = view.resources.getIdentifier(name, "dimen", view.context.packageName)
        return if (id == 0) null else runCatching { view.resources.getDimension(id) }.getOrNull()
    }
}
