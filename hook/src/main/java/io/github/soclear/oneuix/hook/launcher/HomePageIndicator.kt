package io.github.soclear.oneuix.hook.launcher

import android.view.View
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.hook.util.xlog
import java.util.Collections
import java.util.WeakHashMap

/**
 * Removes the Home screen's page indicator and gives its strip to the icon grid.
 *
 * Space: the launcher's `CellLayoutInfoImpl.getBottomPadding` reserves, under the grid, the page
 * indicator's height and bottom padding, both read as fraction resource ids from the device's
 * `*CellLayoutInfo` (`getPageIndicatorHeightResource`, `getPageIndicatorBottomPaddingResource`).
 * Its fraction lookup treats the id -1 as 0, so returning -1 there removes the strip and the grid
 * grows down to the dock. With the Google or Finder search bar shown, that area is the search bar's
 * height instead and is left alone, as is every other bit of the layout.
 *
 * Indicator: on a Home screen page indicator (its view model is the stock home screen's
 * `WorkspacePageIndicatorViewModel` or DIY Home's `FreeGridPageIndicatorViewModel`; the Apps screen's
 * is left alone) it is made invisible, without drawing or touches, and kept that way: its alpha is
 * held at 0 and it is made invisible again whenever the launcher shows it. This also hides the
 * Finder button that can sit in the indicator.
 *
 * Installed on the launcher's classes and on HomeUp's copies, once per class loader. DIY Home sizes
 * its page with its own layout class instead of `CellLayoutInfoImpl`, so there only the indicator is
 * hidden; its space is handled by [DiyHomeBottomLimit].
 */
internal class HomePageIndicator {
    private val hidden = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    context(xposedModule: XposedModule)
    fun hook(loader: ClassLoader) {
        reclaimSpace(loader)
        hideIndicator(loader)
    }

    context(xposedModule: XposedModule)
    private fun reclaimSpace(loader: ClassLoader) {
        var hooked = 0
        for (device in DEVICES) {
            val clazz = try {
                loader.loadClass("$CELL_LAYOUT_INFO.${device}CellLayoutInfo")
            } catch (_: ClassNotFoundException) {
                continue
            }
            for (method in clazz.declaredMethods) {
                if (method.name !in INDICATOR_RESOURCES || method.parameterCount != 0 ||
                    method.returnType != Int::class.javaPrimitiveType
                ) continue
                try {
                    xposedModule.hook(method).intercept { NO_RESOURCE }
                    hooked++
                } catch (t: Throwable) {
                    xlog(t)
                }
            }
        }
        if (hooked == 0) xlog("Page indicator space: no cell layout info found")
    }

    context(xposedModule: XposedModule)
    private fun hideIndicator(loader: ClassLoader) {
        val view = try {
            loader.loadClass("com.honeyspace.ui.common.pageindicator.PageIndicatorView")
        } catch (t: Throwable) {
            xlog(t)
            return
        }
        try {
            xposedModule.hook(view.getDeclaredMethod("setViewModelAssigner", loader.loadClass(VIEW_MODEL)))
                .intercept { chain ->
                    val result = chain.proceed()
                    val model = chain.args[0]
                    val indicator = chain.thisObject as? View
                    if (indicator != null && model != null && model.javaClass.simpleName in HOME_VIEW_MODELS) {
                        synchronized(hidden) { hidden += indicator }
                        conceal(indicator)
                    }
                    result
                }
        } catch (t: Throwable) {
            xlog(t)
            return
        }
        // Data binding and the launcher's own animations show the indicator through these calls.
        try {
            xposedModule.hook(view.getDeclaredMethod("setAlpha", Float::class.javaPrimitiveType))
                .intercept { chain ->
                    if (chain.thisObject.isHidden()) chain.proceed(arrayOf<Any?>(0f)) else chain.proceed()
                }
        } catch (t: Throwable) {
            xlog(t)
        }
        try {
            xposedModule.hook(
                view.getDeclaredMethod("onVisibilityChanged", View::class.java, Int::class.javaPrimitiveType)
            ).intercept { chain ->
                val result = chain.proceed()
                val indicator = chain.thisObject as? View
                if (indicator != null && chain.args[0] === indicator && chain.args[1] == View.VISIBLE &&
                    indicator.isHidden()
                ) {
                    // Not changed inside the framework's own visibility dispatch; it is already drawn
                    // with alpha 0, so nothing shows in between.
                    indicator.post { if (indicator.visibility == View.VISIBLE) conceal(indicator) }
                }
                result
            }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    private fun Any?.isHidden(): Boolean = this is View && synchronized(hidden) { this in hidden }

    private fun conceal(indicator: View) {
        indicator.alpha = 0f
        if (indicator.visibility == View.VISIBLE) indicator.visibility = View.INVISIBLE
        indicator.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private companion object {
        const val CELL_LAYOUT_INFO = "com.honeyspace.ui.common.cellLayoutInfo"
        const val VIEW_MODEL = "com.honeyspace.ui.common.PageIndicatorViewModel"
        const val NO_RESOURCE = -1

        val INDICATOR_RESOURCES = setOf("getPageIndicatorHeightResource", "getPageIndicatorBottomPaddingResource")
        val HOME_VIEW_MODELS = setOf("WorkspacePageIndicatorViewModel", "FreeGridPageIndicatorViewModel")

        // The *CellLayoutInfo layouts of One UI Home 18 (phone, flip, fold, tablet, DeX).
        val DEVICES = listOf(
            "Phone", "Flip", "FoldMain", "FoldSync", "WideFoldFront", "WideFoldMain", "WideFoldSync",
            "MultiFoldMain", "MultiFoldSync", "MultiFoldMainInternalDex", "MultiFoldSyncInternalDex",
            "Tablet", "LargeTablet", "ExternalDex",
        )
    }
}
