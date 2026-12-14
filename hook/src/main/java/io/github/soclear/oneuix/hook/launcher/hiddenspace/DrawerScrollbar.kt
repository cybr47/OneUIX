package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * "Hide app drawer scrollbar". Independent of Hidden Space.
 *
 * Verified targets (layout `vertical_applist_container.xml`):
 * - `VerticalApplistFastScroller` (LinearLayout, id `vertical_applist_scroller`): the A-Z thumb.
 *   Overrides onTouchEvent.
 * - `VerticalApplistContainer.onInterceptTouchEvent` steals touches for the scroller only while the
 *   scroller is VISIBLE and the touch is inside its TouchDelegate (kh.a) bounds, so keeping it GONE
 *   and dropping that TouchDelegate removes the invisible touch area.
 * - TextView `vertical_applist_scroller_popup`: the letter bubble.
 * - `VerticalApplistRecyclerView` declares android:scrollbars="vertical".
 * Only these drawer views are touched; no other scrollbar in the system is affected.
 */
internal object DrawerScrollbar {
    @Volatile
    var enabled = false
        private set

    private val scrollers: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    private val recyclers: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    private val containers: MutableSet<ViewGroup> = Collections.newSetFromMap(WeakHashMap())
    private val savedDelegates = WeakHashMap<ViewGroup, android.view.TouchDelegate>()
    private var popupId = 0

    fun install(module: XposedModule, cl: ClassLoader, initiallyEnabled: Boolean) {
        enabled = initiallyEnabled
        val app = HiddenSpaceStore.app
        popupId = app.resources.getIdentifier("vertical_applist_scroller_popup", "id", app.packageName)
        val base = "com.honeyspace.ui.honeypots.verticalapplist.presentation."
        val scroller = cl.loadClass(base + "VerticalApplistFastScroller")
        val recycler = runCatching { cl.loadClass(base + "VerticalApplistRecyclerView") }.getOrNull()
        val container = runCatching { cl.loadClass(base + "VerticalApplistContainer") }.getOrNull()

        for (ctor in scroller.declaredConstructors) {
            module.hook(ctor).intercept { chain ->
                val r = chain.proceed()
                (chain.thisObject as? View)?.let(::trackScroller)
                r
            }
        }
        scroller.declaredMethods.firstOrNull { it.name == "onTouchEvent" && it.parameterTypes.contentEquals(arrayOf(MotionEvent::class.java)) }
            ?.let { m -> module.hook(m).intercept { chain -> if (enabled) false else chain.proceed() } }

        recycler?.declaredConstructors?.forEach { ctor ->
            module.hook(ctor).intercept { chain ->
                val r = chain.proceed()
                (chain.thisObject as? View)?.let { v ->
                    synchronized(recyclers) { recyclers += v }
                    if (enabled) v.isVerticalScrollBarEnabled = false
                }
                r
            }
        }
        container?.declaredMethods?.firstOrNull {
            it.name == "onInterceptTouchEvent" && it.parameterTypes.contentEquals(arrayOf(MotionEvent::class.java))
        }?.let { m ->
            module.hook(m).intercept { chain ->
                val c = chain.thisObject as? ViewGroup
                if (enabled && c != null) {
                    synchronized(containers) { containers += c }
                    dropDelegate(c)
                }
                chain.proceed()
            }
        }
    }

    private fun trackScroller(v: View) {
        synchronized(scrollers) { scrollers += v }
        val ref = WeakReference(v)
        // Whatever shows the thumb later, keep it gone before it can draw a frame.
        val preDraw = ViewTreeObserver.OnPreDrawListener {
            val s = ref.get() ?: return@OnPreDrawListener true
            if (enabled && (s.visibility == View.VISIBLE || popupVisible(s))) {
                hide(s); false
            } else true
        }
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                view.viewTreeObserver.addOnPreDrawListener(preDraw)
                if (enabled) hide(view)
            }
            override fun onViewDetachedFromWindow(view: View) {
                view.viewTreeObserver.removeOnPreDrawListener(preDraw)
            }
        })
    }

    private fun popupOf(scroller: View): View? {
        if (popupId == 0) return null
        return (scroller.parent as? View)?.findViewById(popupId)
    }

    private fun popupVisible(scroller: View) = popupOf(scroller)?.visibility == View.VISIBLE

    private fun hide(scroller: View) {
        scroller.visibility = View.GONE
        popupOf(scroller)?.visibility = View.GONE
        (scroller.parent as? ViewGroup)?.let(::dropDelegate)
    }

    private fun dropDelegate(c: ViewGroup) {
        val d = c.touchDelegate ?: return
        savedDelegates[c] = d
        c.touchDelegate = null
    }

    /** Live toggle from settings. */
    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        HiddenSpaceStore.main.post {
            synchronized(recyclers) { recyclers.toList() }.forEach { it.isVerticalScrollBarEnabled = !value }
            if (value) {
                synchronized(scrollers) { scrollers.toList() }.forEach(::hide)
            } else {
                synchronized(containers) { containers.toList() }.forEach { c ->
                    savedDelegates.remove(c)?.let { if (c.touchDelegate == null) c.touchDelegate = it }
                }
                // kh.g shows the thumb (VISIBLE) in the drawer's normal state and hides it in its
                // other modes; restore the normal-state value.
                synchronized(scrollers) { scrollers.toList() }.forEach { it.visibility = View.VISIBLE }
            }
        }
    }
}
