package io.github.soclear.oneuix.hook.launcher

import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.hook.util.xlog

/**
 * Lets items on HomeUp's DIY Home screen go down to the bottom of the screen.
 *
 * DIY Home (HomeUp's free grid) sizes its page in its own layout class,
 * `com.honeyspace.ui.honeypots.freegrid.domain.layout.LayoutInfo` (subclass `PhoneLayoutStyle` and
 * the foldable and tablet styles built on it):
 *
 *     page height = screen height - top padding - getFastRecyclerViewPaddingBottom()
 *                                 - getWorkspaceMarginBottom()
 *
 * - `getFastRecyclerViewPaddingBottom()` is the page indicator's height, reserved even when the
 *   indicator is hidden. It becomes 0.
 * - `getWorkspaceMarginBottom()` (`PhoneLayoutStyle`) is the dock area. It is still reserved when
 *   HomeUp hides the dock. With the dock hidden, and the dock not vertical, it is reduced to the
 *   navigation bar inset, so items stay clear of the gesture handle and buttons. With the dock shown
 *   it is left alone, so items never go behind the dock.
 *
 * These classes exist only in HomeUp's APK, so this is installed on HomeUp's class loader. The
 * tablet DeX style, which has its own bottom padding, is not changed.
 */
internal class DiyHomeBottomLimit {
    context(xposedModule: XposedModule)
    fun hook(loader: ClassLoader) {
        val layoutInfo = loader.loadClass("$LAYOUT.LayoutInfo")
        val hideHotseat = layoutInfo.getMethod("getHideHotseat")
        val verticalHotseat = layoutInfo.getMethod("getVerticalHotseat")
        val bottomInset = layoutInfo.getMethod("getBottomInset")

        try {
            xposedModule.hook(layoutInfo.getDeclaredMethod("getFastRecyclerViewPaddingBottom"))
                .intercept { 0 }
        } catch (t: Throwable) {
            xlog(t)
        }

        val marginOwners = listOf(layoutInfo, loader.loadClass("$LAYOUT.PhoneLayoutStyle"))
        for (owner in marginOwners) {
            try {
                xposedModule.hook(owner.getDeclaredMethod("getWorkspaceMarginBottom")).intercept { chain ->
                    val original = chain.proceed()
                    val style = chain.thisObject
                    try {
                        if (hideHotseat.invoke(style) == true && verticalHotseat.invoke(style) == false) {
                            val inset = bottomInset.invoke(style) as Int
                            if (original is Int && inset < original) return@intercept inset
                        }
                    } catch (t: Throwable) {
                        xlog(t)
                    }
                    original
                }
            } catch (t: Throwable) {
                xlog(t)
            }
        }
    }

    private companion object {
        const val LAYOUT = "com.honeyspace.ui.honeypots.freegrid.domain.layout"
    }
}
