package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Attaches a [HiddenSpacePanel] to each `AppscreenContainerView` and drives the swipe.
 *
 * Verified targets:
 * - `com.honeyspace.ui.honeypots.appscreen.presentation.AppscreenContainerView` (FrameLayout via
 *   DragAnimatableFrameLayout): root of the app drawer, overrides dispatchTouchEvent; public
 *   getHoneyScreenManager(); field of type QuickOptionController (isShowQuickOption/isDragging).
 * - `HoneyScreenManager.isAppsNormalState()` (implemented by t5.h: AppScreen.Normal state).
 * - Paged drawer: `ApplistFastRecyclerView` extends `com.honeyspace.ui.common.FastRecyclerView`
 *   (public getCurrentPage()). Vertical drawer: `VerticalApplistRecyclerView` (RecyclerView).
 * - Drawer icons: `com.honeyspace.ui.common.iconview.IconViewImpl` (TextView; getItemStyle()).
 * - Grid: `com.honeyspace.ui.common.util.GridController.getUiGridX()` in the view models.
 *
 * "Home screen only" layout (no drawer): the same panel is attached to the home screen's root,
 * `com.honeyspace.ui.honeypots.homescreen.presentation.HomeView` (DragAnimatableFrameLayout,
 * overrides dispatchTouchEvent; public getHoneyScreenManager() and getQuickOptionController()),
 * and takes the media page's place left of the first page. See [installHome].
 */
internal object HiddenSpacePanelHost {
    private class Host(val container: ViewGroup, val home: Boolean) {
        var panel: HiddenSpacePanel? = null
        var state = State.CLOSED
            set(v) {
                if (field == State.CLOSED && v != State.CLOSED) active++
                else if (field != State.CLOSED && v == State.CLOSED) active--
                field = v
            }
        var offset = 0f
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var anchorX = 0f
        var anchorOffset = 0f
        var tracking = false
        /** The drag started from the closed drawer: it meets [resisted] resistance. */
        var opening = false
        /** Finger travel since the opening drag was claimed. */
        var pull = 0f
        var velocity: VelocityTracker? = null
        var animator: ValueAnimator? = null
        var backCallback: OnBackInvokedCallback? = null
        var lastPrepare = 0L
        var savedA11y = HashMap<View, Int>()
        val prepareRunnable = Runnable { prepare(this) }
        var quickOption: Any? = null
        var hsm: Any? = null
        var paged: java.lang.ref.WeakReference<View>? = null
    }

    private enum class State { CLOSED, DRAGGING, OPEN, SETTLING }

    private val hosts = WeakHashMap<ViewGroup, Host>()
    private lateinit var containerClass: Class<*>
    private var getHoneyScreenManager: Method? = null
    private var isAppsNormalState: Method? = null
    private var quickOptionControllerClass: Class<*>? = null
    private var isShowQuickOption: Method? = null
    private var isQuickOptionDragging: Method? = null
    private var fastRecyclerClass: Class<*>? = null
    private var getCurrentPage: Method? = null
    private var verticalRecyclerClass: Class<*>? = null
    private var iconViewClass: Class<*>? = null
    private var getItemStyle: Method? = null
    private var itemStyleGetItemSize: Method? = null
    private var itemStyleGetDrawablePadding: Method? = null
    private var gridControllerClass: Class<*>? = null
    private var gridX: Method? = null
    private var searchBarId = 0

    // Home screen ("Home screen only" layout).
    private var homeViewClass: Class<*>? = null
    private var homeGetHoneyScreenManager: Method? = null
    private var homeGetQuickOption: Method? = null
    private var isNormalHomescreen: Method? = null
    private var workspaceRecyclerClass: Class<*>? = null
    @Volatile private var homeEnabled = false

    private val interpolator = PathInterpolator(0.22f, 0.25f, 0f, 1f)

    fun install(module: XposedModule, cl: ClassLoader) {
        containerClass = cl.loadClass("com.honeyspace.ui.honeypots.appscreen.presentation.AppscreenContainerView")
        getHoneyScreenManager = containerClass.getMethod("getHoneyScreenManager")
        isAppsNormalState = cl.loadClass("com.honeyspace.sdk.HoneyScreenManager").getMethod("isAppsNormalState")
        runCatching {
            quickOptionControllerClass = cl.loadClass("com.honeyspace.common.interfaces.quickoption.QuickOptionController")
            isShowQuickOption = quickOptionControllerClass!!.getMethod("isShowQuickOption")
            isQuickOptionDragging = quickOptionControllerClass!!.getMethod("isDragging")
        }
        runCatching {
            fastRecyclerClass = cl.loadClass("com.honeyspace.ui.common.FastRecyclerView")
            getCurrentPage = fastRecyclerClass!!.getMethod("getCurrentPage")
        }
        verticalRecyclerClass = runCatching {
            cl.loadClass("com.honeyspace.ui.honeypots.verticalapplist.presentation.VerticalApplistRecyclerView")
        }.getOrNull()
        runCatching {
            iconViewClass = cl.loadClass("com.honeyspace.ui.common.iconview.IconViewImpl")
            getItemStyle = iconViewClass!!.getMethod("getItemStyle")
            val itemStyle = cl.loadClass("com.honeyspace.sdk.source.entity.ItemStyle")
            itemStyleGetItemSize = itemStyle.getMethod("getItemSize")
            itemStyleGetDrawablePadding = itemStyle.getMethod("getDrawablePadding")
        }
        runCatching {
            gridControllerClass = cl.loadClass("com.honeyspace.ui.common.util.GridController")
            gridX = gridControllerClass!!.getMethod("getUiGridX")
        }
        searchBarId = HiddenSpaceStore.app.resources.getIdentifier("appscreen_search_bar_container", "id", HiddenSpaceStore.app.packageName)

        val dispatch = containerClass.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
        module.hook(dispatch).intercept { chain -> onDispatch(chain) }

        runCatching { hookDrawerExit(module, cl) }.onFailure { HiddenSpace.log("Drawer exit hook unavailable", it) }

        for (ctor in containerClass.declaredConstructors) {
            module.hook(ctor).intercept { chain ->
                val r = chain.proceed()
                (chain.thisObject as? ViewGroup)?.let { attach(it, home = false) }
                r
            }
        }
    }

    /**
     * Hidden Space in the "Home screen only" layout, in place of the media page.
     *
     * Verified targets:
     * - `HomeView` (see the class comment), and `HoneyScreenManager.isNormalHomescreen()`.
     * - `com.honeyspace.ui.honeypots.workspace.presentation.WorkspaceFastRecyclerView` (extends
     *   FastRecyclerView): `getMinusOnePageOn()` (= normal home state and the media page setting)
     *   decides whether the workspace scrolls past its first page into the media page;
     *   `getMinusOnePagePolicy().supportMinusOnePage()` decides whether edit mode shows the
     *   "Add media page" card. Both are answered "no" only for the workspace, and only while
     *   Hidden Space is shown there. The media page setting itself is never written: forcing the
     *   policy globally would make One UI Home switch the setting off.
     * - `com.sec.android.app.launcher.Launcher.onStop()` / `onNewIntent(Intent)`: Hidden Space
     *   closes when Home is left or the Home button is pressed on the home screen.
     *
     * Call [disableHome] when the home filter could not be installed.
     */
    fun installHome(module: XposedModule, cl: ClassLoader) {
        val homeView = cl.loadClass("com.honeyspace.ui.honeypots.homescreen.presentation.HomeView")
        homeGetHoneyScreenManager = homeView.getMethod("getHoneyScreenManager")
        homeGetQuickOption = runCatching { homeView.getMethod("getQuickOptionController") }.getOrNull()
        isNormalHomescreen = cl.loadClass("com.honeyspace.sdk.HoneyScreenManager").getMethod("isNormalHomescreen")
        val workspace = cl.loadClass("com.honeyspace.ui.honeypots.workspace.presentation.WorkspaceFastRecyclerView")
        workspaceRecyclerClass = workspace
        homeViewClass = homeView

        val dispatch = homeView.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
        module.hook(dispatch).intercept { chain -> onDispatch(chain) }

        // The media page is not reachable while Hidden Space takes its place.
        val minusOneOn = workspace.getMethod("getMinusOnePageOn")
        module.hook(minusOneOn).intercept { chain -> if (homeActive()) false else chain.proceed() }
        val policyGetter = workspace.getMethod("getMinusOnePagePolicy")
        val policyInterface = policyGetter.returnType
        module.hook(policyGetter).intercept { chain ->
            val real = chain.proceed() ?: return@intercept null
            if (!homeActive() || !policyInterface.isInterface) return@intercept real
            Proxy.newProxyInstance(policyInterface.classLoader, arrayOf(policyInterface)) { _, m, a ->
                if (m.name == "supportMinusOnePage" && (a?.size ?: 0) == 0) false
                else try { m.invoke(real, *(a ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException ?: e }
            }
        }

        runCatching {
            val launcher = cl.loadClass("com.sec.android.app.launcher.Launcher")
            module.hook(launcher.getDeclaredMethod("onStop")).intercept { chain ->
                val r = chain.proceed()
                if (active > 0) for (h in hosts.values.toList()) if (h.home && h.state != State.CLOSED) reset(h)
                r
            }
            module.hook(launcher.getDeclaredMethod("onNewIntent", Intent::class.java)).intercept { chain ->
                val r = chain.proceed()
                val intent = chain.args[0] as? Intent
                if (active > 0 && intent?.hasCategory(Intent.CATEGORY_HOME) == true) {
                    for (h in hosts.values.toList()) if (h.home && h.state != State.CLOSED) close(h, animate = true)
                }
                r
            }
        }.onFailure { HiddenSpace.log("Home exit hooks unavailable", it) }

        for (ctor in homeView.declaredConstructors) {
            module.hook(ctor).intercept { chain ->
                val r = chain.proceed()
                (chain.thisObject as? ViewGroup)?.let { attach(it, home = true) }
                r
            }
        }
        homeEnabled = true
    }

    fun disableHome() {
        homeEnabled = false
        HiddenSpaceStore.main.post { for (h in hosts.values.toList()) if (h.home) { reset(h); h.panel?.visibility = View.GONE } }
    }

    /** Hidden Space replaces the media page now. */
    private fun homeActive() = homeEnabled && DrawerFilter.homeFiltering

    // ---- drawer exit --------------------------------------------------------------------

    /** Hosts not in [State.CLOSED]; lets the state hooks return at once in the common case. */
    @Volatile private var active = 0

    /**
     * Hidden Space is a page *within* the app drawer, never the page the drawer opens on. When the
     * launcher leaves the drawer for the home screen (back, home gesture, app launch, any other
     * path) the panel is reset while the drawer is no longer visible, so nothing jumps on screen.
     *
     * Verified targets, both on `AppscreenPot` (the drawer's screen, shared by the paged and the
     * vertical drawer):
     * - `onPlayEnded(HoneyState, long)`: end of an animated state transition.
     * - `changeState(HoneyState, boolean animated, float, boolean, Function3)`: non-animated
     *   transitions (animated ones are reset by onPlayEnded once they have finished).
     * Home states are subclasses of `com.honeyspace.sdk.HomeScreen`.
     */
    private fun hookDrawerExit(module: XposedModule, cl: ClassLoader) {
        val pot = cl.loadClass("com.honeyspace.ui.honeypots.appscreen.presentation.AppscreenPot")
        val honeyState = cl.loadClass("com.honeyspace.sdk.HoneyState")
        val home = cl.loadClass("com.honeyspace.sdk.HomeScreen")
        val ended = pot.getDeclaredMethod("onPlayEnded", honeyState, Long::class.javaPrimitiveType)
        module.hook(ended).intercept { chain ->
            val r = chain.proceed()
            if (active > 0 && home.isInstance(chain.args[0])) resetAll()
            r
        }
        pot.declaredMethods.filter {
            it.name == "changeState" && it.parameterTypes.size == 5 && it.parameterTypes[0] == honeyState &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }.forEach { m ->
            module.hook(m).intercept { chain ->
                val r = chain.proceed()
                if (active > 0 && chain.args[1] == false && home.isInstance(chain.args[0])) resetAll()
                r
            }
        }
    }

    private fun resetAll() {
        for (h in hosts.values.toList()) if (h.state != State.CLOSED) reset(h)
    }

    // ---- lifecycle ----------------------------------------------------------------------

    private fun attach(container: ViewGroup, home: Boolean) {
        val host = Host(container, home)
        hosts[container] = host
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = schedulePrepare(host, 0)
            override fun onViewDetachedFromWindow(v: View) = reset(host)
        })
        container.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) {
                if (host.state != State.CLOSED) reset(host)
            }
            schedulePrepare(host, 400)
        }
    }

    private fun schedulePrepare(host: Host, delay: Long) {
        val c = host.container
        c.removeCallbacks(host.prepareRunnable)
        c.postDelayed(host.prepareRunnable, delay)
    }

    fun requestPrepare(panel: HiddenSpacePanel, force: Boolean = false) {
        hosts.values.firstOrNull { it.panel === panel }?.let {
            if (force) it.lastPrepare = 0
            schedulePrepare(it, 100)
        }
    }

    /** Builds or refreshes the panel ahead of any gesture. Never called from a touch event. */
    private fun prepare(host: Host) {
        val c = host.container
        if (!c.isAttachedToWindow || host.state != State.CLOSED) return
        if (!HiddenSpaceStore.filtering || (host.home && !homeActive())) {
            host.panel?.visibility = View.GONE
            return
        }
        val now = SystemClock.uptimeMillis()
        if (host.panel?.parent === c && now - host.lastPrepare < 1_500) {
            // Layout bursts (data loads, badge updates): coalesce into one refresh.
            schedulePrepare(host, 1_500 - (now - host.lastPrepare))
            return
        }
        host.lastPrepare = now
        var panel = host.panel
        if (panel == null || panel.parent !== c) {
            panel = HiddenSpacePanel(c.context)
            host.panel = panel
            c.addView(panel, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            loadData(panel)
        } else if (c.indexOfChild(panel) != c.childCount - 1) {
            panel.bringToFront()
        }
        // Resolved here, once, so touch handling never scans fields or the view tree.
        if (host.home) {
            if (host.quickOption == null) host.quickOption = runCatching { homeGetQuickOption?.invoke(c) }.getOrNull()
            if (host.hsm == null) host.hsm = runCatching { homeGetHoneyScreenManager!!.invoke(c) }.getOrNull()
            host.paged = findVisible(c, workspaceRecyclerClass)?.let { java.lang.ref.WeakReference(it) }
            // Wallpaper behind: a light scrim keeps the labels readable, like a page over it.
            panel.setBackgroundColor(HOME_SCRIM)
        } else {
            if (host.quickOption == null) host.quickOption = quickOptionControllerClass?.let { HsReflect.firstValueOfType(c, it) }
            if (host.hsm == null) host.hsm = runCatching { getHoneyScreenManager!!.invoke(c) }.getOrNull()
            host.paged = findVisible(c, fastRecyclerClass)?.let { java.lang.ref.WeakReference(it) }
        }
        panel.visibility = View.INVISIBLE
        panel.translationX = -c.width.toFloat() * dir(c)
        captureStyle(host)?.let(panel::applyStyle)
        c.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.let { panel.setBottomInset(it.bottom) }
        // Keep the drawer free of Hidden Space apps (e.g. after a restart or a fresh drawer load).
        DrawerSync.hidePresent()
    }

    private fun loadData(panel: HiddenSpacePanel) {
        val appKeys = HiddenSpaceStore.hidden
        // Folder members: the live folder when the drawer has loaded it, else the saved snapshot.
        val folderMembers = HiddenSpaceStore.config.hiddenFolders.map { f ->
            Triple(f.id, DrawerFolders.liveTitle(f.id) ?: f.title,
                DrawerFolders.liveMembers(f.id) ?: f.members.mapNotNull(HiddenSpaceStore::decode))
        }
        val keys = LinkedHashSet<AppKey>(appKeys).apply { folderMembers.forEach { addAll(it.third) } }.toList()
        IconLoader.load(keys) { list, badges ->
            val byKey = list.associateBy { it.key }
            val folders = folderMembers.map { (id, title, members) ->
                HiddenSpacePanel.FolderEntry(id, title, members.mapNotNull(byKey::get))
            }
            panel.setEntries(list.filter { it.key in appKeys }, folders, badges)
        }
    }

    /** Package or hidden-set change: refresh entries in the background. */
    fun invalidateData() {
        HiddenSpaceStore.main.post {
            for (h in hosts.values.toList()) h.panel?.let(::loadData)
        }
    }

    fun onConfigChanged() {
        HiddenSpaceStore.main.post {
            for (h in hosts.values.toList()) {
                h.lastPrepare = 0
                if (!HiddenSpaceStore.filtering || (h.home && !homeActive())) reset(h)
                schedulePrepare(h, 0)
                h.panel?.let(::loadData)
            }
        }
    }

    private fun captureStyle(host: Host): DrawerStyle? =
        runCatching { captureStyleImpl(host.container, host.home) }.onFailure { HiddenSpace.log("style", it) }.getOrNull()

    private const val HOME_SCRIM = 0x33000000

    // ---- gesture ------------------------------------------------------------------------

    private fun dir(v: View) = if (v.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1

    private fun onDispatch(chain: XposedInterface.Chain): Any? {
        val c = chain.thisObject as? ViewGroup ?: return chain.proceed()
        val ev = chain.args[0] as? MotionEvent ?: return chain.proceed()
        val host = hosts[c] ?: return chain.proceed()
        val panel = host.panel
        if (panel == null || !HiddenSpaceStore.filtering || (host.home && !homeActive())) {
            if (host.state != State.CLOSED) reset(host)
            // Home screen: the layout may have become "Home screen only" after the view was built.
            if (panel == null && host.home && ev.actionMasked == MotionEvent.ACTION_DOWN && homeActive()) schedulePrepare(host, 0)
            return chain.proceed()
        }
        return when (host.state) {
            State.CLOSED -> onClosedTouch(host, panel, ev, chain)
            State.OPEN -> onOpenTouch(host, panel, ev)
            State.DRAGGING -> { drag(host, ev); true }
            State.SETTLING -> {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    // Catch the panel mid-flight and follow the finger from there.
                    host.animator?.cancel()
                    host.state = State.DRAGGING
                    host.opening = false
                    host.anchorX = ev.x
                    host.anchorOffset = host.offset
                    host.velocity?.recycle(); host.velocity = VelocityTracker.obtain().apply { addMovement(ev) }
                }
                if (host.state == State.DRAGGING) drag(host, ev)
                true
            }
        }
    }

    private fun inGestureInsets(c: View, ev: MotionEvent): Boolean {
        val insets = c.rootWindowInsets?.getInsets(WindowInsets.Type.systemGestures()) ?: return false
        val loc = IntArray(2).also { c.getLocationOnScreen(it) }
        val x = ev.rawX
        val screenW = c.resources.displayMetrics.widthPixels
        return x < insets.left + 1 || x > screenW - insets.right - 1 || loc[0] < 0
    }

    private fun eligibleAtDown(host: Host, ev: MotionEvent): Boolean {
        val c = host.container
        if (ev.pointerCount > 1 || inGestureInsets(c, ev)) return false
        val hsm = host.hsm ?: return false
        val state = if (host.home) isNormalHomescreen else isAppsNormalState
        val normal = runCatching { state!!.invoke(hsm) == true }.getOrDefault(false)
        if (!normal) return false
        val qoc = host.quickOption
        if (qoc != null && runCatching {
                isShowQuickOption!!.invoke(qoc) == true || isQuickOptionDragging!!.invoke(qoc) == true
            }.getOrDefault(false)
        ) return false
        return true
    }

    /**
     * Paged drawer and home screen: only the first page reveals Hidden Space. Vertical drawer:
     * anywhere. The home screen never opens it without its workspace.
     */
    private fun pageAllows(host: Host): Boolean {
        val c = host.container
        val cls = if (host.home) workspaceRecyclerClass else fastRecyclerClass
        val paged = host.paged?.get()?.takeIf { it.isShown } ?: findVisible(c, cls)
        if (paged != null) return runCatching { getCurrentPage!!.invoke(paged) == 0 }.getOrDefault(false)
        return !host.home
    }

    private fun findVisible(root: ViewGroup, cls: Class<*>?): View? {
        cls ?: return null
        for (i in 0 until root.childCount) {
            val v = root.getChildAt(i)
            if (v is HiddenSpacePanel || v.visibility != View.VISIBLE || !v.isShown) continue
            if (cls.isInstance(v)) return v
            if (v is ViewGroup) findVisible(v, cls)?.let { return it }
        }
        return null
    }

    private fun onClosedTouch(host: Host, panel: HiddenSpacePanel, ev: MotionEvent, chain: XposedInterface.Chain): Any? {
        val c = host.container
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                host.tracking = eligibleAtDown(host, ev)
                host.downX = ev.x; host.downY = ev.y; host.downTime = ev.eventTime
                host.velocity?.recycle()
                host.velocity = if (host.tracking) VelocityTracker.obtain().apply { addMovement(ev) } else null
            }
            MotionEvent.ACTION_MOVE -> if (host.tracking) {
                host.velocity?.addMovement(ev)
                val slop = ViewConfiguration.get(c.context).scaledTouchSlop
                val dx = (ev.x - host.downX) * dir(c)
                val dy = ev.y - host.downY
                when {
                    ev.pointerCount > 1 -> host.tracking = false
                    abs(dy) > slop && abs(dy) >= abs(dx) -> host.tracking = false
                    dx < -slop -> host.tracking = false
                    ev.eventTime - host.downTime > ViewConfiguration.getLongPressTimeout() && abs(dx) < slop -> host.tracking = false
                    // Entering Hidden Space takes a longer pull than paging: until then the drawer
                    // keeps the touch (on the first page it pulls against its own edge).
                    dx > slop * OPEN_SLOP_FACTOR && dx > 2 * abs(dy) -> {
                        host.tracking = false
                        if (pageAllows(host)) {
                            claim(host, ev, chain)
                            beginDrag(host, panel, ev, fromOffset = 0f)
                            host.opening = true
                            return true
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> host.tracking = false
        }
        return chain.proceed()
    }

    /** Sends ACTION_CANCEL down the drawer's normal path so nothing is clicked, scrolled or paged. */
    private fun claim(host: Host, ev: MotionEvent, chain: XposedInterface.Chain) {
        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
        runCatching { chain.proceed(arrayOf(cancel)) }
        cancel.recycle()
        host.container.parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun beginDrag(host: Host, panel: HiddenSpacePanel, ev: MotionEvent, fromOffset: Float) {
        host.animator?.cancel()
        host.state = State.DRAGGING
        host.opening = false
        host.pull = 0f
        host.anchorX = ev.x
        host.anchorOffset = fromOffset
        if (panel.visibility != View.VISIBLE) {
            panel.dismissPopup()
            panel.visibility = View.VISIBLE
        }
        setOffset(host, fromOffset)
    }

    private fun drag(host: Host, ev: MotionEvent) {
        val c = host.container
        host.velocity?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val w = c.width.toFloat()
                val travel = (ev.x - host.anchorX) * dir(c)
                val value = if (host.opening) {
                    host.pull = travel
                    resisted(travel, resistancePx(c))
                } else host.anchorOffset + travel
                setOffset(host, value.coerceIn(0f, w))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val vt = host.velocity
                vt?.computeCurrentVelocity(1000)
                val v = (vt?.xVelocity ?: 0f) * dir(c)
                vt?.recycle(); host.velocity = null
                val w = c.width.toFloat()
                val minFling = ViewConfiguration.get(c.context).scaledMinimumFlingVelocity * 4
                // Opening: a fling counts only once the pull has passed the resistance, so a short
                // fast flick does not open Hidden Space.
                val flingOpens = !host.opening || host.pull >= resistancePx(c)
                val open = when {
                    ev.actionMasked == MotionEvent.ACTION_CANCEL -> host.offset > w / 2
                    v > minFling -> flingOpens || host.offset > w / 2
                    v < -minFling -> false
                    else -> host.offset > w / 2
                }
                host.opening = false
                settle(host, if (open) w else 0f, abs(v))
            }
        }
    }

    /**
     * Opening drag: over the first [r] pixels of finger travel the panel moves at 40 % of the
     * finger's speed, rising smoothly to 100 % (no jump in speed), then follows it 1:1.
     */
    private fun resisted(travel: Float, r: Float): Float = when {
        travel <= 0f -> 0f
        travel < r -> OPEN_START_RATE * travel + (1f - OPEN_START_RATE) * travel * travel / (2f * r)
        else -> (1f + OPEN_START_RATE) / 2f * r + (travel - r)
    }

    private fun resistancePx(c: View) = OPEN_RESISTANCE_DP * c.resources.displayMetrics.density

    /** Claiming an opening drag takes this many touch slops (paging takes one). */
    private const val OPEN_SLOP_FACTOR = 2.5f
    private const val OPEN_RESISTANCE_DP = 96f
    private const val OPEN_START_RATE = 0.4f

    private fun setOffset(host: Host, value: Float) {
        val c = host.container
        val panel = host.panel ?: return
        host.offset = value
        val d = dir(c)
        val w = c.width.toFloat()
        for (i in 0 until c.childCount) {
            val child = c.getChildAt(i)
            if (child === panel) continue
            child.translationX = value * d
        }
        panel.translationX = (value - w) * d
    }

    private fun settle(host: Host, target: Float, velocity: Float) {
        val c = host.container
        val start = host.offset
        val distance = abs(target - start)
        if (distance < 1f) {
            finishAt(host, target)
            return
        }
        val speed = max(velocity, c.resources.displayMetrics.density * 1500f)
        val duration = (distance / speed * 1000f * 1.6f).roundToInt().coerceIn(150, 360).toLong()
        host.state = State.SETTLING
        host.animator = ValueAnimator.ofFloat(start, target).apply {
            this.duration = duration
            interpolator = this@HiddenSpacePanelHost.interpolator
            addUpdateListener { setOffset(host, it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) finishAt(host, target)
                }
            })
            start()
        }
    }

    private fun finishAt(host: Host, target: Float) {
        setOffset(host, target)
        host.animator = null
        if (target > 0f) onOpened(host) else onClosed(host)
    }

    private fun onOpened(host: Host) {
        val c = host.container
        val panel = host.panel ?: return
        host.state = State.OPEN
        // TalkBack: only Hidden Space is reachable while it is open.
        host.savedA11y.clear()
        for (i in 0 until c.childCount) {
            val child = c.getChildAt(i)
            if (child === panel) continue
            host.savedA11y[child] = child.importantForAccessibility
            child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        // The pane title (set by the panel) is announced by TalkBack when the pane appears.
        registerBack(host)
    }

    private fun onClosed(host: Host) {
        val panel = host.panel
        host.state = State.CLOSED
        panel?.visibility = View.INVISIBLE
        panel?.dismissPopup()
        for ((v, mode) in host.savedA11y) v.importantForAccessibility = mode
        host.savedA11y.clear()
        unregisterBack(host)
    }

    private fun registerBack(host: Host) {
        if (host.backCallback != null) return
        val dispatcher = host.container.findOnBackInvokedDispatcher() ?: return
        val cb = OnBackInvokedCallback { close(host, animate = true) }
        runCatching {
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            host.backCallback = cb
        }
    }

    private fun unregisterBack(host: Host) {
        val cb = host.backCallback ?: return
        host.backCallback = null
        runCatching { host.container.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb) }
    }

    private fun close(host: Host, animate: Boolean) {
        host.animator?.cancel()
        if (animate && host.container.isShown) settle(host, 0f, 0f) else finishAt(host, 0f)
    }

    /** Immediate close without animation (drawer hidden, Home pressed, size change, feature off). */
    private fun reset(host: Host) {
        host.animator?.cancel()
        host.velocity?.recycle(); host.velocity = null
        host.tracking = false
        if (host.panel == null) return
        finishAt(host, 0f)
    }

    fun closeAll() {
        for (h in hosts.values.toList()) reset(h)
    }

    // ---- open state ---------------------------------------------------------------------

    private fun onOpenTouch(host: Host, panel: HiddenSpacePanel, ev: MotionEvent): Boolean {
        val c = host.container
        if (!c.isShown) {
            reset(host)
            return false
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                host.tracking = ev.pointerCount == 1 && !inGestureInsets(c, ev)
                host.downX = ev.x; host.downY = ev.y; host.downTime = ev.eventTime
                host.velocity?.recycle()
                host.velocity = VelocityTracker.obtain().apply { addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> if (host.tracking) {
                host.velocity?.addMovement(ev)
                val slop = ViewConfiguration.get(c.context).scaledTouchSlop
                val dx = (ev.x - host.downX) * dir(c)
                val dy = ev.y - host.downY
                when {
                    abs(dy) > slop && abs(dy) >= abs(dx) -> host.tracking = false
                    dx > slop -> host.tracking = false
                    dx < -slop && -dx > 2 * abs(dy) -> {
                        host.tracking = false
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        panel.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        beginDrag(host, panel, ev, fromOffset = c.width.toFloat())
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> host.tracking = false
        }
        panel.dispatchTouchEvent(ev)
        return true
    }

    // ---- style --------------------------------------------------------------------------

    private fun findIcon(root: ViewGroup): TextView? {
        val cls = iconViewClass ?: return null
        for (i in 0 until root.childCount) {
            val v = root.getChildAt(i)
            if (v is HiddenSpacePanel || v.visibility != View.VISIBLE) continue
            if (cls.isInstance(v) && v is TextView && v.width > 0) return v
            if (v is ViewGroup) findIcon(v)?.let { return it }
        }
        return null
    }

    private fun columns(home: Boolean): Int? {
        val gc = gridControllerClass ?: return null
        val vms = if (home) DrawerFilter.homeViewModels.filter { DrawerFilter.workspaceVmClass?.isInstance(it) == true }
        else DrawerFilter.viewModels.toList()
        for (vm in vms) {
            val g = HsReflect.firstValueOfType(vm, gc) ?: continue
            val x = runCatching { gridX!!.invoke(g) as Int }.getOrNull() ?: continue
            if (x in 2..12) return x
        }
        return null
    }

    private fun captureStyleImpl(c: ViewGroup, home: Boolean): DrawerStyle {
        val fallback = HiddenSpacePanel.styleFallback(c.context)
        val icon = findIcon(c)
        val style = icon?.let { runCatching { getItemStyle!!.invoke(it) }.getOrNull() }
        val iconSize = style?.let { runCatching { itemStyleGetItemSize!!.invoke(it) as Int }.getOrNull() }
            ?.takeIf { it > 0 } ?: icon?.compoundDrawables?.get(1)?.bounds?.width()?.takeIf { it > 0 } ?: fallback.iconSizePx
        val drawablePadding = style?.let { runCatching { itemStyleGetDrawablePadding!!.invoke(it) as Int }.getOrNull() }
            ?: icon?.compoundDrawablePadding ?: fallback.drawablePaddingPx
        val list = if (home) findVisible(c, workspaceRecyclerClass)
        else findVisible(c, fastRecyclerClass) ?: findVisible(c, verticalRecyclerClass)
        var side = fallback.sidePaddingPx
        if (list != null) {
            val loc = IntArray(2).also { list.getLocationInWindow(it) }
            val cloc = IntArray(2).also { c.getLocationInWindow(it) }
            side = max(0, loc[0] - cloc[0] - c.translationX.roundToInt() + list.paddingLeft)
        }
        // Title sits just under the status bar, like the OxygenOS hidden-space header. The search
        // bar is only used as an anchor when it is at the top of the drawer: on One UI 9 it moves to
        // the bottom, and anchoring to it there left most of the panel empty.
        val density = c.resources.displayMetrics.density
        val statusTop = c.rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0
        var titleTop = if (statusTop > 0) statusTop + (12 * density).roundToInt() else fallback.titleTopPx
        var titleHeight = fallback.titleHeightPx
        val search = if (searchBarId != 0) c.findViewById<View>(searchBarId) else null
        if (search != null && search.isShown && search.height > 0 && c.height > 0) {
            val loc = IntArray(2).also { search.getLocationInWindow(it) }
            val cloc = IntArray(2).also { c.getLocationInWindow(it) }
            val y = loc[1] - cloc[1]
            if (y in 0 until c.height / 4) {
                titleTop = y
                titleHeight = search.height
            }
        }
        titleTop = titleTop.coerceIn(0, (120 * density).roundToInt())
        val cellHeight = icon?.let { ic ->
            val parent = ic.parent as? View
            if (parent != null && parent !== list && parent.height in ic.height..ic.height * 2) parent.height else ic.height
        } ?: 0
        return DrawerStyle(
            columns = columns(home) ?: fallback.columns,
            iconSizePx = iconSize,
            drawablePaddingPx = drawablePadding,
            labelSizePx = icon?.textSize ?: fallback.labelSizePx,
            labelColor = icon?.currentTextColor ?: fallback.labelColor,
            labelTypeface = icon?.typeface,
            labelMaxLines = icon?.maxLines?.takeIf { it in 1..3 } ?: 1,
            shadowRadius = icon?.shadowRadius ?: 0f,
            shadowDx = icon?.shadowDx ?: 0f,
            shadowDy = icon?.shadowDy ?: 0f,
            shadowColor = icon?.shadowColor ?: 0,
            sidePaddingPx = side,
            titleTopPx = titleTop,
            titleHeightPx = titleHeight,
            cellHeightPx = max(0, min(cellHeight, iconSize * 3)),
        )
    }
}
