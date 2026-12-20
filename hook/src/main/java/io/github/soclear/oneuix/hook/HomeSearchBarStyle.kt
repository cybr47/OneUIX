package io.github.soclear.oneuix.hook

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.common.SearchBarColor
import io.github.soclear.oneuix.common.SearchBarConfig
import io.github.soclear.oneuix.hook.util.BitmapBlur
import io.github.soclear.oneuix.hook.util.xlog
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Colour, alpha, rim and blur of One UI Home's two search bars, applied at the end of the launcher's
 * own painting, never per frame.
 *
 * Both bars stack the same layers: a dim layer (`QSBDimBackground`), a blur layer
 * (`QSBBlurBackground`: a captured, pre-blurred image of the wallpaper, or a Samsung real-time blur)
 * clipped to the pill, and the content on top.
 * - Google: `QSBHostViewContainer` repaints its layers in `updateBlur`, which ends with
 *   `updateBorder(radius)` setting the blur layer's foreground to its outline. After it, that
 *   foreground becomes the Google colour (with a rim in One UI's outline colour if chosen).
 * - Finder: `HomeSearchBar.updateBackgroundView` sets up its layers; after it, its blur layer's
 *   foreground becomes the Finder colour. Its rim is One UI's own outline from
 *   `createOutlineDrawable(fill, stroke)`, asked for no stroke when the rim is off.
 * - Dim layer: made transparent after `QSBDimBackground.updateColor`, so it cannot change the colour.
 * - Blur: every captured image goes through `QSBBlurBackground.setImageBitmap`; with blur off it is
 *   dropped, with a radius it is blurred further once ([BitmapBlur]). Real-time blur is set through
 *   `SemBlurInfoWrapper.setSemBlurInfo` (shared SDK class); for the two bars it is cleared with blur
 *   off, or given the radius.
 * - Google microphone and Lens icons turn dark on a light, mostly opaque colour, after the widget is
 *   laid out (`onLayoutAppWidget`).
 *
 * [hook] installs the per-bar hooks on one class loader: the launcher's, and HomeUp's for its
 * DIY Home copies (see docs/homeup-bridge.md). [hookSharedBlur] is installed once, on the launcher's.
 */
@SuppressLint("DiscouragedApi")
internal class HomeSearchBarStyle(config: SearchBarConfig) {
    // Validated once: out-of-range values from an edited backup cannot reach a view.
    private val config = config.sanitized()
    private val darkIcons = PorterDuffColorFilter(0xFF202124.toInt(), PorterDuff.Mode.SRC_IN)

    context(xposedModule: XposedModule)
    fun hook(loader: ClassLoader) {
        val blurLayer = loader.loadClass("$QSB.QSBBlurBackground")
        val dimLayer = loader.loadClass("$QSB.QSBDimBackground")
        val boolean = Boolean::class.javaPrimitiveType!!
        val int = Int::class.javaPrimitiveType!!

        // Dim layer, both bars.
        after(dimLayer, "updateColor", boolean, boolean, Int::class.javaObjectType) { view, _ ->
            view.setBackgroundColor(Color.TRANSPARENT)
        }

        // Captured blur image, both bars.
        try {
            xposedModule.hook(blurLayer.getDeclaredMethod("setImageBitmap", Bitmap::class.java)).intercept { chain ->
                val bitmap = chain.args[0] as? Bitmap
                when {
                    !config.blurEnabled && bitmap != null -> chain.proceed(arrayOf<Any?>(null))
                    config.blurRadiusDp > 0f && bitmap != null -> {
                        val view = chain.thisObject as View
                        val blurred = BitmapBlur.blur(bitmap, config.blurRadiusDp * view.resources.displayMetrics.density)
                        if (blurred != null) chain.proceed(arrayOf<Any?>(blurred)) else chain.proceed()
                    }
                    else -> chain.proceed()
                }
            }
        } catch (t: Throwable) {
            xlog(t)
        }

        // Google.
        val container = loader.loadClass("com.honeyspace.ui.common.widget.QSBHostViewContainer")
        val outlineOf = outlineColorReader(container)
        after(container, "updateBorder", Float::class.javaPrimitiveType!!) { view, args ->
            val blur = (view as? ViewGroup)?.children()?.firstOrNull(blurLayer::isInstance) ?: return@after
            val radius = args[0] as? Float ?: (blur.height / 2f)
            val rim = if (config.googleRim) outlineOf(view) ?: fallbackRim(config.google) else 0
            blur.foreground = pill(blur, radius, config.google.argb, rim)
        }
        if (darkForeground(config.google)) {
            after(container, "onLayoutAppWidget") { view, _ ->
                val group = view as? ViewGroup ?: return@after
                group.children().firstOrNull { !blurLayer.isInstance(it) && !dimLayer.isInstance(it) }
                    ?.let { tintIcons(group, it) }
            }
        }

        // Finder.
        val finder = loader.loadClass("$QSB.HomeSearchBar")
        after(finder, "updateBackgroundView", boolean, boolean) { view, _ ->
            val blur = (view as? ViewGroup)?.let { find(it, blurLayer, 2) } ?: return@after
            val radius = dimension(view, "homescreen_search_bar_bg_radius") ?: (blur.height / 2f)
            blur.foreground = pill(blur, radius, config.finder.argb, 0)
        }
        if (!config.finderRim) {
            try {
                xposedModule.hook(finder.getDeclaredMethod("createOutlineDrawable", int, int)).intercept { chain ->
                    if (chain.args[1] != 0) chain.proceed(arrayOf(chain.args[0], 0)) else chain.proceed()
                }
            } catch (t: Throwable) {
                xlog(t)
            }
        }
    }

    /** Samsung real-time blur of the two bars; the SDK class is shared with HomeUp's copies. */
    context(xposedModule: XposedModule)
    fun hookSharedBlur(loader: ClassLoader) {
        if (config.blurEnabled && config.blurRadiusDp <= 0f) return
        try {
            val wrapper = loader.loadClass("com.honeyspace.sdk.SemBlurInfoWrapper")
            val method = wrapper.declaredMethods.single {
                it.name == "setSemBlurInfo" && it.parameterCount == 10 && it.parameterTypes[0] == View::class.java
            }
            xposedModule.hook(method).intercept { chain ->
                val view = chain.args[0] as? View
                if (view == null || view.javaClass.name !in BLUR_TARGETS) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                if (!config.blurEnabled) {
                    // A progress of 0 makes the wrapper clear the view's blur itself.
                    args[PROGRESS] = 0f
                } else {
                    args[RADIUS] = (config.blurRadiusDp * view.resources.displayMetrics.density).roundToInt()
                }
                chain.proceed(args)
            }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    /** Runs [block] once the original method has returned; a missing method is logged and skipped. */
    context(xposedModule: XposedModule)
    private fun after(clazz: Class<*>, name: String, vararg types: Class<*>, block: (View, List<Any?>) -> Unit) {
        try {
            xposedModule.hook(clazz.getDeclaredMethod(name, *types)).intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? View)?.let { view ->
                    try {
                        block(view, chain.args)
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

    /** One UI's outline colour from the container's current background info, if readable. */
    private fun outlineColorReader(container: Class<*>): (View) -> Int? {
        val field: Field? = container.declaredFields.firstOrNull { it.type.name == "$QSB.QSBBackgroundInfo" }
            ?.apply { isAccessible = true }
        val getter: Method? = field?.type?.methods?.firstOrNull { it.name == "getOutlineColor" && it.parameterCount == 0 }
        return { view ->
            runCatching { field?.get(view)?.let { getter?.invoke(it) as? Int } }.getOrNull()?.takeIf { it != 0 }
        }
    }

    private fun pill(view: View, radius: Float, color: Int, rim: Int) = GradientDrawable().apply {
        cornerRadius = radius
        setColor(color)
        if (rim != 0) setStroke(outlineWidth(view), rim)
    }

    /** A thin outline that stays visible on the colour: light on dark colours, dark on light ones. */
    private fun fallbackRim(color: SearchBarColor) =
        if (SearchBarColor.prefersDarkForeground(color.rgb)) Color.argb(120, 0, 0, 0) else Color.argb(120, 255, 255, 255)

    private fun darkForeground(color: SearchBarColor) =
        color.alpha >= 0.5f && SearchBarColor.prefersDarkForeground(color.rgb)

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

    private fun find(root: ViewGroup, type: Class<*>, depth: Int): View? {
        for (child in root.children()) {
            if (type.isInstance(child)) return child
            if (depth > 0 && child is ViewGroup) find(child, type, depth - 1)?.let { return it }
        }
        return null
    }

    private fun ViewGroup.children(): Sequence<View> =
        (0 until childCount).asSequence().map(::getChildAt)

    private fun outlineWidth(view: View) =
        max(1, dimension(view, "homescreen_search_bar_outline_width")?.roundToInt()
            ?: view.resources.displayMetrics.density.roundToInt())

    // Looked up in the view's own package: the launcher's, or HomeUp's for DIY Home.
    private fun dimension(view: View, name: String): Float? {
        val id = view.resources.getIdentifier(name, "dimen", view.context.packageName)
        return if (id == 0) null else runCatching { view.resources.getDimension(id) }.getOrNull()
    }

    private companion object {
        const val QSB = "com.honeyspace.ui.common.qsb"
        val BLUR_TARGETS = setOf("$QSB.QSBBlurBackground", "$QSB.HomeSearchBar")

        // setSemBlurInfo(view, blurMode, radius, backgroundColor, effect, capturedBitmap,
        //                cornerRadius, progress, preset, gradient)
        const val RADIUS = 2
        const val PROGRESS = 7
    }
}
