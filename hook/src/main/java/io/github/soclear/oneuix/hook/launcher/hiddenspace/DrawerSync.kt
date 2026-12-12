package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * Keeps the regular drawer in step with the Hidden Space set, using the drawer's own code paths.
 *
 * Hide (verified): `ApplistViewModel` hide method (the one checking parameter "hideList"; found with
 * DexKit) and `VerticalApplistViewModel.T(HiddenType, List<ComponentKey>)`. Both end in
 * `HiddenEventOperator.handleHidden(int id, HiddenType, boolean remove)`. With remove=false that
 * would set Samsung's native hidden flag, so for our pending keys it is forced to remove=true:
 * only the drawer row is deleted and the empty cell is reclaimed by the drawer itself.
 *
 * Unhide (verified): the drawer's `PackageEventOperator.handlePackageChanged` re-adds launcher
 * activities that are neither in the drawer nor "hidden". We trigger it through the launcher's own
 * `LauncherApps.Callback.onPackageChanged` (com.honeyspace.core.repository.t1), captured when the
 * launcher registers it.
 *
 * If any of that is unavailable, the change is applied by restarting Home the next time the screen
 * turns off. Apps stay visible in the drawer until then: never missing from both surfaces.
 */
internal object DrawerSync {
    private lateinit var hiddenTypeUser: Any
    private var pagedHide: Method? = null
    private var verticalHide: Method? = null
    private var handleHiddenHooked = false
    private var popupAnchorInfo: Class<*>? = null
    private var getItemInfo: Method? = null
    private var appItemClass: Class<*>? = null
    private var appItemGetComponent: Method? = null

    private val launcherCallbacks: MutableSet<LauncherApps.Callback> = Collections.newSetFromMap(WeakHashMap())
    private var ownCallback: LauncherApps.Callback? = null

    /** Keys we asked the drawer to hide; matched in handleHidden. */
    private val pendingHide = HashMap<AppKey, Long>()
    private const val PENDING_MS = 15_000L

    private var restartPending = false

    /** Last attempt per key, so an app the drawer keeps (e.g. inside a folder) is not retried constantly. */
    private val attempted = HashMap<AppKey, Long>()
    private const val RETRY_MS = 60_000L

    /** Must run before the launcher registers its callbacks (onPackageReady). */
    fun installEarly(module: XposedModule) {
        for (m in LauncherApps::class.java.declaredMethods) {
            if (m.name != "registerCallback" || m.parameterTypes.firstOrNull() != LauncherApps.Callback::class.java) continue
            if (m.parameterTypes.size > 2) continue
            runCatching {
                module.hook(m).intercept { chain ->
                    val cb = chain.args[0] as? LauncherApps.Callback
                    if (cb != null && cb !== ownCallback && cb.javaClass.name.startsWith("com.honeyspace.")) {
                        synchronized(launcherCallbacks) { launcherCallbacks += cb }
                    }
                    chain.proceed()
                }
            }
        }
    }

    fun install(module: XposedModule, cl: ClassLoader, pagedHideName: String?) {
        val hiddenType = cl.loadClass("com.honeyspace.sdk.database.field.HiddenType")
        hiddenTypeUser = hiddenType.enumConstants!!.first { (it as Enum<*>).name == "USER" }

        DrawerFilter.applistVmClass?.let { vm ->
            if (pagedHideName != null) pagedHide = runCatching {
                vm.getDeclaredMethod(pagedHideName, hiddenType, List::class.java).apply { isAccessible = true }
            }.getOrNull()
        }
        DrawerFilter.verticalVmClass?.let { vm ->
            val candidates = vm.declaredMethods.filter {
                it.parameterTypes.contentEquals(arrayOf(hiddenType, List::class.java)) && it.returnType == Void.TYPE
            }
            verticalHide = candidates.singleOrNull()?.apply { isAccessible = true }
        }

        popupAnchorInfo = runCatching { cl.loadClass("com.honeyspace.common.interfaces.quickoption.PopupAnchorInfo") }.getOrNull()
        getItemInfo = popupAnchorInfo?.getMethod("getItemInfo")
        appItemClass = runCatching { cl.loadClass("com.honeyspace.sdk.source.entity.AppItem") }.getOrNull()
        appItemGetComponent = appItemClass?.getMethod("getComponent")

        runCatching { hookHandleHidden(module, cl, hiddenType) }.onFailure { HiddenSpace.log("handleHidden hook unavailable", it) }

        // Our own callback prunes Hidden Space entries of removed apps.
        val la = HiddenSpaceStore.app.getSystemService(LauncherApps::class.java)
        ownCallback = object : LauncherApps.Callback() {
            override fun onPackageRemoved(packageName: String, user: UserHandle) {
                HiddenSpaceStore.main.post {
                    // An update also sends removed+added; only prune when really gone.
                    val stillThere = runCatching { la.getActivityList(packageName, user).isNotEmpty() }.getOrDefault(true)
                    if (!stillThere) HiddenSpaceStore.prunePackage(packageName, user)
                    HiddenSpacePanelHost.invalidateData()
                }
            }
            override fun onPackageAdded(packageName: String, user: UserHandle) = HiddenSpacePanelHost.invalidateData()
            override fun onPackageChanged(packageName: String, user: UserHandle) = HiddenSpacePanelHost.invalidateData()
            override fun onPackagesAvailable(p: Array<out String>?, user: UserHandle?, r: Boolean) = HiddenSpacePanelHost.invalidateData()
            override fun onPackagesUnavailable(p: Array<out String>?, user: UserHandle?, r: Boolean) = HiddenSpacePanelHost.invalidateData()
        }
        runCatching { la.registerCallback(ownCallback!!, HiddenSpaceStore.main) }

        runCatching {
            HiddenSpaceStore.app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (restartPending) {
                        HiddenSpace.log("Restarting Home to apply Hidden Space changes", null)
                        Process.killProcess(Process.myPid())
                    }
                }
            }, IntentFilter(Intent.ACTION_SCREEN_OFF), null, HiddenSpaceStore.main, Context.RECEIVER_NOT_EXPORTED)
        }
    }

    private fun hookHandleHidden(module: XposedModule, cl: ClassLoader, hiddenType: Class<*>) {
        val operator = cl.loadClass("com.honeyspace.ui.common.model.HiddenEventOperator")
        val method = operator.getDeclaredMethod("handleHidden", Int::class.javaPrimitiveType, hiddenType, Boolean::class.javaPrimitiveType)
        val dataSourceClass = cl.loadClass("com.honeyspace.sdk.database.HoneyDataSource")
        val getHoneyData = dataSourceClass.getMethod("getHoneyData", Int::class.javaPrimitiveType)
        val itemData = cl.loadClass("com.honeyspace.sdk.database.entity.ItemData")
        val getComponent = itemData.getMethod("getComponent")
        val getProfileId = itemData.getMethod("getProfileId")
        module.hook(method).intercept { chain ->
            if (chain.args[2] == true || pendingHide.isEmpty()) return@intercept chain.proceed()
            val forced = runCatching {
                synchronized(pendingHide) {
                    val now = SystemClock.uptimeMillis()
                    pendingHide.values.removeAll { it < now }
                    if (pendingHide.isEmpty()) return@runCatching false
                    val ds = HsReflect.firstValueOfType(chain.thisObject!!, dataSourceClass) ?: return@runCatching false
                    val data = getHoneyData.invoke(ds, chain.args[0] as Int) ?: return@runCatching false
                    val cn = (getComponent.invoke(data) as? String)?.let(ComponentName::unflattenFromString) ?: return@runCatching false
                    val key = AppKey(cn, getProfileId.invoke(data) as Int)
                    pendingHide.remove(key) != null
                }
            }.getOrDefault(false)
            if (forced) chain.proceed(arrayOf(chain.args[0], chain.args[1], true)) else chain.proceed()
        }
        handleHiddenHooked = true
    }

    val canHideLive: Boolean get() = handleHiddenHooked && (pagedHide != null || verticalHide != null)

    // ---- reconcile ------------------------------------------------------------------------

    /** Components currently shown by a drawer view model (top level and folders). */
    private fun presentIn(vm: Any): Set<AppKey> {
        val anchor = popupAnchorInfo ?: return emptySet()
        val out = HashSet<AppKey>()
        var c: Class<*>? = vm.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers) || !List::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val list = runCatching { f.get(vm) as? List<*> }.getOrNull() ?: continue
                val snapshot = runCatching { list.toList() }.getOrNull() ?: continue
                for (e in snapshot) {
                    if (e == null || !anchor.isInstance(e)) continue
                    val item = runCatching { getItemInfo!!.invoke(e) }.getOrNull() ?: continue
                    if (appItemClass?.isInstance(item) != true) continue
                    val ck = runCatching { appItemGetComponent!!.invoke(item) }.getOrNull() ?: continue
                    DrawerFilter.keys.toAppKey(ck)?.let(out::add)
                }
            }
            c = c.superclass
        }
        return out
    }

    /** Main thread. [previouslyFiltered]: what the drawer was hiding before the change. */
    fun reconcile(previouslyFiltered: Set<AppKey>) {
        val now = HiddenSpaceStore.activeHidden
        val toShow = previouslyFiltered - now
        if (toShow.isNotEmpty()) show(toShow)
        hidePresent()
    }

    /** Asks each drawer view model to drop rows that should be in Hidden Space. */
    fun hidePresent() {
        val want = HiddenSpaceStore.activeHidden
        if (want.isEmpty()) return
        var needRestart = false
        for (vm in DrawerFilter.viewModels.toList()) {
            val present = presentIn(vm)
            val now = SystemClock.uptimeMillis()
            val toHide = present.intersect(want).filterTo(HashSet()) { (attempted[it] ?: Long.MIN_VALUE / 2) + RETRY_MS < now }
            if (toHide.isEmpty()) continue
            toHide.forEach { attempted[it] = now }
            val method = when {
                DrawerFilter.applistVmClass?.isInstance(vm) == true -> pagedHide
                DrawerFilter.verticalVmClass?.isInstance(vm) == true -> verticalHide
                else -> null
            }
            val componentKeys = DrawerFilter.componentKeysFor(toHide).ifEmpty { componentKeysFromDrawer(vm, toHide) }
            if (method == null || !handleHiddenHooked || componentKeys.isEmpty()) {
                needRestart = true
                continue
            }
            synchronized(pendingHide) {
                val until = SystemClock.uptimeMillis() + PENDING_MS
                toHide.forEach { pendingHide[it] = until }
            }
            runCatching { HsReflect.invoke(method, vm, hiddenTypeUser, componentKeys) }
                .onFailure { HiddenSpace.log("drawer hide", it); needRestart = true }
        }
        if (needRestart) restartPending = true
    }

    private fun componentKeysFromDrawer(vm: Any, wanted: Set<AppKey>): List<Any> {
        val anchor = popupAnchorInfo ?: return emptyList()
        val out = ArrayList<Any>()
        var c: Class<*>? = vm.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers) || !List::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val list = runCatching { (f.get(vm) as? List<*>)?.toList() }.getOrNull() ?: continue
                for (e in list) {
                    if (e == null || !anchor.isInstance(e)) continue
                    val item = runCatching { getItemInfo!!.invoke(e) }.getOrNull() ?: continue
                    if (appItemClass?.isInstance(item) != true) continue
                    val ck = runCatching { appItemGetComponent!!.invoke(item) }.getOrNull() ?: continue
                    if (DrawerFilter.keys.toAppKey(ck) in wanted && out.none { it == ck }) out += ck
                }
            }
            c = c.superclass
        }
        return out
    }

    private fun show(keys: Set<AppKey>) {
        keys.forEach { attempted.remove(it) }
        val callbacks = synchronized(launcherCallbacks) { launcherCallbacks.toList() }
        if (callbacks.isEmpty()) {
            restartPending = true
            return
        }
        for ((pkg, userId) in keys.map { it.packageName to it.userId }.toSet()) {
            val user = AppKey(ComponentName(pkg, ""), userId).user
            for (cb in callbacks) {
                runCatching { cb.onPackageChanged(pkg, user) }.onFailure { HiddenSpace.log("package changed", it) }
            }
        }
    }

    /** The native "hidden by user" type, for folder hide events. */
    val userHiddenType: Any get() = hiddenTypeUser

    /** Marks [keys] so a native hide of them in the next moments becomes a plain removal. */
    fun markPending(keys: Set<AppKey>) {
        synchronized(pendingHide) {
            val until = SystemClock.uptimeMillis() + PENDING_MS
            keys.forEach { pendingHide[it] = until }
        }
    }

    fun requestRestartOnScreenOff() {
        restartPending = true
    }
}
