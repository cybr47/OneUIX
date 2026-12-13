package io.github.soclear.oneuix.hook.launcher

import android.appwidget.AppWidgetHostView
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.util.Size
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.common.SearchBarConfig
import io.github.soclear.oneuix.hook.util.xlog
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The search bars' native layout in One UI Home (com.honeyspace.ui.common.qsb), changed where the
 * launcher computes it, so the result is the launcher's own layout:
 *
 * - Rim: the Finder bar's outline is One UI's `HomeSearchBar.createOutlineDrawable(fill, stroke)`
 *   (a GradientDrawable stroked `homescreen_search_bar_outline_width` wide in the background info's
 *   outline colour), set as the bar's foreground. Turned off by asking that factory for no stroke,
 *   which its own code then skips. The colour it is given, and the one the Google widget container
 *   uses for its own border (`QSBHostViewContainer.updateBorder`), is recorded for [nativeRimColor],
 *   so a Google rim matches it.
 * - Google content size: `LayoutStyle.getGoogleQSBStyle()` (read once per layout-style update) gives
 *   the Google bar a taller height. The widget is then laid out by `QSBHostViewContainer.updateWidget`
 *   at the size divided by the scale and scaled by it, the way One UI scales widget content: the
 *   result fills the bar and every part of the widget grows in proportion. The launcher's blur,
 *   dim and border layers are sized from the widget's background without that scale, so the
 *   boundary it computes (`getBackgroundBoundary`) is scaled to match.
 * - Below the Favourite apps: the hotseat (`HotseatContainer`, the root of `hotseat_pot_view`; its
 *   cell layout only fills it) is placed by its data binding with
 *   `BindingAdapters.setLayoutMarginTop/Bottom` (top = window height - hotseat band), and the search
 *   bar container with `setLayoutMarginBottom` (hotseat band + the container's margin). The hotseat's
 *   icons move up to where the search bars started, and the search bars end where the icons ended.
 *   The same values feed `QSBLayoutStyle.createPositionInfo` (the blur capture area) and
 *   `HotseatCellLayout.getCellLayoutPosition` (folder blur positions).
 *
 * Every hook runs when the launcher (re)computes its layout, never per frame. Values are computed
 * from the launcher's raw values each time, so a recreated view gets the same result.
 */
internal object SearchBarLayout {
    private const val QSB = "com.honeyspace.ui.common.qsb"

    /** The outline colour One UI uses for its search bars (alpha included), once known. */
    @Volatile
    var nativeRimColor: Int? = null
        private set

    /** Called (main thread) when [nativeRimColor] changes. */
    @Volatile
    var onRimColor: (() -> Unit)? = null

    fun install(module: XposedModule, cl: ClassLoader, config: SearchBarConfig) {
        val c = config.sanitized()
        if (!c.finderRim || c.googleRim) runCatching { hookRim(module, cl, c) }.onFailure { log(module, it) }
        if (c.googleContentScale > 1f) runCatching { hookContentScale(module, cl, c.googleContentScale) }.onFailure { log(module, it) }
        if (c.belowHotseat) runCatching { hookBelowHotseat(module, cl) }.onFailure { log(module, it) }
    }

    // ---- Rim -------------------------------------------------------------------------------------

    private fun hookRim(module: XposedModule, cl: ClassLoader, config: SearchBarConfig) {
        val homeSearchBar = cl.loadClass("$QSB.HomeSearchBar")
        val outline = homeSearchBar.getDeclaredMethod(
            "createOutlineDrawable", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        module.hook(outline).intercept { chain ->
            val stroke = chain.args[1] as Int
            if (stroke != 0) recordRim(stroke)
            if (!config.finderRim && stroke != 0) chain.proceed(arrayOf(chain.args[0], 0)) else chain.proceed()
        }
        if (config.googleRim) runCatching {
            val container = cl.loadClass("com.honeyspace.ui.common.widget.QSBHostViewContainer")
            val info = container.declaredFields.firstOrNull { it.type.name == "$QSB.QSBBackgroundInfo" }
                ?.apply { isAccessible = true }
            val color = info?.type?.getMethod("getOutlineColor")
            val border = container.declaredMethods.first {
                it.name == "updateBorder" && it.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType))
            }
            if (info != null && color != null) module.hook(border).intercept { chain ->
                val result = chain.proceed()
                runCatching { (color.invoke(info.get(chain.thisObject) ?: return@runCatching) as? Int)?.let(::recordRim) }
                result
            }
        }.onFailure { log(module, it) }
    }

    private fun recordRim(color: Int) {
        if (color == 0 || color == nativeRimColor) return
        nativeRimColor = color
        onRimColor?.invoke()
    }

    // ---- Google content size --------------------------------------------------------------------

    private fun hookContentScale(module: XposedModule, cl: ClassLoader, scale: Float) {
        val layoutStyle = cl.loadClass("$QSB.LayoutStyle")
        val googleStyle = cl.loadClass("$QSB.GoogleQSBStyle")
        val ctor = googleStyle.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        val width = googleStyle.getMethod("getWidth")
        val height = googleStyle.getMethod("getHeight")
        val state = googleStyle.getMethod("getState")
        module.hook(layoutStyle.getMethod("getGoogleQSBStyle")).intercept { chain ->
            val style = chain.proceed() ?: return@intercept null
            runCatching {
                val h = height.invoke(style) as Int
                if (h <= 0) style
                else ctor.newInstance(width.invoke(style), (h * scale).roundToInt(), state.invoke(style))
            }.getOrDefault(style)
        }

        val container = cl.loadClass("com.honeyspace.ui.common.widget.QSBHostViewContainer")
        val update = container.getDeclaredMethod("updateWidget", Size::class.java, Bundle::class.java)
        module.hook(update).intercept { chain ->
            val view = chain.thisObject as? ViewGroup
            val size = chain.args[0] as? Size
            val options = chain.args[1] as? Bundle
            if (view == null || size == null || options == null || !inGoogleBar(view) || size.width <= 0 || size.height <= 0) {
                return@intercept chain.proceed()
            }
            val inner = Size((size.width / scale).roundToInt(), (size.height / scale).roundToInt())
            val result = chain.proceed(arrayOf(inner, scaledOptions(view, options, size, inner)))
            hostOf(view)?.let { scaleHost(it, scale) }
            result
        }
        // A widget host added later (reload) starts out filling the container: laid out at the
        // container's size divided by the scale, like updateWidget does.
        container.declaredMethods.filter { it.name == "onLayoutAppWidget" && it.parameterCount == 0 }.forEach { m ->
            module.hook(m).intercept { chain ->
                // Before the launcher's own handling, which sizes the blur layers (below).
                runCatching {
                    val view = chain.thisObject as? ViewGroup ?: return@runCatching
                    if (!inGoogleBar(view)) return@runCatching
                    val host = hostOf(view) ?: return@runCatching
                    val lp = host.layoutParams ?: return@runCatching
                    if (lp.width == ViewGroup.LayoutParams.MATCH_PARENT && lp.height == ViewGroup.LayoutParams.MATCH_PARENT) {
                        val outer = barSize(view) ?: return@runCatching
                        lp.width = (outer.width / scale).roundToInt()
                        lp.height = (outer.height / scale).roundToInt()
                        host.layoutParams = lp
                    }
                    scaleHost(host, scale)
                }
                chain.proceed()
            }
        }
        // The launcher sizes the Google bar's blur, dim and border layers (and their pill radius,
        // half the shorter side) from the widget's background, found by summing view offsets and
        // sizes (RoundedCornerEnforcement.computeRoundedRectangle), which leaves out the host's
        // scale: the layers kept the 100% size. The boundary is scaled about the host's origin, so
        // they match the scaled widget.
        container.declaredMethods.firstOrNull {
            it.name == "getBackgroundBoundary" && it.parameterCount == 0 && it.returnType == Rect::class.java
        }?.let { m ->
            module.hook(m).intercept { chain ->
                val rect = chain.proceed() as? Rect ?: return@intercept null
                val view = chain.thisObject as? ViewGroup ?: return@intercept rect
                val host = hostOf(view) ?: return@intercept rect
                if (rect.isEmpty || host.scaleX == 1f && host.scaleY == 1f) return@intercept rect
                val ox = host.left + host.translationX
                val oy = host.top + host.translationY
                Rect(
                    (ox + (rect.left - ox) * host.scaleX).roundToInt(),
                    (oy + (rect.top - oy) * host.scaleY).roundToInt(),
                    (ox + (rect.right - ox) * host.scaleX).roundToInt(),
                    (oy + (rect.bottom - oy) * host.scaleY).roundToInt(),
                )
            }
            // Its only caller; keep the private method from being inlined there.
            container.declaredMethods.filter { it.name == "updateBlur" && it.parameterCount == 3 }.forEach(module::deoptimize)
        }
    }

    /** The widget's options for the size it is laid out at (in dp, as the launcher writes them). */
    private fun scaledOptions(view: View, options: Bundle, outer: Size, inner: Size): Bundle {
        val density = view.resources.displayMetrics.density
        val oldW = (outer.width / density).toInt()
        val oldH = (outer.height / density).toInt()
        val newW = inner.width / density
        val newH = inner.height / density
        val out = Bundle(options)
        for (key in options.keySet()) {
            @Suppress("DEPRECATION")
            val value = options.get(key)
            if (value is Int) when (value) {
                oldW -> out.putInt(key, newW.toInt())
                oldH -> out.putInt(key, newH.toInt())
            }
        }
        if (options.containsKey("appWidgetSizes")) out.putParcelableArrayList("appWidgetSizes", arrayListOf(SizeF(newW, newH)))
        return out
    }

    private fun scaleHost(host: View, scale: Float) {
        if (host.pivotX != 0f) host.pivotX = 0f
        if (host.pivotY != 0f) host.pivotY = 0f
        if (host.scaleX != scale) host.scaleX = scale
        if (host.scaleY != scale) host.scaleY = scale
    }

    private fun hostOf(container: ViewGroup): View? =
        (0 until container.childCount).map(container::getChildAt).firstOrNull { it is AppWidgetHostView }

    /** Only the Google bar of the home screen (a container inside WidgetSearchBar) is scaled. */
    private fun inGoogleBar(view: View): Boolean {
        var parent = view.parent
        var depth = 0
        while (parent is View && depth++ < 3) {
            if (parent.javaClass.name == "$QSB.WidgetSearchBar") return true
            parent = parent.parent
        }
        return false
    }

    /** The WidgetSearchBar's size as its binding set it. */
    private fun barSize(view: View): Size? {
        var parent = view.parent
        var depth = 0
        while (parent is View && depth++ < 3) {
            if (parent.javaClass.name == "$QSB.WidgetSearchBar") {
                val lp = parent.layoutParams ?: return null
                return if (lp.width > 0 && lp.height > 0) Size(lp.width, lp.height) else null
            }
            parent = parent.parent
        }
        return null
    }

    // ---- Below the Favourite apps ---------------------------------------------------------------

    // The hotseat's margins are owned by HotseatPlacement (shared with the dock padding); this
    // feature gives it the shift. Main thread only (data binding and layout style run there).
    private val hotseats get() = HotseatPlacement.hotseats
    private val bars = WeakHashMap<View, Int>()

    /** The search bar container's height plus its gap to the hotseat; 0 while there is no bar row. */
    @Volatile private var span = 0
    @Volatile private var gap = 0

    private fun hookBelowHotseat(module: XposedModule, cl: ClassLoader) {
        val adapters = cl.loadClass("com.honeyspace.ui.common.BindingAdapters")
        // The binding of hotseat_pot_view places the HotseatContainer (rc.b in One UI Home 17), not
        // the cell layout inside it.
        val container = cl.loadClass("$QSB.QSBContainer")
        val qsbLayoutStyle = cl.loadClass("$QSB.QSBLayoutStyle")
        val layoutStyle = cl.loadClass("$QSB.LayoutStyle")
        val factor = cl.loadClass("$QSB.QSBLayoutStyle\$QSBLayoutFactor")
        val int = Int::class.javaPrimitiveType

        // 1. What the bar row needs: from each layout style the launcher computes.
        val containerHeight = layoutStyle.getMethod("getContainerHeight")
        val containerMargin = layoutStyle.getMethod("getContainerMargin")
        val googleStyle = layoutStyle.getMethod("getGoogleQSBStyle")
        val enabledGoogle = layoutStyle.getMethod("getEnabledGoogle")
        val googleHeight = cl.loadClass("$QSB.GoogleQSBStyle").getMethod("getHeight")
        val layoutType = factor.getMethod("getLayoutType")
        val create = qsbLayoutStyle.getDeclaredMethod("createLayoutStyle", android.content.Context::class.java, factor)
        module.hook(create).intercept { chain ->
            val style = chain.proceed()
            runCatching {
                val bar = (layoutType.invoke(chain.args[1]) as? Enum<*>)?.name == "BAR"
                val margin = (containerMargin.invoke(style) as? Point)?.y ?: 0
                var height = containerHeight.invoke(style) as Int
                if (enabledGoogle.invoke(style) == true) {
                    // Includes a larger Google bar (content size), read through its own hook.
                    height = max(height, googleHeight.invoke(googleStyle.invoke(style)) as Int)
                }
                gap = margin
                span = if (bar && height > 0) height + margin else 0
            }.onFailure { span = 0 }
            style
        }
        // The launcher stops laying out the bar row (search bars turned off): nothing to swap.
        qsbLayoutStyle.declaredMethods.firstOrNull { it.name == "setSupported" && it.parameterCount == 1 }?.let { m ->
            module.hook(m).intercept { chain ->
                val result = chain.proceed()
                if (chain.args[0] == false) { span = 0; onMain(::reapply) }
                result
            }
        }
        qsbLayoutStyle.declaredMethods.filter { it.name == "update" && it.parameterCount == 4 }.forEach { m ->
            module.hook(m).intercept { chain -> chain.proceed().also { onMain(::reapply) } }
            // createLayoutStyle and createPositionInfo are private: keep them from being inlined here.
            module.deoptimize(m)
        }

        // 2. The blur capture area follows the bar's new place.
        val position = qsbLayoutStyle.declaredMethods.firstOrNull {
            it.name == "createPositionInfo" && it.returnType == Point::class.java && it.parameterCount == 2
        }
        if (position != null) module.hook(position).intercept { chain ->
            val point = chain.proceed() as? Point ?: return@intercept null
            val bottom = hotseatBottom()
            if (span > 0 && bottom != null && point.x == 0 && point.y > 0) Point(0, bottom - gap) else point
        }

        // 3. The views, as the data binding places them. The hotseat (its margins, its binding and
        // the folder blur position) is placed by HotseatPlacement with this feature's shift.
        HotseatPlacement.shift = ::shift
        HotseatPlacement.onPlaced = ::reapplyBars
        HotseatPlacement.install(module, cl)
        val bottom = adapters.getDeclaredMethod("setLayoutMarginBottom", View::class.java, int)
        module.hook(bottom).intercept { chain ->
            val view = chain.args[0]
            if (!container.isInstance(view)) return@intercept chain.proceed()
            val raw = chain.args[1] as Int
            bars[view as View] = raw
            chain.proceed(arrayOf(view, barBottom(raw)))
        }
        deoptimizeBinding(module, cl, "com.honeyspace.ui.common.databinding.QsbContainerBindingImpl", container)
    }

    /**
     * How far a hotseat moves up, so that its content (inside its padding) starts where the bar row
     * started: the bar row's height and gap plus the hotseat's top padding. Only a hotseat below the
     * bar row moves (a top margin of 0 means a vertical or taskbar hotseat, which is left alone).
     * The bar row then ends where the hotseat's content ended ([hotseatBottom]), so the two keep
     * their total height, their gap, and the hotseat's clearance above the navigation area.
     */
    private fun shift(view: View, raw: HotseatPlacement.Raw): Int {
        val s = span
        if (s <= 0 || raw.top == HotseatPlacement.UNSET || raw.top <= s || raw.bottom < 0) return 0
        return s + view.paddingTop
    }

    /** Distance from the window bottom to the hotseat's old content bottom edge. */
    private fun hotseatBottom(): Int? =
        hotseats.entries.firstOrNull { (view, raw) -> shift(view, raw) > 0 }
            ?.let { (view, raw) -> raw.bottom + view.paddingBottom }

    private fun barBottom(raw: Int): Int {
        val bottom = hotseatBottom()
        return if (span > 0 && bottom != null) bottom else raw
    }

    private fun reapply() {
        HotseatPlacement.reapplyAll()
        reapplyBars()
    }

    private fun reapplyBars() {
        for ((view, raw) in bars.entries.toList()) HotseatPlacement.setMargins(view, null, barBottom(raw))
    }

    private fun deoptimizeBinding(module: XposedModule, cl: ClassLoader, name: String, root: Class<*>) {
        runCatching {
            val binding = cl.loadClass(name)
            val fields = generateSequence<Class<*>>(binding) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            if (fields.none { it.type == root }) return
            binding.declaredMethods.filter { it.name == "executeBindings" && it.parameterCount == 0 }.forEach(module::deoptimize)
        }
    }

    private fun log(module: XposedModule, t: Throwable) = with(module) { xlog("SearchBarLayout", t) }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) runCatching(block)
        else android.os.Handler(Looper.getMainLooper()).post { runCatching(block) }
    }
}
