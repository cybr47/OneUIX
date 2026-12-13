package io.github.soclear.oneuix.hook.launcher

import android.content.res.Configuration
import android.graphics.Point
import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedModule
import java.util.WeakHashMap

/**
 * The single owner of the hotseat container's margins (`HotseatContainer`, the root of
 * `hotseat_pot_view`).
 *
 * Two features move the Favourite apps row: "search bars below Favourite apps" ([SearchBarLayout],
 * a shift computed from the launcher's raw margins) and "dock bottom padding"
 * ([Launcher.setDockBottomPadding], a top margin measured after layout). They used to write the
 * container's margins separately: one wrote absolute values from the raw margins, the other added
 * a correction on top of whatever it found after layout. Each write undid the other, the dock
 * jumped between the two positions for a frame, and every write requested a layout that set off
 * the next one, so after a rotation or an icon size change the dock kept flickering.
 *
 * Now every writer (the data binding's `BindingAdapters.setLayoutMarginTop/Bottom`, the search
 * bar's re-placement and the dock padding) goes through [topOf] / [bottomOf], which combine the
 * launcher's raw values, the search bar shift and the dock target into one result. Whoever writes,
 * the values are the same, so nothing changes and no layout is requested once the dock is in place.
 */
internal object HotseatPlacement {
    const val UNSET = Int.MIN_VALUE

    /**
     * [top] / [bottom]: the margins the launcher's binding asked for.
     * [dockTop]: the top margin that puts the icons at the set dock padding, or [UNSET].
     */
    class Raw(var top: Int = UNSET, var bottom: Int = UNSET, var dockTop: Int = UNSET)

    // Main thread only (data binding and layout run there).
    val hotseats = WeakHashMap<View, Raw>()

    /** The search bar shift for a hotseat (0 when that feature is off). */
    @Volatile
    var shift: (View, Raw) -> Int = { _, _ -> 0 }

    /** Called after a hotseat's margins were placed by the binding (the search bars follow it). */
    @Volatile
    var onPlaced: (() -> Unit)? = null

    private var installed = false

    /** The dock padding applies to a portrait phone layout only (as the dock hook does). */
    fun dockApplies(view: View): Boolean {
        val config = view.resources.configuration
        return config.orientation == Configuration.ORIENTATION_PORTRAIT &&
            config.smallestScreenWidthDp < 600
    }

    private fun dockTop(view: View, raw: Raw): Int? =
        raw.dockTop.takeIf { it != UNSET && dockApplies(view) }

    /** The top margin before the dock padding: the launcher's, moved by the search bar shift. */
    fun baseTop(view: View, raw: Raw): Int = raw.top - shift(view, raw)

    fun topOf(view: View, raw: Raw): Int = dockTop(view, raw) ?: baseTop(view, raw)

    /** The bottom margin moves by the same amount as the top one: the container keeps its height. */
    fun bottomOf(view: View, raw: Raw): Int {
        val base = raw.bottom + shift(view, raw)
        val dock = dockTop(view, raw) ?: return base
        return base - (dock - baseTop(view, raw))
    }

    fun install(module: XposedModule, cl: ClassLoader) {
        if (installed) return
        installed = true
        val adapters = cl.loadClass("com.honeyspace.ui.common.BindingAdapters")
        val hotseat = cl.loadClass("com.honeyspace.ui.honeypots.hotseat.presentation.HotseatContainer")
        val cellLayout = cl.loadClass("com.honeyspace.ui.honeypots.hotseat.presentation.HotseatCellLayout")
        val int = Int::class.javaPrimitiveType

        val top = adapters.getDeclaredMethod("setLayoutMarginTop", View::class.java, int)
        module.hook(top).intercept { chain ->
            val view = chain.args[0]
            if (!hotseat.isInstance(view)) return@intercept chain.proceed()
            val raw = hotseats.getOrPut(view as View) { Raw() }
            raw.top = chain.args[1] as Int
            chain.proceed(arrayOf(view, topOf(view, raw)))
        }
        val bottom = adapters.getDeclaredMethod("setLayoutMarginBottom", View::class.java, int)
        module.hook(bottom).intercept { chain ->
            val view = chain.args[0]
            if (!hotseat.isInstance(view)) return@intercept chain.proceed()
            val raw = hotseats.getOrPut(view as View) { Raw() }
            raw.bottom = chain.args[1] as Int
            val result = chain.proceed(arrayOf(view, bottomOf(view, raw)))
            // The binding sets the top margin first, before this edge was known.
            reapply(view, raw)
            onPlaced?.invoke()
            result
        }

        // The binding that calls the adapters runs rarely (layout changes): run it uninlined, so
        // the adapter hooks see every call. It is checked to be the hotseat's binding first.
        runCatching {
            val binding = cl.loadClass("rc.b")
            val fields = generateSequence<Class<*>>(binding) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            if (fields.any { it.type == hotseat }) {
                binding.declaredMethods.filter { it.name == "executeBindings" && it.parameterCount == 0 }
                    .forEach(module::deoptimize)
            }
        }

        // Folder icon blur in the hotseat is positioned from the hotseat's top edge.
        cellLayout.declaredMethods.firstOrNull {
            it.name == "getCellLayoutPosition" && it.parameterCount == 0 && it.returnType == Point::class.java
        }?.let { m ->
            module.hook(m).intercept { chain ->
                val point = chain.proceed() as? Point ?: return@intercept null
                val view = (chain.thisObject as? View)?.parent as? View ?: return@intercept point
                val raw = hotseats[view] ?: return@intercept point
                if (raw.top == UNSET || point.y != raw.top) return@intercept point
                val moved = topOf(view, raw)
                if (moved != raw.top) Point(point.x, moved) else point
            }
        }
    }

    /**
     * Sets the margin that puts the dock where the padding wants it ([top]: the container's top
     * margin). Writes only when it changes, so the next layout pass finds it in place.
     */
    fun setDockTop(view: View, top: Int) {
        val raw = hotseats.getOrPut(view) { Raw() }
        if (raw.top == UNSET || raw.bottom == UNSET) {
            // The binding was not seen: take the current margins as the launcher's.
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
            raw.top = lp.topMargin + shift(view, raw)
            raw.bottom = lp.bottomMargin - shift(view, raw)
        }
        if (raw.dockTop == top) return
        raw.dockTop = top
        reapply(view, raw)
    }

    /** The dock padding no longer applies (landscape, tablet layout): back to the base place. */
    fun clearDock(view: View) {
        val raw = hotseats[view] ?: return
        if (raw.dockTop == UNSET) return
        raw.dockTop = UNSET
        reapply(view, raw)
    }

    fun reapplyAll() {
        for ((view, raw) in hotseats.entries.toList()) reapply(view, raw)
    }

    private fun reapply(view: View, raw: Raw) {
        if (raw.top == UNSET || raw.bottom == UNSET) return
        setMargins(view, topOf(view, raw), bottomOf(view, raw))
    }

    /** Writes only what differs, so a layout pass is requested only for a real change. */
    fun setMargins(view: View, top: Int?, bottom: Int) {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if ((top == null || lp.topMargin == top) && lp.bottomMargin == bottom) return
        if (top != null) lp.topMargin = top
        lp.bottomMargin = bottom
        view.layoutParams = lp
    }
}
