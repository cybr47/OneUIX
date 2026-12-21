package io.github.soclear.oneuix.hook.launcher

import android.graphics.Point
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.hook.util.xlog
import java.util.WeakHashMap
import kotlin.math.max

/**
 * Moves the Home screen search bars (Google and Finder row) below the Favourite apps row, changed
 * where the launcher computes the layout, so the result is the launcher's own layout.
 *
 * The hotseat (`HotseatContainer`, the root of `hotseat_pot_view`; its cell layout only fills it) is
 * placed by its data binding with `BindingAdapters.setLayoutMarginTop/Bottom` (top = window height -
 * hotseat band), and the search bar container (`QSBContainer`) with `setLayoutMarginBottom` (hotseat
 * band + the container's margin). The hotseat's icons move up to where the search bars started, and
 * the search bars end where the icons ended, so both keep their total height, their gap and the
 * hotseat's clearance above the navigation area. The same values feed
 * `QSBLayoutStyle.createPositionInfo` (the blur capture area) and
 * `HotseatCellLayout.getCellLayoutPosition` (folder blur positions).
 *
 * Installed once per class loader. The hotseat always belongs to the launcher; HomeUp's DIY Home
 * lays out its own copy of the search bar container (`QSBContainer`, `QSBLayoutStyle`,
 * `BindingAdapters`, `QsbContainerBindingImpl`) from HomeUp's loader, and it is placed against the
 * launcher's hotseat through the state shared here. Classes a loader does not have are skipped.
 *
 * Every hook runs when the launcher (re)computes its layout, never per frame. Values are computed
 * from the launcher's raw values each time, so a recreated view gets the same result. Read when
 * One UI Home starts.
 */
internal object SearchBarLayout {
    private const val QSB = "com.honeyspace.ui.common.qsb"
    private const val UNSET = Int.MIN_VALUE

    context(xposedModule: XposedModule)
    fun install(cl: ClassLoader) {
        try {
            hookBelowHotseat(cl)
        } catch (t: Throwable) {
            xlog("SearchBarLayout", t)
        }
    }

    // ---- Below the Favourite apps ---------------------------------------------------------------

    private class Raw(var top: Int = UNSET, var bottom: Int = UNSET)

    // Main thread only (data binding and the launcher's layout style run there).
    private val hotseats = WeakHashMap<View, Raw>()
    private val bars = WeakHashMap<View, Int>()

    /**
     * Per class loader (launcher, HomeUp): the search bar container's height plus its gap to the
     * hotseat, and the gap. A loader is absent while it lays out no bar row. The launcher's and
     * DIY Home's rows have their own layout styles; the hotseat moves for the taller one.
     */
    private val rows = java.util.concurrent.ConcurrentHashMap<ClassLoader, Pair<Int, Int>>()
    private val span get() = rows.values.maxOfOrNull { it.first } ?: 0
    private val gap get() = rows.values.maxByOrNull { it.first }?.second ?: 0

    context(xposedModule: XposedModule)
    private fun hookBelowHotseat(cl: ClassLoader) {
        val module = xposedModule
        val adapters = cl.loadClass("com.honeyspace.ui.common.BindingAdapters")
        // The binding of hotseat_pot_view places the HotseatContainer (rc.b in One UI Home 17 and
        // 18), not the cell layout inside it. Only the launcher has a hotseat; HomeUp places its own
        // search bar container against the launcher's hotseat through the shared state.
        val hotseat = optionalClass(cl, "com.honeyspace.ui.honeypots.hotseat.presentation.HotseatContainer")
        val cellLayout = optionalClass(cl, "com.honeyspace.ui.honeypots.hotseat.presentation.HotseatCellLayout")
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
                if (bar && height > 0) rows[cl] = (height + margin) to margin else rows.remove(cl)
            }.onFailure { rows.remove(cl) }
            style
        }
        // The launcher stops laying out the bar row (search bars turned off): nothing to swap.
        qsbLayoutStyle.declaredMethods.firstOrNull { it.name == "setSupported" && it.parameterCount == 1 }?.let { m ->
            module.hook(m).intercept { chain ->
                val result = chain.proceed()
                if (chain.args[0] == false) { rows.remove(cl); onMain(::reapply) }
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

        // 3. The views, as the data binding places them.
        val top = adapters.getDeclaredMethod("setLayoutMarginTop", View::class.java, int)
        module.hook(top).intercept { chain ->
            val view = chain.args[0]
            if (hotseat?.isInstance(view) != true) return@intercept chain.proceed()
            val raw = hotseats.getOrPut(view as View) { Raw() }
            raw.top = chain.args[1] as Int
            chain.proceed(arrayOf(view, raw.top - shift(view, raw)))
        }
        val bottom = adapters.getDeclaredMethod("setLayoutMarginBottom", View::class.java, int)
        module.hook(bottom).intercept { chain ->
            val view = chain.args[0]
            when {
                hotseat?.isInstance(view) == true -> {
                    val raw = hotseats.getOrPut(view as View) { Raw() }
                    raw.bottom = chain.args[1] as Int
                    val result = chain.proceed(arrayOf(view, raw.bottom + shift(view, raw)))
                    // The binding sets the top margin first, before this edge was known; the bar
                    // may also have been placed before it.
                    reapply()
                    result
                }
                container.isInstance(view) -> {
                    val raw = chain.args[1] as Int
                    bars[view as View] = raw
                    chain.proceed(arrayOf(view, barBottom(raw)))
                }
                else -> chain.proceed()
            }
        }

        // The bindings that call the adapters run rarely (layout changes): run them uninlined, so
        // the adapter hooks see every call. Each is checked to be the expected binding first.
        deoptimizeBinding(module, cl, "rc.b", hotseat)
        deoptimizeBinding(module, cl, "com.honeyspace.ui.common.databinding.QsbContainerBindingImpl", container)

        // 4. Folder icon blur in the hotseat is positioned from the hotseat's top edge.
        cellLayout?.declaredMethods?.firstOrNull {
            it.name == "getCellLayoutPosition" && it.parameterCount == 0 && it.returnType == Point::class.java
        }?.let { m ->
            module.hook(m).intercept { chain ->
                val point = chain.proceed() as? Point ?: return@intercept null
                val view = (chain.thisObject as? View)?.parent as? View ?: return@intercept point
                val raw = hotseats[view] ?: return@intercept point
                val s = shift(view, raw)
                if (s > 0 && point.y == raw.top) Point(point.x, point.y - s) else point
            }
        }
    }

    /**
     * How far a hotseat moves up, so that its content (inside its padding) starts where the bar row
     * started: the bar row's height and gap plus the hotseat's top padding. Only a hotseat below the
     * bar row moves (a top margin of 0 means a vertical or taskbar hotseat, which is left alone).
     * The bar row then ends where the hotseat's content ended ([hotseatBottom]), so the two keep
     * their total height, their gap, and the hotseat's clearance above the navigation area.
     */
    private fun shift(view: View, raw: Raw): Int {
        val s = span
        if (s <= 0 || raw.top == UNSET || raw.top <= s || raw.bottom < 0) return 0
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
        for ((view, raw) in hotseats.entries.toList()) {
            if (raw.top == UNSET || raw.bottom == UNSET) continue
            val s = shift(view, raw)
            setMargins(view, raw.top - s, raw.bottom + s)
        }
        reapplyBars()
    }

    private fun reapplyBars() {
        for ((view, raw) in bars.entries.toList()) setMargins(view, null, barBottom(raw))
    }

    /** Writes only what differs, so a layout pass is requested only for a real change. */
    private fun setMargins(view: View, top: Int?, bottom: Int) {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if ((top == null || lp.topMargin == top) && lp.bottomMargin == bottom) return
        if (top != null) lp.topMargin = top
        lp.bottomMargin = bottom
        view.layoutParams = lp
    }

    private fun deoptimizeBinding(module: XposedModule, cl: ClassLoader, name: String, root: Class<*>?) {
        if (root == null) return
        runCatching {
            val binding = cl.loadClass(name)
            val fields = generateSequence<Class<*>>(binding) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            if (fields.none { it.type == root }) return
            binding.declaredMethods.filter { it.name == "executeBindings" && it.parameterCount == 0 }.forEach(module::deoptimize)
        }
    }

    private fun optionalClass(cl: ClassLoader, name: String): Class<*>? =
        try { cl.loadClass(name) } catch (_: ClassNotFoundException) { null }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) runCatching(block)
        else android.os.Handler(Looper.getMainLooper()).post { runCatching(block) }
    }
}
