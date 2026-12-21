package io.github.soclear.oneuix.hook.launcher

import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.hook.util.xlog
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Stops icons on HomeUp's DIY Home from blinking when an app next to them opens or closes.
 *
 * With HomeUp's launch effect on (`FreeGridEnabled.LaunchVi`), the app open and close animations
 * call `FreeGridCellLayout.hideOverlapStickers(rect, isForward)`, which forwards to
 * `com.honeyspace.ui.honeypots.sticker.StickerOperator.hideOverlapStickers(rect, container,
 * children, contentPadding, withAnimation)`. That fades out (alpha 0, scale 0.7) every home item
 * that is layered above the launched icon and "intersects" the animation rect, so stickers and items
 * stacked on top of the icon don't cover it. It fades them back in when the animation ends.
 *
 * The overlap test uses each item's whole view bounds (`getGlobalVisibleRect`, shrunk by the
 * sticker padding). An app icon's view is much bigger than the icon it draws: it keeps room for the
 * label even when labels are hidden. When icons sit close together, the view of the icon below
 * reaches into the launched icon's rect, so it is hidden for the whole animation and then pops back.
 *
 * This hook removes from `children` the icon items whose drawn icon (centred on
 * `getCenterPosition()`, `ItemStyle.getItemSize()` wide, mapped to the screen) doesn't touch the
 * animation rect. Those can't cover the animating
 * icon, so they stay visible. Icons that really are stacked over it, and every non-icon item
 * (stickers, widgets, guide lines), are still handled exactly as before. The launched icon itself
 * always overlaps the rect, so HomeUp still finds it.
 *
 * The class exists only in HomeUp's APK, so this is installed on HomeUp's class loader.
 */
internal class DiyHomeCloseFlicker {
    context(xposedModule: XposedModule)
    fun hook(loader: ClassLoader) {
        val operator = loader.loadClass(STICKER_OPERATOR)
        val method = operator.declaredMethods.single {
            it.name == "hideOverlapStickers" && it.parameterCount == 5 &&
                it.parameterTypes[0] == Rect::class.java && it.parameterTypes[2] == List::class.java
        }
        xposedModule.hook(method).intercept { chain ->
            try {
                val rect = chain.args[0] as? Rect
                val children = chain.args[2] as? List<*>
                if (rect != null && children != null) {
                    // HomeUp clamps a negative left edge to 0 before its own checks; do the same.
                    val target = Rect(rect).apply { if (left < 0) left = 0 }
                    val kept = children.filter { it !is View || keep(it, target) }
                    if (kept.size != children.size) {
                        val args = chain.args.toTypedArray()
                        args[2] = kept
                        return@intercept chain.proceed(args)
                    }
                }
            } catch (t: Throwable) {
                xlog(t)
            }
            chain.proceed()
        }
    }

    /** False only for an icon item whose drawn icon doesn't overlap [target]. */
    private fun keep(view: View, target: Rect): Boolean {
        val icon = iconRectOnScreen(view) ?: return true
        return Rect.intersects(icon, target)
    }

    /** The icon an icon item draws, in the same window coordinates as `getGlobalVisibleRect`. */
    private fun iconRectOnScreen(view: View): Rect? {
        val getters = iconGetters(view.javaClass) ?: return null
        val style = getters.itemStyle.invoke(view) ?: return null
        val size = style.javaClass.getMethod("getItemSize").invoke(style) as? Int ?: return null
        if (size <= 0) return null
        // The icon's centre as the icon view itself computes it (IconViewChild.getCenterPosition).
        val center = getters.center.invoke(view) as? Point ?: return null

        val half = size / 2f
        val bounds = RectF(center.x - half, center.y - half, center.x + half, center.y + half)
        // Walk up to the root, applying each view's transform (DIY items can be scaled or rotated).
        var current: View = view
        while (true) {
            if (!current.matrix.isIdentity) current.matrix.mapRect(bounds)
            bounds.offset(current.left.toFloat(), current.top.toFloat())
            val parent = current.parent as? View ?: break
            bounds.offset(-parent.scrollX.toFloat(), -parent.scrollY.toFloat())
            current = parent
        }
        return Rect().also { bounds.round(it) }
    }

    /** `getItemStyle()` and `getCenterPosition()`, or null for a view that isn't an icon item. */
    private fun iconGetters(clazz: Class<*>): IconGetters? =
        getters.getOrPut(clazz) {
            runCatching {
                IconGetters(clazz.getMethod("getItemStyle"), clazz.getMethod("getCenterPosition"))
            }.getOrNull() ?: NONE
        }.takeIf { it !== NONE }

    private class IconGetters(val itemStyle: Method, val center: Method)

    private companion object {
        const val STICKER_OPERATOR = "com.honeyspace.ui.honeypots.sticker.StickerOperator"

        /** Classes looked up already; [NONE] marks a class that isn't an icon item. */
        val getters = ConcurrentHashMap<Class<*>, IconGetters>()
        val NONE = IconGetters(Any::class.java.getMethod("hashCode"), Any::class.java.getMethod("hashCode"))
    }
}
